package org.openphc.tiberbu.cce.emitter.adaptor;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.openphc.tiberbu.cce.emitter.cloudevents.CloudEventEnvelopeBuilder;
import org.openphc.tiberbu.cce.emitter.config.EmitterProperties;
import org.openphc.tiberbu.cce.emitter.exception.FhirMappingException;
import org.openphc.tiberbu.cce.emitter.exception.PatientIdNotFoundException;
import org.openphc.tiberbu.cce.emitter.exception.FacilityFilterRejectedException;
import org.openphc.tiberbu.cce.emitter.fhir.BundleEntry;
import org.openphc.tiberbu.cce.emitter.fhir.BundleEntryExtractor;
import org.openphc.tiberbu.cce.emitter.fhir.BundleFacilityResolver;
import org.openphc.tiberbu.cce.emitter.fhir.FacilityDetails;
import org.openphc.tiberbu.cce.emitter.fhir.ResolvedBundleFacility;
import org.openphc.tiberbu.cce.emitter.fhir.FhirResourceParser;
import org.openphc.tiberbu.cce.emitter.fhir.PatientIdExtractor;
import org.openphc.tiberbu.cce.emitter.filter.FacilityFilter;
import org.openphc.tiberbu.cce.emitter.model.BundleEntryResult;
import org.openphc.tiberbu.cce.emitter.model.CloudEventDto;
import org.openphc.tiberbu.cce.emitter.model.InboundRequest;
import org.openphc.tiberbu.cce.emitter.model.SourceMetadata;
import org.openphc.tiberbu.cce.emitter.model.TransformationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Transforms one inbound tibERbu request into a list of per-entry outcomes —
 * every candidate bundle entry either ready to forward, or already terminal
 * (facility-filtered, or failed).
 *
 * <p>Per bundle: resolve ONE facility from the {@code Organization/} and {@code
 * Location/} references to {@code KE-SHRF-} or {@code FID-} IDs anywhere in the
 * bundle ({@link BundleFacilityResolver}). Per entry:
 * parse the FHIR resource (E4), extract the patient identifier (E5), build
 * {@link SourceMetadata} with the bundle's facility (E6/E8), enforce the
 * facility filter on that facility (E7), then build the CloudEvent (E8). Entries
 * are independent of each other — one entry's failure or filtering never
 * prevents the rest of the bundle from being attempted; see {@link
 * BundleEntryResult} and {@code InboundEventService} for how each entry's fate is
 * carried forward and eventually reported.
 *
 * <p>Forwarding to the Collector (E9) deliberately does NOT happen here —
 * {@link #processBundleEntries} only builds CloudEvents; {@code InboundEventService} calls
 * {@code CollectorForwardingService} itself, so it can populate MDC and
 * collect the final {@link TransformationResult} per entry in one place.
 */
@Component
public class SourceAdaptorService {

    private static final Logger log = LoggerFactory.getLogger(SourceAdaptorService.class);

    private static final String META_FIELD = "meta";
    private static final String TRACE_ID_FIELD = "traceId";

    /** The Collector stores {@code correlationid} in {@code inbound_event_log.correlation_id VARCHAR(100)}. */
    private static final int COLLECTOR_CORRELATION_ID_MAX_LENGTH = 100;

    private final BundleEntryExtractor bundleEntryExtractor;
    private final FhirResourceParser fhirResourceParser;
    private final PatientIdExtractor patientIdExtractor;
    private final BundleFacilityResolver bundleFacilityResolver;
    private final FacilityFilter facilityFilter;
    private final CloudEventEnvelopeBuilder cloudEventEnvelopeBuilder;
    private final ObjectMapper objectMapper;
    private final String sourceIdentifier;

    public SourceAdaptorService(
            BundleEntryExtractor bundleEntryExtractor,
            FhirResourceParser fhirResourceParser,
            PatientIdExtractor patientIdExtractor,
            BundleFacilityResolver bundleFacilityResolver,
            FacilityFilter facilityFilter,
            CloudEventEnvelopeBuilder cloudEventEnvelopeBuilder,
            ObjectMapper objectMapper,
            EmitterProperties emitterProperties) {
        this.bundleEntryExtractor = bundleEntryExtractor;
        this.fhirResourceParser = fhirResourceParser;
        this.patientIdExtractor = patientIdExtractor;
        this.bundleFacilityResolver = bundleFacilityResolver;
        this.facilityFilter = facilityFilter;
        this.cloudEventEnvelopeBuilder = cloudEventEnvelopeBuilder;
        this.objectMapper = objectMapper;
        this.sourceIdentifier = emitterProperties.source();
    }

    /**
     * Adapts every candidate entry in one inbound request.
     *
     * <p>Request-level metadata (source, correlation id, processing time,
     * request path, facility id and name) is resolved once, before the loop —
     * it's the same for every entry in the bundle. The facility comes from the
     * whole bundle, not from each entry's own fields: see {@link
     * BundleFacilityResolver}.
     *
     * @param inboundRequest the normalized inbound request
     * @return one {@link BundleEntryResult} per candidate bundle entry, in bundle
     *         order; empty when the body matches none of the bundle contract
     *         (not JSON, not a Bundle, empty {@code entry[]}, or every entry
     *         confirmed to be a Patient)
     */
    public List<BundleEntryResult> processBundleEntries(InboundRequest inboundRequest) {
        String rawRequestBody = inboundRequest.getRawBody();
        // skips any entry confirmed to be a Patient; every other entry comes back as a candidate
        List<BundleEntry> bundleEntries = bundleEntryExtractor.extract(rawRequestBody);
        if (bundleEntries.isEmpty()) {
            return List.of(); // no candidates at all — caller reports this as "ignored"
        }

        String correlationId = correlationIdFor(rawRequestBody); // same value stamped on every entry in this bundle
        OffsetDateTime eventTime = OffsetDateTime.now(ZoneOffset.UTC); // adaptor's own processing time, never meta.timestamp
        String sourcePath = inboundRequest.getRequestPath();

        // Every facility the bundle names, each with its own name, in priority order: KE-SHRF IDs
        // ("Organization/KE-SHRF-…" or "Location/KE-SHRF-…") in bundle order, then FID IDs
        // ("Organization/FID-…" or "Location/FID-…") in bundle order. The facility filter picks
        // one of them per entry below.
        // e.g. Location.managingOrganization → "Organization/KE-SHRF-85959216-F689-4BE5-9F92",
        //      MedicationDispense.performer  → "Organization/FID-07-115028-8" "SANKURI HEALTH CENTRE"
        //      → [FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null),
        //         FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE")]
        // e.g. no KE-SHRF or FID reference anywhere → NONE (empty)
        ResolvedBundleFacility resolvedBundleFacility = bundleFacilityResolver.resolveAllFromRequestBody(rawRequestBody);

        List<BundleEntryResult> bundleEntryResults = new ArrayList<>(bundleEntries.size());
        for (BundleEntry bundleEntry : bundleEntries) {
            // each entry is processed independently — one entry's failure never affects another
            bundleEntryResults.add(processBundleEntry(bundleEntry, resolvedBundleFacility, correlationId, eventTime, sourcePath));
        }
        return bundleEntryResults;
    }

    /**
     * Processes a single bundle entry through parsing, patient extraction,
     * the facility filter (which picks the facility to stamp from every facility the bundle
     * names), and CloudEvent building.
     *
     * <p>{@code patientId} is declared outside the try block on purpose:
     * if patient extraction itself throws, it's never assigned and stays
     * {@code null} in the resulting {@link TransformationResult#failed}; if
     * parsing succeeds and patient extraction does too, it survives into the
     * facility-filter and CloudEvent-building steps below it.
     */
    private BundleEntryResult processBundleEntry(
            BundleEntry bundleEntry, ResolvedBundleFacility resolvedBundleFacility,
            String correlationId, OffsetDateTime eventTime, String sourcePath) {
        String patientId = null; // declared here so it still reaches the FAILED result even if extraction itself throws
        try {
            IBaseResource resource = fhirResourceParser.parse(bundleEntry.resourceJson());
            patientId = patientIdExtractor.extract(resource);
            // The filter checks EVERY facility the bundle names against the allowlist and returns
            // the one to stamp: the first allowlisted (KE-SHRF before FID); with no allowlist, or no
            // facility, the first candidate (or none). Every entry of one bundle gets the same result.
            // e.g. allowlist [KE-SHRF-123, FID-234], bundle [KE-SHRF-0001, FID-234] → FID-234
            // e.g. allowlist [KE-SHRF-123, FID-234], bundle [KE-SHRF-123, FID-234]  → KE-SHRF-123
            // e.g. allowlist [KE-SHRF-123, FID-234], bundle [KE-SHRF-0001, FID-999] → SKIPPED
            FacilityDetails admittedFacility;
            try {
                admittedFacility = facilityFilter.selectAdmittedFacility(
                        resolvedBundleFacility.facilityCandidatesInPriorityOrder(), sourceIdentifier);
            } catch (FacilityFilterRejectedException filterDenied) {
                // a denial is a terminal SKIPPED outcome for this entry, not an aborting exception
                return BundleEntryResult.skipped(TransformationResult.skipped(
                        bundleEntry.bundleEntryIndex(), bundleEntry.resourceType(), patientId, filterDenied.getMessage()));
            }

            // Every entry carries the admitted facility's ID and its own name, whatever the entry's
            // own fields hold.
            // e.g. a Condition (no facility field of its own) in a bundle admitted on FID-234
            //      → facilityid "FID-234", facilityname FID-234's display
            String admittedFacilityId = admittedFacility != null ? admittedFacility.facilityId() : null;
            String admittedFacilityName = admittedFacility != null ? admittedFacility.facilityName() : null;
            SourceMetadata sourceMetadata = new SourceMetadata(
                    sourceIdentifier, admittedFacilityId, admittedFacilityName, correlationId, eventTime, sourcePath);

            CloudEventDto cloudEvent = cloudEventEnvelopeBuilder.build(
                    bundleEntry.resourceJson(), patientId, bundleEntry.resourceType(), sourceMetadata);
            return BundleEntryResult.readyToForward(bundleEntry.bundleEntryIndex(), cloudEvent);

        } catch (FhirMappingException | PatientIdNotFoundException processingFailure) {
            log.warn("Entry[{}] ({}) failed to process: {}",
                    bundleEntry.bundleEntryIndex(), bundleEntry.resourceType(), processingFailure.getMessage());
            // this entry is FAILED, but the caller's loop still attempts every remaining sibling entry
            return BundleEntryResult.failed(
                    TransformationResult.failed(
                            bundleEntry.bundleEntryIndex(), bundleEntry.resourceType(), patientId, processingFailure.getMessage()),
                    processingFailure);
        }
    }

    /**
     * The correlation id for every entry of one request: tibERbu's own {@code
     * meta.traceId}, so an event in CCE can be traced back to the tibERbu
     * submission it came from — the same role the OpenHIM transaction id plays
     * for the OpenHIM emitter. Falls back to a generated UUID when the envelope
     * has no usable {@code traceId}: absent, blank, or longer than the
     * Collector's column ({@value #COLLECTOR_CORRELATION_ID_MAX_LENGTH}
     * characters).
     *
     * <p>Re-parses {@code rawRequestBody} independently of {@link
     * #bundleEntryExtractor}, which deliberately never reads {@code meta} at
     * all — once per request, not per entry.
     */
    private String correlationIdFor(String rawRequestBody) {
        String traceId = extractTraceId(rawRequestBody);
        if (traceId == null || traceId.length() > COLLECTOR_CORRELATION_ID_MAX_LENGTH) {
            return UUID.randomUUID().toString();
        }
        return traceId;
    }

    /**
     * @return {@code meta.traceId}, or {@code null} when the body isn't valid
     *         JSON, has no {@code meta} object, or {@code traceId} is absent/blank
     */
    private String extractTraceId(String rawRequestBody) {
        if (rawRequestBody == null || rawRequestBody.isBlank()) {
            return null;
        }
        try {
            JsonNode envelopeNode = objectMapper.readTree(rawRequestBody);
            String traceId = envelopeNode.path(META_FIELD).path(TRACE_ID_FIELD).asString(null);
            return (traceId != null && !traceId.isBlank()) ? traceId : null;
        } catch (Exception malformedOrAbsent) {
            return null; // malformed JSON or a missing meta/traceId — treated the same as "absent"
        }
    }
}
