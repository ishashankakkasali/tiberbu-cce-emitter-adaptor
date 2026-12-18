package org.openphc.tiberbu.cce.emitter.fhir;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.function.Predicate;

/**
 * Finds the facility of an inbound tibERbu bundle: the first {@code Organization/<id>} reference
 * anywhere in the bundle, else the first {@code Location/<id>} reference. That facility is stamped
 * on every CloudEvent built from the bundle; the facility filter then checks it against the
 * allowlist, outside this class.
 *
 * <p><b>Why the whole bundle, not one field per resource type.</b> tibERbu names the facility in
 * different places in different bundles: {@code Encounter.serviceProvider}, {@code
 * Consent.organization}, {@code Location.managingOrganization}, {@code
 * Provenance.agent[].onBehalfOf}, {@code MedicationDispense.performer[].actor}, {@code
 * Procedure.location}, and more. Many clinical resources (Condition, Observation,
 * MedicationRequest) carry no facility of their own, but their bundle still does, on a sibling
 * entry. Scanning the whole bundle gives every event in it the same facility.
 *
 * <p><b>The rule.</b>
 * <ol>
 *   <li>Every JSON object anywhere in the bundle with a {@code reference} string is read, in
 *       document order (entry order, then field order within each entry). Every entry counts,
 *       Patient included, and so do references inside {@code extension}s.</li>
 *   <li>A reference is a facility reference when it starts with exactly {@code Organization/} or
 *       {@code Location/}. The ID is the text after that {@code /}, up to the next {@code /}, kept
 *       exactly as sent — any ID counts, whatever its pattern: {@code KE-SHRF-…}, {@code FID-…},
 *       {@code 30500}, {@code KE-SHRF-…-location}. Every other reference is ignored, e.g. {@code
 *       Practitioner/…}, a contained {@code #…} or an absolute URL.</li>
 *   <li>Pass 1 looks for the first Organization reference and returns its ID, whatever it is; the
 *       scan stops there.</li>
 *   <li>Pass 2 runs only when the bundle has no Organization reference: it returns the first
 *       Location reference's ID the same way.</li>
 *   <li>The name is the {@code display} on that same reference, as is; {@code null} when it has
 *       none. No other reference is read for the name.</li>
 *   <li>No Organization or Location reference anywhere in the bundle → no facility ({@code
 *       null}).</li>
 * </ol>
 *
 * <p>Example — a MedicationDispense bundle (abridged from a real tibERbu sample):
 * <pre>{@code
 * entry[4] Location.managingOrganization  → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * entry[5] MedicationDispense.performer[1].actor
 *                                         → {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}
 * entry[5] MedicationDispense.location    → {"reference": "Location/FID-07-115028-8"}
 * }</pre>
 * Pass 1 stops at entry[4]: the bundle's facility is {@code KE-SHRF-85959216-F689-4BE5-9F92} with a
 * {@code null} name (that reference has no display). Nothing after it is read.
 */
@Component
public class BundleFacilityExtractor {

    private static final Logger log = LoggerFactory.getLogger(BundleFacilityExtractor.class);

    /** The outer envelope key that wraps the Bundle: {@code {"meta": {...}, "resource": {"resourceType": "Bundle", ...}}}. */
    private static final String ENVELOPE_RESOURCE_FIELD = "resource";

    /** The FHIR Reference field holding the literal reference string, e.g. {@code "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}. */
    private static final String REFERENCE_FIELD = "reference";

    /** The FHIR Reference field holding the human-readable name, e.g. {@code "ESHIKHUYU DISPENSARY"}. */
    private static final String DISPLAY_FIELD = "display";

    /** Organization references are looked for first (pass 1). */
    private static final String ORGANIZATION_REFERENCE_PREFIX = "Organization/";

    /** Location references are looked for only when there is no Organization reference (pass 2). */
    private static final String LOCATION_REFERENCE_PREFIX = "Location/";

    private final ObjectMapper objectMapper;

    public BundleFacilityExtractor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Finds the bundle's facility in one raw {@code POST /inbound} body: the first Organization
     * reference's ID, else the first Location reference's ID.
     *
     * @param rawRequestBody the request body exactly as received, e.g. {@code {"meta": {...},
     *                       "resource": {"resourceType": "Bundle", "entry": [...]}}}
     * @return the facility ID with its name; {@code null} when the body is not JSON, has no {@code
     *         resource} object, or names no Organization or Location reference anywhere
     */
    public FacilityDetails extractFromRequestBody(String rawRequestBody) {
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
            log.debug("Request body is not valid JSON — no facility to extract: {}", malformedJson.getMessage());
            return null;
        }

        // Step 3: scan only the bundle under the envelope's "resource" key, never "meta".
        // e.g. {"meta": {"traceId": "b3e9406a69"}, "resource": {"resourceType": "Bundle", ...}}
        //      → scan {"resourceType": "Bundle", ...}
        JsonNode bundleNode = requestBodyNode.get(ENVELOPE_RESOURCE_FIELD);
        if (bundleNode == null || !bundleNode.isObject()) {
            return null;
        }
        return extractFromNode(bundleNode);
    }

    /**
     * Finds the facility named under one JSON node — a whole bundle, or a single resource: the
     * first Organization reference's ID, else the first Location reference's ID.
     *
     * @param nodeToScan the JSON to scan, e.g. a Bundle node or one Consent resource node
     * @return the facility ID with its name; {@code null} when there is no Organization or
     *         Location reference
     */
    public FacilityDetails extractFromNode(JsonNode nodeToScan) {
        // Pass 1: the first Organization reference, whatever its ID; the scan stops there.
        // e.g. "Location/FID-37-119138-5" first, then "Organization/30500" → "Organization/30500"
        FacilityReference firstFacilityReference = findFirstFacilityReference(nodeToScan,
                facilityReference -> facilityReference.referenceType() == ReferenceType.ORGANIZATION);

        // Pass 2: only when the bundle has no Organization reference — the first Location reference.
        // e.g. a Procedure bundle naming only "Location/FID-37-119138-5" → that reference
        if (firstFacilityReference == null) {
            firstFacilityReference = findFirstFacilityReference(nodeToScan,
                    facilityReference -> facilityReference.referenceType() == ReferenceType.LOCATION);
        }

        // Neither pass found one → the bundle names no facility.
        // e.g. a Condition bundle naming only "Patient/…" and "Practitioner/…" → null
        if (firstFacilityReference == null) {
            log.debug("No Organization or Location reference in bundle — no facility");
            return null;
        }

        // The facility is that reference's ID and its display, as is: null when it has none.
        // e.g. "Organization/FID-07-115028-8" display "SANKURI HEALTH CENTRE" → (FID-07-115028-8, SANKURI HEALTH CENTRE)
        // e.g. "Organization/KE-SHRF-85959216-F689-4BE5-9F92", no display    → (KE-SHRF-85959216-F689-4BE5-9F92, null)
        FacilityDetails bundleFacility = new FacilityDetails(
                firstFacilityReference.facilityId(), firstFacilityReference.displayName());
        log.debug("Extracted bundle facility {}", bundleFacility);
        return bundleFacility;
    }

    /**
     * Walks {@code currentNode} depth-first, in document order, and returns the first facility
     * reference {@code stopCondition} accepts — the walk stops there and reads nothing further.
     *
     * @param currentNode   the node being visited, e.g. one bundle entry, or the {@code performer}
     *                      array of a MedicationDispense
     * @param stopCondition decides, per facility reference found, whether the walk stops at it
     * @return the reference the walk stopped at; {@code null} when it reached the end
     */
    private static FacilityReference findFirstFacilityReference(JsonNode currentNode, Predicate<FacilityReference> stopCondition) {
        if (currentNode.isObject()) {
            // An object may itself be a FHIR Reference naming a facility.
            // e.g. {"reference": "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}
            FacilityReference facilityReference = toFacilityReference(currentNode);
            if (facilityReference != null && stopCondition.test(facilityReference)) {
                return facilityReference;
            }
            // Then descend into every field, in field order: a reference can sit at any depth.
            // e.g. "entry" → [0] → "resource" → "performer" → [0] → "actor"
            for (Map.Entry<String, JsonNode> childField : currentNode.properties()) {
                FacilityReference foundInChild = findFirstFacilityReference(childField.getValue(), stopCondition);
                if (foundInChild != null) {
                    return foundInChild;
                }
            }
        } else if (currentNode.isArray()) {
            // Arrays keep their order, so entry[3] is visited before entry[5].
            // e.g. "entry": [Practitioner, PractitionerRole, Patient, Organization, Location, MedicationDispense, Provenance]
            for (JsonNode arrayElement : currentNode) {
                FacilityReference foundInElement = findFirstFacilityReference(arrayElement, stopCondition);
                if (foundInElement != null) {
                    return foundInElement;
                }
            }
        }
        // Strings, numbers, booleans and nulls hold no references.
        return null;
    }

    /**
     * Reads one JSON object as a facility reference, when it is one.
     *
     * @param candidateReferenceNode a JSON object, e.g. {@code {"reference":
     *                               "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}}
     * @return the facility ID, display and reference type it names, e.g. {@code FacilityReference(
     *         "FID-37-119138-5", "ESHIKHUYU DISPENSARY", LOCATION)}; {@code null} for any other
     *         object
     */
    private static FacilityReference toFacilityReference(JsonNode candidateReferenceNode) {
        // Step 1: only a string "reference" field can name a facility.
        // e.g. {"reference": "Practitioner/KE-SHRPR-E569D57C-24E1-4D5C-89F6"} → read, but rejected in step 2
        JsonNode referenceValueNode = candidateReferenceNode.get(REFERENCE_FIELD);
        if (referenceValueNode == null || !referenceValueNode.isString()) {
            return null;
        }

        // Step 2: the reference string must start with exactly "Organization/" or "Location/";
        // remember which, because Organizations are looked for before Locations.
        // e.g. "Organization/30500", "Location/FID-37-119138-5" → kept; "Practitioner/…", "#org-1" → skipped
        String referenceValue = referenceValueNode.asString().strip();
        ReferenceType referenceType;
        String referencePrefix;
        if (referenceValue.startsWith(ORGANIZATION_REFERENCE_PREFIX)) {
            referenceType = ReferenceType.ORGANIZATION;
            referencePrefix = ORGANIZATION_REFERENCE_PREFIX;
        } else if (referenceValue.startsWith(LOCATION_REFERENCE_PREFIX)) {
            referenceType = ReferenceType.LOCATION;
            referencePrefix = LOCATION_REFERENCE_PREFIX;
        } else {
            return null;
        }

        // Step 3: the facility ID is the text after the "/", up to any further "/", kept as sent —
        // whatever its pattern.
        // e.g. "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"         → "KE-SHRF-B333FEBC-94EA-40DF-A89A"
        //      "Organization/30500"                                   → "30500"
        //      "Location/FID-07-115028-8/_history/2"                  → "FID-07-115028-8"
        //      "Location/KE-SHRF-85959216-F689-4BE5-9F92-location"    → "KE-SHRF-85959216-F689-4BE5-9F92-location"
        String referenceValueAfterPrefix = referenceValue.substring(referencePrefix.length());
        int nextSlashIndex = referenceValueAfterPrefix.indexOf('/');
        String facilityId = (nextSlashIndex >= 0
                ? referenceValueAfterPrefix.substring(0, nextSlashIndex)
                : referenceValueAfterPrefix).strip();

        // Step 4: "Organization/" or "Location/" with nothing after it names no facility.
        // e.g. "Organization/" → skipped
        if (facilityId.isEmpty()) {
            return null;
        }

        // Step 5: the display is the facility name; absent or blank means "no name on this one".
        // e.g. {"display": "ESHIKHUYU DISPENSARY"} → "ESHIKHUYU DISPENSARY"; no display → null
        JsonNode displayValueNode = candidateReferenceNode.get(DISPLAY_FIELD);
        String facilityDisplayName = displayValueNode != null && displayValueNode.isString()
                && !displayValueNode.asString().isBlank()
                ? displayValueNode.asString().strip()
                : null;
        return new FacilityReference(facilityId, facilityDisplayName, referenceType);
    }

    /** The two reference types that name a facility, in the order they are looked for. */
    private enum ReferenceType {
        /** {@code Organization/<id>} — pass 1. */
        ORGANIZATION,
        /** {@code Location/<id>} — pass 2, only when the bundle has no Organization reference. */
        LOCATION
    }

    /**
     * One facility reference found in the bundle.
     *
     * @param facilityId    the text after {@code Organization/} or {@code Location/}, as sent, e.g.
     *                      {@code "FID-37-119138-5"}
     * @param displayName   the reference's {@code display}, e.g. {@code "ESHIKHUYU DISPENSARY"};
     *                      {@code null} when absent or blank
     * @param referenceType whether it is an Organization or a Location reference
     */
    private record FacilityReference(String facilityId, String displayName, ReferenceType referenceType) {
    }
}
