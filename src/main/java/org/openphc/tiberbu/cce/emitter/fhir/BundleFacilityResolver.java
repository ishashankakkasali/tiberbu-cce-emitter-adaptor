package org.openphc.tiberbu.cce.emitter.fhir;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves ONE facility (ID and display name) for a whole inbound tibERbu bundle, by scanning
 * every entry of the bundle for facility references: {@code Organization/} or {@code Location/}
 * references to a {@code KE-SHRF-<id>} or an {@code FID-<id>}. The result is attached to every
 * CloudEvent built from that bundle.
 *
 * <p><b>Why the whole bundle, not one field per resource type.</b> tibERbu names the facility in
 * different places in different bundles: {@code Encounter.serviceProvider}, {@code
 * Consent.organization}, {@code Location.managingOrganization}, {@code
 * Provenance.agent[].onBehalfOf}, {@code MedicationDispense.performer[].actor}, {@code
 * Procedure.location}, and more. Many clinical resources (Condition, Observation,
 * MedicationRequest) carry no facility of their own, but their bundle still does, on a sibling
 * entry. Scanning the whole bundle gives every event in it the same facility.
 *
 * <p><b>Why two ID kinds.</b> tibERbu names one facility in two ways: a Kenya SHR facility ID
 * ({@code KE-SHRF-85959216-F689-4BE5-9F92}) and a facility registry code ({@code
 * FID-07-115028-8}). Some bundles carry only one of them.
 *
 * <p><b>The rule.</b>
 * <ol>
 *   <li>Every JSON object anywhere in the bundle with a {@code reference} string is read, in
 *       document order (entry order, then field order within each entry). Every entry counts,
 *       Patient included, and so do references inside {@code extension}s. The ID is the text
 *       after the resource type's {@code /}, up to the next {@code /}.</li>
 *   <li>A reference is a facility reference only when it is one of (prefixes matched with case
 *       ignored):
 *       <ul>
 *         <li>{@code Organization/KE-SHRF-…} or {@code Location/KE-SHRF-…} — a KE-SHRF facility
 *             reference;</li>
 *         <li>{@code Organization/FID-…} or {@code Location/FID-…} — an FID facility
 *             reference.</li>
 *       </ul>
 *       Anything else is ignored entirely, e.g. {@code Organization/0030}, {@code
 *       Practitioner/…}. The ID is kept exactly as sent: {@code
 *       Location/KE-SHRF-85959216-F689-4BE5-9F92-location} gives {@code
 *       KE-SHRF-85959216-F689-4BE5-9F92-location}, a different ID from its Organization's.</li>
 *   <li>The facility ID is the FIRST KE-SHRF facility reference found (Organization or
 *       Location). Only when the bundle has none is it the FIRST FID facility reference
 *       (Organization or Location).</li>
 *   <li>The facility name is the first {@code display} among the facility references (Organization
 *       or Location) to that SAME ID. A display on a reference to any other ID is never used;
 *       when no reference to the same ID has one, the name is {@code null}.</li>
 *   <li>No facility reference anywhere in the bundle → {@code null}: the events carry no
 *       facility.</li>
 * </ol>
 *
 * <p><b>Every facility, for the filter.</b> {@link #resolveAllFromRequestBody(String)} returns
 * EVERY distinct facility the bundle names, each with its own name, in priority order: the
 * KE-SHRF IDs in bundle order, then the FID IDs in bundle order. The facility filter picks the
 * first one on its allowlist, so a matched KE-SHRF ID wins over a matched FID; the rule above
 * (the first one) applies when the filter is off.
 * e.g. a bundle naming {@code Location/FID-234} then {@code Organization/KE-SHRF-0001} →
 * {@code [FacilityDetails("KE-SHRF-0001", …), FacilityDetails("FID-234", …)]}.
 *
 * <p>Example 1 — a MedicationDispense bundle (abridged from a real tibERbu sample) naming both
 * ID kinds:
 * <pre>{@code
 * entry[4] Location.managingOrganization  → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * entry[5] MedicationDispense.performer[1].actor
 *                                         → {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}
 * entry[5] MedicationDispense.location    → {"reference": "Location/FID-07-115028-8"}
 * entry[6] Provenance.agent[0].onBehalfOf → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * }</pre>
 * resolves to {@code FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null)}: KE-SHRF wins over
 * FID, and neither KE-SHRF reference carries a display (the FID's display names a different ID).
 *
 * <p>Example 2 — a Procedure bundle (abridged from a real tibERbu sample) naming only an FID:
 * <pre>{@code
 * entry[3] Procedure.location → {"reference": "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}
 * }</pre>
 * resolves to {@code FacilityDetails("FID-37-119138-5", "ESHIKHUYU DISPENSARY")}: no KE-SHRF
 * reference, so the first FID reference is the facility, named by its own display.
 */
@Component
public class BundleFacilityResolver {

    private static final Logger log = LoggerFactory.getLogger(BundleFacilityResolver.class);

    /** The outer envelope key that wraps the Bundle: {@code {"meta": {...}, "resource": {"resourceType": "Bundle", ...}}}. */
    private static final String ENVELOPE_RESOURCE_FIELD = "resource";

    /** The FHIR Reference field holding the literal reference string, e.g. {@code "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}. */
    private static final String REFERENCE_FIELD = "reference";

    /** The FHIR Reference field holding the human-readable name, e.g. {@code "ESHIKHUYU DISPENSARY"}. */
    private static final String DISPLAY_FIELD = "display";

    /** Reference strings with this prefix may name a KE-SHRF or an FID facility. */
    private static final String ORGANIZATION_REFERENCE_PREFIX = "Organization/";

    /** Reference strings with this prefix may name a KE-SHRF or an FID facility. */
    private static final String LOCATION_REFERENCE_PREFIX = "Location/";

    /** Kenya SHR facility IDs start with this (case ignored), e.g. {@code KE-SHRF-85959216-F689-4BE5-9F92}. */
    private static final String KENYA_SHR_FACILITY_ID_PREFIX = "KE-SHRF-";

    /** Facility registry codes start with this (case ignored), e.g. {@code FID-07-115028-8}. */
    private static final String FACILITY_REGISTRY_ID_PREFIX = "FID-";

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
     *         resource} object, or names no facility reference anywhere
     */
    public FacilityDetails resolveFromRequestBody(String rawRequestBody) {
        return resolveAllFromRequestBody(rawRequestBody).defaultFacility();
    }

    /**
     * Resolves every facility the bundle in one raw {@code POST /inbound} body names, in priority
     * order (KE-SHRF IDs first), for the facility filter to choose from.
     *
     * @param rawRequestBody the request body exactly as received, e.g. {@code {"meta": {...},
     *                       "resource": {"resourceType": "Bundle", "entry": [...]}}}
     * @return never {@code null}; {@link ResolvedBundleFacility#NONE} when the body is not JSON,
     *         has no {@code resource} object, or names no facility reference anywhere
     */
    public ResolvedBundleFacility resolveAllFromRequestBody(String rawRequestBody) {
        // Step 1: a blank body has nothing to scan.
        // e.g. "" or "   " → NONE
        if (rawRequestBody == null || rawRequestBody.isBlank()) {
            return ResolvedBundleFacility.NONE;
        }

        // Step 2: parse the body; a body that is not JSON names no facility (it is reported
        // "ignored" elsewhere, never as an error).
        // e.g. "not json" → NONE
        JsonNode requestBodyNode;
        try {
            requestBodyNode = objectMapper.readTree(rawRequestBody);
        } catch (JacksonException malformedJson) {
            log.debug("Request body is not valid JSON — no facility to resolve: {}", malformedJson.getMessage());
            return ResolvedBundleFacility.NONE;
        }

        // Step 3: scan only the bundle under the envelope's "resource" key, never "meta".
        // e.g. {"meta": {"traceId": "b3e9406a69"}, "resource": {"resourceType": "Bundle", ...}}
        //      → scan {"resourceType": "Bundle", ...}
        JsonNode bundleNode = requestBodyNode.get(ENVELOPE_RESOURCE_FIELD);
        if (bundleNode == null || !bundleNode.isObject()) {
            return ResolvedBundleFacility.NONE;
        }
        return resolveAllFromNode(bundleNode);
    }

    /**
     * Resolves the facility named anywhere under one JSON node — a whole bundle, or a single
     * resource.
     *
     * @param nodeToScan the JSON to scan, e.g. a Bundle node or one Consent resource node
     * @return the facility chosen and named as described on the class; {@code null} when there is
     *         no facility reference
     */
    public FacilityDetails resolveFromNode(JsonNode nodeToScan) {
        return resolveAllFromNode(nodeToScan).defaultFacility();
    }

    /**
     * Resolves every facility named anywhere under one JSON node, in priority order (KE-SHRF IDs
     * first).
     *
     * @param nodeToScan the JSON to scan, e.g. a Bundle node or one Consent resource node
     * @return never {@code null}; every facility named there, in priority order; {@link
     *         ResolvedBundleFacility#NONE} when there is no facility reference
     */
    public ResolvedBundleFacility resolveAllFromNode(JsonNode nodeToScan) {
        // Step 1: collect every facility reference, in document order; any other reference
        // (e.g. "Organization/0030", "Practitioner/…") is never collected.
        // e.g. [FacilityReference("KE-SHRF-85959216-F689-4BE5-9F92", null, KENYA_SHR),
        //       FacilityReference("FID-07-115028-8", "SANKURI HEALTH CENTRE", FACILITY_REGISTRY),
        //       FacilityReference("FID-07-115028-8", null, FACILITY_REGISTRY),
        //       FacilityReference("KE-SHRF-85959216-F689-4BE5-9F92", null, KENYA_SHR)]
        List<FacilityReference> facilityReferencesInOrder = new ArrayList<>();
        collectFacilityReferences(nodeToScan, facilityReferencesInOrder);

        // Step 2: order the distinct facility IDs by priority — every KE-SHRF ID (Organization or
        // Location) in bundle order, then every FID ID (Organization or Location) in bundle order.
        // e.g. the list above → ["KE-SHRF-85959216-F689-4BE5-9F92", "FID-07-115028-8"]
        // e.g. "Location/FID-234" first, then "Organization/KE-SHRF-0001" → ["KE-SHRF-0001", "FID-234"]
        // e.g. "Location/KE-SHRF-85959216-F689-4BE5-9F92-location" → "KE-SHRF-85959216-F689-4BE5-9F92-location" (kept as sent)
        Set<String> facilityIdsInPriorityOrder = new LinkedHashSet<>();
        facilityIdsInPriorityOrder.addAll(distinctFacilityIdsOfKind(facilityReferencesInOrder, FacilityIdKind.KENYA_SHR));
        facilityIdsInPriorityOrder.addAll(distinctFacilityIdsOfKind(facilityReferencesInOrder, FacilityIdKind.FACILITY_REGISTRY));

        // Step 3: name each one — the first display on a reference (Organization or Location) to
        // that SAME facility ID; a display on a reference to any other ID is never used.
        // e.g. "FID-07-115028-8" → "SANKURI HEALTH CENTRE" from its Organization reference
        // e.g. "KE-SHRF-85959216-F689-4BE5-9F92" → null: none of its own references has a display
        List<FacilityDetails> facilityCandidatesInPriorityOrder = new ArrayList<>();
        for (String facilityId : facilityIdsInPriorityOrder) {
            facilityCandidatesInPriorityOrder.add(
                    new FacilityDetails(facilityId, firstDisplayNameForFacility(facilityReferencesInOrder, facilityId)));
        }

        // Step 4: the first candidate is the bundle's facility when there is no allowlist to match;
        // the facility filter picks among all of them otherwise.
        // e.g. → [FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null),
        //         FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE")]
        log.debug("Resolved bundle facility candidates {}", facilityCandidatesInPriorityOrder);
        return new ResolvedBundleFacility(List.copyOf(facilityCandidatesInPriorityOrder));
    }

    /**
     * Walks {@code currentNode} depth-first and appends every facility reference it finds to
     * {@code facilityReferencesInOrder}, in document order.
     *
     * @param currentNode               the node being visited, e.g. one bundle entry, or the
     *                                  {@code performer} array of a MedicationDispense
     * @param facilityReferencesInOrder where found references are appended
     */
    private void collectFacilityReferences(JsonNode currentNode, List<FacilityReference> facilityReferencesInOrder) {
        if (currentNode.isObject()) {
            // An object may itself be a FHIR Reference naming a facility.
            // e.g. {"reference": "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}
            FacilityReference facilityReference = toFacilityReference(currentNode);
            if (facilityReference != null) {
                facilityReferencesInOrder.add(facilityReference);
            }
            // Then descend into every field, in field order: a reference can sit at any depth.
            // e.g. "entry" → [0] → "resource" → "performer" → [0] → "actor"
            for (Map.Entry<String, JsonNode> childField : currentNode.properties()) {
                collectFacilityReferences(childField.getValue(), facilityReferencesInOrder);
            }
        } else if (currentNode.isArray()) {
            // Arrays keep their order, so entry[3] is visited before entry[5].
            // e.g. "entry": [Practitioner, PractitionerRole, Patient, Organization, Location, MedicationDispense, Provenance]
            for (JsonNode arrayElement : currentNode) {
                collectFacilityReferences(arrayElement, facilityReferencesInOrder);
            }
        }
        // Strings, numbers, booleans and nulls hold no references — nothing to do.
    }

    /**
     * Reads one JSON object as a facility reference, when it is one.
     *
     * @param candidateReferenceNode a JSON object, e.g. {@code {"reference":
     *                               "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}}
     * @return the facility ID, display and ID kind it names, e.g. {@code FacilityReference(
     *         "FID-37-119138-5", "ESHIKHUYU DISPENSARY", FACILITY_REGISTRY)}; {@code null} for
     *         any other object
     */
    private static FacilityReference toFacilityReference(JsonNode candidateReferenceNode) {
        // Step 1: only a string "reference" field can name a facility.
        // e.g. {"reference": "Practitioner/KE-SHRPR-E569D57C-24E1-4D5C-89F6"} → read, but rejected in step 2
        JsonNode referenceValueNode = candidateReferenceNode.get(REFERENCE_FIELD);
        if (referenceValueNode == null || !referenceValueNode.isString()) {
            return null;
        }

        // Step 2: the reference string must start with exactly "Organization/" or "Location/".
        // e.g. "Organization/KE-SHRF-…", "Location/KE-SHRF-…", "Location/FID-…" → kept;
        //      "Practitioner/…", "#org-1" → skipped
        String referenceValue = referenceValueNode.asString().strip();
        boolean isOrganizationReference = referenceValue.startsWith(ORGANIZATION_REFERENCE_PREFIX);
        boolean isLocationReference = referenceValue.startsWith(LOCATION_REFERENCE_PREFIX);
        if (!isOrganizationReference && !isLocationReference) {
            return null;
        }

        // Step 3: the facility ID is the text after the resource type's "/", up to any further "/".
        // e.g. "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"   → "KE-SHRF-B333FEBC-94EA-40DF-A89A"
        //      "Location/FID-07-115028-8/_history/2"            → "FID-07-115028-8"
        //      "Location/KE-SHRF-85959216-F689-4BE5-9F92-location" → "KE-SHRF-85959216-F689-4BE5-9F92-location"
        String referencePrefix = isOrganizationReference ? ORGANIZATION_REFERENCE_PREFIX : LOCATION_REFERENCE_PREFIX;
        String referenceValueAfterPrefix = referenceValue.substring(referencePrefix.length());
        int nextSlashIndex = referenceValueAfterPrefix.indexOf('/');
        String facilityId = (nextSlashIndex >= 0
                ? referenceValueAfterPrefix.substring(0, nextSlashIndex)
                : referenceValueAfterPrefix).strip();

        // Step 4: classify the ID (case ignored), the same for an Organization or a Location;
        // anything that is neither kind is skipped.
        // e.g. "KE-SHRF-85959216-F689-4BE5-9F92"          → KENYA_SHR
        //      "KE-SHRF-85959216-F689-4BE5-9F92-location" → KENYA_SHR
        //      "FID-37-119138-5"                          → FACILITY_REGISTRY
        //      "0030", ""                                 → skipped
        FacilityIdKind facilityIdKind;
        if (startsWithIgnoringCase(facilityId, KENYA_SHR_FACILITY_ID_PREFIX)) {
            facilityIdKind = FacilityIdKind.KENYA_SHR;
        } else if (startsWithIgnoringCase(facilityId, FACILITY_REGISTRY_ID_PREFIX)) {
            facilityIdKind = FacilityIdKind.FACILITY_REGISTRY;
        } else {
            return null;
        }

        // Step 5: the display is the facility name; absent or blank means "no name on this one".
        // e.g. {"display": "ESHIKHUYU DISPENSARY"} → "ESHIKHUYU DISPENSARY"; no display → null
        JsonNode displayValueNode = candidateReferenceNode.get(DISPLAY_FIELD);
        String facilityDisplayName = displayValueNode != null && displayValueNode.isString()
                && !displayValueNode.asString().isBlank()
                ? displayValueNode.asString().strip()
                : null;
        return new FacilityReference(facilityId, facilityDisplayName, facilityIdKind);
    }

    /**
     * @param candidateValue the value to test, e.g. {@code "fid-07-115028-8"}
     * @param expectedPrefix the prefix, e.g. {@code "FID-"}
     * @return whether {@code candidateValue} starts with {@code expectedPrefix}, case ignored
     */
    private static boolean startsWithIgnoringCase(String candidateValue, String expectedPrefix) {
        return candidateValue.regionMatches(true, 0, expectedPrefix, 0, expectedPrefix.length());
    }

    /**
     * @param facilityReferencesInOrder every facility reference in the bundle, in order
     * @param wantedFacilityIdKind      the kind wanted, e.g. {@link FacilityIdKind#KENYA_SHR}
     * @return the distinct IDs of that kind, in bundle order, e.g. {@code
     *         ["KE-SHRF-85959216-F689-4BE5-9F92"]}; empty when there is none
     */
    private static Set<String> distinctFacilityIdsOfKind(List<FacilityReference> facilityReferencesInOrder, FacilityIdKind wantedFacilityIdKind) {
        Set<String> distinctFacilityIds = new LinkedHashSet<>();
        for (FacilityReference facilityReference : facilityReferencesInOrder) {
            if (facilityReference.facilityIdKind() == wantedFacilityIdKind) {
                distinctFacilityIds.add(facilityReference.facilityId());
            }
        }
        return distinctFacilityIds;
    }

    /**
     * @param facilityReferencesInOrder every facility reference in the bundle, in order
     * @param facilityId                the facility whose name is wanted, e.g. {@code
     *                                  "FID-37-119138-5"}
     * @return the first non-null display among references to {@code facilityId}, Organization or
     *         Location; {@code null} when none of them carries one
     */
    private static String firstDisplayNameForFacility(List<FacilityReference> facilityReferencesInOrder, String facilityId) {
        for (FacilityReference facilityReference : facilityReferencesInOrder) {
            if (facilityReference.facilityId().equals(facilityId) && facilityReference.displayName() != null) {
                return facilityReference.displayName();
            }
        }
        return null;
    }

    /** The two ways tibERbu identifies a facility. */
    private enum FacilityIdKind {
        /** A Kenya SHR facility ID on an Organization or Location reference, e.g. {@code KE-SHRF-85959216-F689-4BE5-9F92}. */
        KENYA_SHR,
        /** A facility registry code on an Organization or Location reference, e.g. {@code FID-07-115028-8}. */
        FACILITY_REGISTRY
    }

    /**
     * One facility reference found in the bundle.
     *
     * @param facilityId     the text after {@code Organization/} or {@code Location/}, e.g. {@code
     *                       "FID-37-119138-5"}
     * @param displayName    the reference's {@code display}, e.g. {@code "ESHIKHUYU DISPENSARY"};
     *                       {@code null} when absent or blank
     * @param facilityIdKind which kind of ID it is, e.g. {@link FacilityIdKind#FACILITY_REGISTRY}
     */
    private record FacilityReference(String facilityId, String displayName, FacilityIdKind facilityIdKind) {
    }
}
