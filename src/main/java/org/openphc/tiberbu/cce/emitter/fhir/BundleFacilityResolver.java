package org.openphc.tiberbu.cce.emitter.fhir;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Resolves ONE facility (ID and display name) for a whole inbound tibERbu bundle, by scanning
 * every entry of the bundle for {@code Organization/KE-SHRF-<id>} reference strings. The result
 * is attached to every CloudEvent built from that bundle.
 *
 * <p><b>Why the whole bundle, not one field per resource type.</b> tibERbu names the facility in
 * different places in different bundles: {@code Encounter.serviceProvider}, {@code
 * Consent.organization}, {@code Location.managingOrganization}, {@code
 * Provenance.agent[].onBehalfOf}, {@code MedicationDispense.performer[].actor}, and more. Many
 * clinical resources (Condition, Observation, MedicationRequest) carry no facility of their own,
 * but their bundle still does, on a sibling entry. Scanning the whole bundle gives every event
 * in it the same facility.
 *
 * <p><b>The rule.</b>
 * <ol>
 *   <li>Every JSON object anywhere in the bundle whose {@code reference} string starts with
 *       {@code Organization/} is read, in document order (entry order, then field order within
 *       each entry). Every entry counts, Patient included, and so do references inside {@code
 *       extension}s. The facility ID is the text after {@code Organization/}, up to the next
 *       {@code /}.</li>
 *   <li>Only a facility ID starting with {@code KE-SHRF-} (case ignored) counts. Every other
 *       Organization reference, e.g. {@code Organization/FID-07-115028-8}, is ignored entirely:
 *       it gives neither the ID nor the name.</li>
 *   <li>The FIRST {@code KE-SHRF-} reference found is the bundle's facility.</li>
 *   <li>The facility name is that reference's {@code display}. When it has none, the {@code
 *       display} of the next reference to the SAME facility ID is used. A display on a reference
 *       to any other ID, KE-SHRF or not, is never used; when no reference to the same ID has
 *       one, the name is {@code null}.</li>
 *   <li>No {@code KE-SHRF-} Organization reference anywhere in the bundle → {@code null}: the
 *       events carry no facility.</li>
 * </ol>
 *
 * <p>Example 1 — a MedicationRequest bundle (abridged from a real tibERbu sample):
 * <pre>{@code
 * entry[4] Location.managingOrganization  → {"reference": "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}
 * entry[5] MedicationRequest.performer    → {"reference": "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A",
 *                                            "display": "GARISSA COUNTY REFERRAL HOSPITAL"}
 * entry[6] Provenance.agent[0].onBehalfOf → {"reference": "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}
 * }</pre>
 * resolves to {@code FacilityDetails("KE-SHRF-B333FEBC-94EA-40DF-A89A", "GARISSA COUNTY REFERRAL
 * HOSPITAL")}: the first reference wins the ID; it has no display, so the name comes from the
 * next reference to the same ID that has one.
 *
 * <p>Example 2 — a MedicationDispense bundle (abridged from a real tibERbu sample):
 * <pre>{@code
 * entry[4] Location.managingOrganization  → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * entry[5] MedicationDispense.performer[1].actor
 *                                         → {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}
 * entry[6] Provenance.agent[0].onBehalfOf → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * }</pre>
 * resolves to {@code FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null)}: the FID reference
 * is ignored, and neither KE-SHRF reference carries a display.
 */
@Component
public class BundleFacilityResolver {

    private static final Logger log = LoggerFactory.getLogger(BundleFacilityResolver.class);

    /** The outer envelope key that wraps the Bundle: {@code {"meta": {...}, "resource": {"resourceType": "Bundle", ...}}}. */
    private static final String ENVELOPE_RESOURCE_FIELD = "resource";

    /** The FHIR Reference field holding the literal reference string, e.g. {@code "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}. */
    private static final String REFERENCE_FIELD = "reference";

    /** The FHIR Reference field holding the human-readable name, e.g. {@code "EMBU COUNTY REFERRAL HOSPITAL"}. */
    private static final String DISPLAY_FIELD = "display";

    /** Only reference strings with exactly this prefix name a facility. */
    private static final String ORGANIZATION_REFERENCE_PREFIX = "Organization/";

    /** Only facility IDs with this prefix (case ignored) count, e.g. {@code KE-SHRF-85959216-F689-4BE5-9F92}. */
    private static final String KENYA_SHR_FACILITY_ID_PREFIX = "KE-SHRF-";

    private final ObjectMapper objectMapper;

    public BundleFacilityResolver(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Resolves the facility of the bundle in one raw {@code POST /inbound} body.
     *
     * @param rawRequestBody the request body exactly as received, e.g. {@code {"meta": {...},
     *                       "resource": {"resourceType": "Bundle", "entry": [...]}}}
     * @return the bundle's facility, or {@code null} when the body is not JSON, has no {@code
     *         resource} object, or names no {@code Organization/KE-SHRF-} reference anywhere
     */
    public FacilityDetails resolveFromRequestBody(String rawRequestBody) {
        // Step 1: a blank body has nothing to scan.
        // e.g. "" or "   " → null
        if (rawRequestBody == null || rawRequestBody.isBlank()) {
            return null;
        }

        // Step 2: parse the body; a body that is not JSON names no facility (it is reported
        // "ignored" elsewhere, never as an error).
        // e.g. "not json" → null
        JsonNode requestBodyNode;
        try {
            requestBodyNode = objectMapper.readTree(rawRequestBody);
        } catch (JacksonException malformedJson) {
            log.debug("Request body is not valid JSON — no facility to resolve: {}", malformedJson.getMessage());
            return null;
        }

        // Step 3: scan only the bundle under the envelope's "resource" key, never "meta".
        // e.g. {"meta": {"traceId": "b3e9406a69"}, "resource": {"resourceType": "Bundle", ...}}
        //      → scan {"resourceType": "Bundle", ...}
        JsonNode bundleNode = requestBodyNode.get(ENVELOPE_RESOURCE_FIELD);
        if (bundleNode == null || !bundleNode.isObject()) {
            return null;
        }
        return resolveFromNode(bundleNode);
    }

    /**
     * Resolves the facility named anywhere under one JSON node — a whole bundle, or a single
     * resource.
     *
     * @param nodeToScan the JSON to scan, e.g. a Bundle node or one Consent resource node
     * @return the facility from the first {@code Organization/KE-SHRF-} reference found, with its name
     *         resolved as described on the class; {@code null} when there is none
     */
    public FacilityDetails resolveFromNode(JsonNode nodeToScan) {
        // Step 1: collect every Organization/KE-SHRF- reference, in document order; other IDs
        // (e.g. "Organization/FID-07-115028-8") are never collected.
        // e.g. [OrganizationReference("KE-SHRF-B333FEBC-94EA-40DF-A89A", null),
        //       OrganizationReference("KE-SHRF-B333FEBC-94EA-40DF-A89A", "GARISSA COUNTY REFERRAL HOSPITAL"),
        //       OrganizationReference("KE-SHRF-B333FEBC-94EA-40DF-A89A", null)]
        List<OrganizationReference> organizationReferencesInOrder = new ArrayList<>();
        collectOrganizationReferences(nodeToScan, organizationReferencesInOrder);

        // Step 2: no KE-SHRF Organization reference anywhere → no facility for this bundle.
        // e.g. a Procedure bundle naming only "Location/FID-37-119138-5"           → null
        // e.g. a Composition bundle naming only "Organization/FID-07-114932-2"     → null
        if (organizationReferencesInOrder.isEmpty()) {
            return null;
        }

        // Step 3: the first KE-SHRF reference found is the bundle's facility.
        // e.g. → facility ID "KE-SHRF-B333FEBC-94EA-40DF-A89A"
        OrganizationReference firstOrganizationReference = organizationReferencesInOrder.get(0);
        String bundleFacilityId = firstOrganizationReference.facilityId();

        // Step 4: the name, from the first reference to the SAME facility ID that carries one;
        // a display on a reference to any other ID is never used.
        // e.g. the first reference has no display → "GARISSA COUNTY REFERRAL HOSPITAL" from the
        //      next reference to KE-SHRF-B333FEBC-94EA-40DF-A89A
        // e.g. no reference to KE-SHRF-85959216-F689-4BE5-9F92 has a display → null
        String bundleFacilityName = firstDisplayNameForFacility(organizationReferencesInOrder, bundleFacilityId);

        log.debug("Resolved bundle facility '{}' (name '{}') from {} KE-SHRF Organization reference(s)",
                bundleFacilityId, bundleFacilityName, organizationReferencesInOrder.size());
        return new FacilityDetails(bundleFacilityId, bundleFacilityName);
    }

    /**
     * Walks {@code currentNode} depth-first and appends every KE-SHRF Organization reference it finds to
     * {@code organizationReferencesInOrder}, in document order.
     *
     * @param currentNode                   the node being visited, e.g. one bundle entry, or the
     *                                      {@code performer} array of a MedicationDispense
     * @param organizationReferencesInOrder where found references are appended
     */
    private void collectOrganizationReferences(JsonNode currentNode, List<OrganizationReference> organizationReferencesInOrder) {
        if (currentNode.isObject()) {
            // An object may itself be a FHIR Reference naming a KE-SHRF Organization.
            // e.g. {"reference": "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A", "display": "GARISSA COUNTY REFERRAL HOSPITAL"}
            OrganizationReference organizationReference = toOrganizationReference(currentNode);
            if (organizationReference != null) {
                organizationReferencesInOrder.add(organizationReference);
            }
            // Then descend into every field, in field order: a reference can sit at any depth.
            // e.g. "entry" → [0] → "resource" → "performer" → [0] → "actor"
            for (Map.Entry<String, JsonNode> childField : currentNode.properties()) {
                collectOrganizationReferences(childField.getValue(), organizationReferencesInOrder);
            }
        } else if (currentNode.isArray()) {
            // Arrays keep their order, so entry[3] is visited before entry[5].
            // e.g. "entry": [Practitioner, PractitionerRole, Patient, Organization, Location, MedicationDispense, Provenance]
            for (JsonNode arrayElement : currentNode) {
                collectOrganizationReferences(arrayElement, organizationReferencesInOrder);
            }
        }
        // Strings, numbers, booleans and nulls hold no references — nothing to do.
    }

    /**
     * Reads one JSON object as a KE-SHRF Organization reference, when it is one.
     *
     * @param candidateReferenceNode a JSON object, e.g. {@code {"reference":
     *                               "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A",
     *                               "display": "GARISSA COUNTY REFERRAL HOSPITAL"}}
     * @return the facility ID and display it names, e.g. {@code OrganizationReference(
     *         "KE-SHRF-B333FEBC-94EA-40DF-A89A", "GARISSA COUNTY REFERRAL HOSPITAL")}; {@code null}
     *         for any other object, including an Organization reference to a non-KE-SHRF ID
     */
    private static OrganizationReference toOrganizationReference(JsonNode candidateReferenceNode) {
        // Step 1: only a string "reference" field can name an Organization.
        // e.g. {"reference": "Practitioner/KE-SHRPR-E569D57C-24E1-4D5C-89F6"} → read, but rejected in step 2
        JsonNode referenceValueNode = candidateReferenceNode.get(REFERENCE_FIELD);
        if (referenceValueNode == null || !referenceValueNode.isString()) {
            return null;
        }

        // Step 2: the reference string must start with exactly "Organization/".
        // e.g. "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A" → kept; "Location/FID-07-115028-8", "#org-1" → skipped
        String referenceValue = referenceValueNode.asString().strip();
        if (!referenceValue.startsWith(ORGANIZATION_REFERENCE_PREFIX)) {
            return null;
        }

        // Step 3: the facility ID is the text after the prefix, up to any further "/".
        // e.g. "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"            → "KE-SHRF-B333FEBC-94EA-40DF-A89A"
        //      "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A/_history/2" → "KE-SHRF-B333FEBC-94EA-40DF-A89A"
        String referenceValueAfterPrefix = referenceValue.substring(ORGANIZATION_REFERENCE_PREFIX.length());
        int nextSlashIndex = referenceValueAfterPrefix.indexOf('/');
        String facilityId = (nextSlashIndex >= 0
                ? referenceValueAfterPrefix.substring(0, nextSlashIndex)
                : referenceValueAfterPrefix).strip();

        // Step 4: only a KE-SHRF facility ID counts (case ignored); any other ID, or nothing at
        // all after "Organization/", is skipped.
        // e.g. "KE-SHRF-B333FEBC-94EA-40DF-A89A" → kept; "FID-07-115028-8", "0030", "" → skipped
        if (!facilityId.regionMatches(true, 0, KENYA_SHR_FACILITY_ID_PREFIX, 0, KENYA_SHR_FACILITY_ID_PREFIX.length())) {
            return null;
        }

        // Step 5: the display is the facility name; absent or blank means "no name on this one".
        // e.g. {"display": "GARISSA COUNTY REFERRAL HOSPITAL"} → "GARISSA COUNTY REFERRAL HOSPITAL"; no display → null
        JsonNode displayValueNode = candidateReferenceNode.get(DISPLAY_FIELD);
        String facilityDisplayName = displayValueNode != null && displayValueNode.isString()
                && !displayValueNode.asString().isBlank()
                ? displayValueNode.asString().strip()
                : null;
        return new OrganizationReference(facilityId, facilityDisplayName);
    }

    /**
     * @param organizationReferencesInOrder every KE-SHRF Organization reference in the bundle, in order
     * @param facilityId                    the facility whose name is wanted, e.g. {@code
     *                                      "KE-SHRF-B333FEBC-94EA-40DF-A89A"}
     * @return the first non-null display among references to {@code facilityId}; {@code null}
     *         when none of them carries one
     */
    private static String firstDisplayNameForFacility(List<OrganizationReference> organizationReferencesInOrder, String facilityId) {
        for (OrganizationReference organizationReference : organizationReferencesInOrder) {
            if (organizationReference.facilityId().equals(facilityId) && organizationReference.displayName() != null) {
                return organizationReference.displayName();
            }
        }
        return null;
    }

    /**
     * One {@code Organization/KE-SHRF-} reference found in the bundle.
     *
     * @param facilityId  the text after {@code Organization/}, e.g. {@code "KE-SHRF-B333FEBC-94EA-40DF-A89A"}
     * @param displayName the reference's {@code display}, e.g. {@code "GARISSA COUNTY REFERRAL HOSPITAL"};
     *                    {@code null} when absent or blank
     */
    private record OrganizationReference(String facilityId, String displayName) {
    }
}
