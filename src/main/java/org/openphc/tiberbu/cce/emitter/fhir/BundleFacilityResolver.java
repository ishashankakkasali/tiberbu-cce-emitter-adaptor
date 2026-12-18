package org.openphc.tiberbu.cce.emitter.fhir;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Finds the facility of an inbound tibERbu bundle by scanning the whole bundle for {@code
 * Organization/<id>} and then {@code Location/<id>} references, checking each ID against the
 * facility allowlist as it is found and stopping at the first allowed one. That facility is
 * stamped on every CloudEvent built from the bundle.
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
 *   <li>Pass 1 scans the Organization references: each ID found is checked against the allowlist,
 *       and the scan stops at the first allowed one. An ID already checked is not checked
 *       again.</li>
 *   <li>Pass 2 runs only when pass 1 found no allowed ID (no Organization reference at all, or
 *       none of them allowed): it scans the Location references the same way.</li>
 *   <li>The allowed ID's name is the {@code display} of the reference it was found on, or {@code
 *       null} when that reference has none. No other reference is read for the name.</li>
 *   <li>With no allowlist every ID is allowed, so the first Organization ID wins, else the first
 *       Location ID. No Organization or Location reference anywhere in the bundle → no facility:
 *       the events carry none, and always pass the filter.</li>
 * </ol>
 *
 * <p>Example — a MedicationDispense bundle (abridged from a real tibERbu sample), allowlist {@code
 * [FID-07-115028-8]}:
 * <pre>{@code
 * entry[4] Location.managingOrganization  → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * entry[5] MedicationDispense.performer[1].actor
 *                                         → {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}
 * entry[5] MedicationDispense.location    → {"reference": "Location/FID-07-115028-8"}
 * entry[6] Provenance.agent[0].onBehalfOf → {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}
 * }</pre>
 * Pass 1 checks {@code KE-SHRF-85959216-F689-4BE5-9F92} (not allowed), then {@code
 * FID-07-115028-8} (allowed) and stops; entry[6] is never read and pass 2 never runs. The bundle is
 * stamped {@code FID-07-115028-8} / {@code SANKURI HEALTH CENTRE}.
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

    /** Organization references are scanned first (pass 1). */
    private static final String ORGANIZATION_REFERENCE_PREFIX = "Organization/";

    /** Location references are scanned only when no Organization ID is allowed (pass 2). */
    private static final String LOCATION_REFERENCE_PREFIX = "Location/";

    private final ObjectMapper objectMapper;

    public BundleFacilityResolver(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Finds the bundle's facility in one raw {@code POST /inbound} body: the first Organization ID
     * the allowlist allows, else the first Location ID it allows.
     *
     * @param rawRequestBody    the request body exactly as received, e.g. {@code {"meta": {...},
     *                          "resource": {"resourceType": "Bundle", "entry": [...]}}}
     * @param isFacilityAllowed the allowlist check, e.g. {@code FacilityFilter::isFacilityAllowed};
     *                          it allows every ID when no allowlist is configured
     * @return never {@code null}: the allowed facility and the IDs checked; {@link
     *         ResolvedBundleFacility#NONE} when the body is not JSON, has no {@code resource}
     *         object, or names no facility reference anywhere
     */
    public ResolvedBundleFacility resolveFromRequestBody(String rawRequestBody, Predicate<String> isFacilityAllowed) {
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
        return resolveFromNode(bundleNode, isFacilityAllowed);
    }

    /**
     * Finds the facility named under one JSON node: the first Organization ID the allowlist
     * allows, else the first Location ID it allows.
     *
     * @param nodeToScan        the JSON to scan, e.g. a Bundle node or one Consent resource node
     * @param isFacilityAllowed the allowlist check; it allows every ID when no allowlist is configured
     * @return never {@code null}: the allowed facility (or {@code null}) and every ID checked
     */
    public ResolvedBundleFacility resolveFromNode(JsonNode nodeToScan, Predicate<String> isFacilityAllowed) {
        // Every distinct ID checked so far, in the order checked; kept for the skip reason.
        Set<String> checkedFacilityIds = new LinkedHashSet<>();

        // Pass 1: scan the Organization references; stop at the first ID the allowlist allows.
        // e.g. allowlist [FID-07-115028-8]: "Organization/KE-SHRF-85959216-F689-4BE5-9F92" → not
        //      allowed, keep scanning; "Organization/FID-07-115028-8" → allowed, stop
        FacilityReference allowedFacilityReference = scanUntilFirstAllowedFacility(
                nodeToScan, ReferenceType.ORGANIZATION, isFacilityAllowed, checkedFacilityIds);

        // Pass 2: only when no Organization ID is allowed — none in the bundle, or none listed —
        // scan the Location references the same way.
        // e.g. no Organization reference, "Location/FID-37-119138-5" allowed → stop there
        // e.g. allowlist [FID-234]: "Organization/KE-SHRF-0001" not allowed → "Location/FID-234" allowed
        if (allowedFacilityReference == null) {
            allowedFacilityReference = scanUntilFirstAllowedFacility(
                    nodeToScan, ReferenceType.LOCATION, isFacilityAllowed, checkedFacilityIds);
        }

        // Neither pass found an allowed ID: the facility is null. checkedFacilityIds tells the
        // filter which case it is — empty means the bundle names no facility (passes), otherwise
        // every ID was checked and none is allowed (skipped).
        // e.g. no Organization or Location reference      → (null, [])
        // e.g. allowlist [FID-234], KE-SHRF-0001 + FID-999 → (null, [KE-SHRF-0001, FID-999])
        if (allowedFacilityReference == null) {
            log.debug("No allowed facility in bundle; checked facility ids {}", checkedFacilityIds);
            return new ResolvedBundleFacility(null, List.copyOf(checkedFacilityIds));
        }

        // The name is the display on the reference the allowed ID was found on, passed as is: null
        // when that reference has none.
        // e.g. "Organization/FID-07-115028-8" display "SANKURI HEALTH CENTRE" → "SANKURI HEALTH CENTRE"
        // e.g. "Organization/KE-SHRF-85959216-F689-4BE5-9F92", no display → null
        FacilityDetails allowedFacility = new FacilityDetails(
                allowedFacilityReference.facilityId(), allowedFacilityReference.displayName());
        log.debug("Resolved bundle facility {} after checking {}", allowedFacility, checkedFacilityIds);
        return new ResolvedBundleFacility(allowedFacility, List.copyOf(checkedFacilityIds));
    }

    /**
     * One pass: walks the references of one type in document order, checks each new ID against
     * the allowlist, and stops at the first allowed one.
     *
     * @param nodeToScan          the bundle (or resource) to scan
     * @param referenceTypeToScan {@link ReferenceType#ORGANIZATION} for pass 1, {@link
     *                            ReferenceType#LOCATION} for pass 2
     * @param isFacilityAllowed   the allowlist check
     * @param checkedFacilityIds  every ID checked so far; each new ID is added, and an ID already in
     *                            it is not checked again
     * @return the reference holding the first allowed ID; {@code null} when no ID of this type is
     *         allowed
     */
    private static FacilityReference scanUntilFirstAllowedFacility(
            JsonNode nodeToScan, ReferenceType referenceTypeToScan,
            Predicate<String> isFacilityAllowed, Set<String> checkedFacilityIds) {
        return findFirstFacilityReference(nodeToScan, facilityReference -> {
            // e.g. pass 1 reaching "Location/FID-234" → not this pass's type, move on
            if (facilityReference.referenceType() != referenceTypeToScan) {
                return false;
            }
            // e.g. "Organization/KE-SHRF-0001" a second time → already checked and not allowed, move on
            if (!checkedFacilityIds.add(facilityReference.facilityId())) {
                return false;
            }
            // e.g. allowlist [30500], "Organization/30500" → allowed, the scan stops here
            return isFacilityAllowed.test(facilityReference.facilityId());
        });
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
        // remember which, because Organizations are scanned before Locations.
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

    /** The two reference types that name a facility, in the order they are scanned. */
    private enum ReferenceType {
        /** {@code Organization/<id>} — pass 1. */
        ORGANIZATION,
        /** {@code Location/<id>} — pass 2, only when no Organization ID is allowed. */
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
