package org.openphc.tiberbu.cce.emitter.fhir;

import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.ResourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Copy of {@code org.openphc.cce.common.fhir.ClinicalEventTimeExtractor} in cce-common-util — keep the
 * two identical (only the package differs), so this adaptor orders events by the same clinical time
 * the Collector and Matcher record for them.
 *
 * <p>Extracts the <em>clinical occurrence time</em> from a FHIR resource payload — i.e. when the
 * clinical act actually happened, as opposed to the CloudEvent envelope {@code time} (which
 * carries the emitter-adaptor's transmission clock) or the moment Matcher processed the event.
 *
 * <p>Two services need the same answer from the same payload. The Collector Service stamps
 * {@code inbound_event_log.event_time} with it on the way in; the Matcher Service bases a completed
 * step's {@code completedAt} on it — and therefore the due/overdue/missed dates of dependent steps — so
 * that ingestion lag (offline sync, batch upload, retries, DLQ replay) does not shift downstream
 * schedules or deviation timing. It lives here because they held separate copies whose candidate orders
 * had drifted: for an Encounter carrying both bounds, the collector read {@code period.end} while the
 * matcher read {@code period.start}, so the audit trail and the SLA clock disagreed about when the
 * visit happened. The two tables were reconciled by hand before this class moved; one copy is what
 * keeps them reconciled.
 *
 * <p>FHIR has no single "when did this happen" field: each resource type carries its own, and most
 * are polymorphic choice types ({@code effective[x]}, {@code performed[x]}, {@code occurrence[x]}).
 * The {@link #CANDIDATES} table maps each supported resource type to an ordered list of concrete
 * JSON fields to probe — the first that resolves wins. Because FHIR JSON encodes the choice type in
 * the field name, this is a plain field-name lookup rather than type introspection.
 *
 * <p>The extractor is intentionally best-effort: an unmapped resource type, a missing field, or an
 * unparseable value returns {@code null}, and the caller falls back to the envelope time. This means
 * the change can only ever <em>improve</em> accuracy where a clinical field is present, never regress.
 */
@Component
public class ClinicalEventTimeExtractor {

    private static final Logger log = LoggerFactory.getLogger(ClinicalEventTimeExtractor.class);

    /**
     * Ordered clinical-time candidates per FHIR resource type. The first candidate that resolves to
     * a parseable value wins. A {@code Period}'s {@code end} bound reflects "when it finished"
     * semantics rather than when the clinical act actually occurred, so it is always the last-resort
     * candidate in each type's list — tried only after every other field (including that same
     * Period's {@code start} bound, where present) has failed to resolve.
     *
     * <p>A Consent's {@code dateTime} is when it was proposed. Once verified, the same Consent also
     * carries {@code verification[].verificationDate}, when the patient confirmed it, which is the time
     * of the verification. So a verified Consent resolves to its verification date, and a proposed one,
     * which has none, to its {@code dateTime}.
     *
     * <p>A Condition's {@code onset[x]} is when the illness began, which FHIR allows to be an estimate and
     * which can fall days before the visit, or even after it. {@code recordedDate} is when the diagnosis
     * was recorded, which is the time of the diagnosis itself. So a Condition resolves to its
     * {@code recordedDate}, and only one without it to its onset. An AllergyIntolerance follows the same
     * rule for the same reason.
     *
     * <p>A ServiceRequest's {@code occurrence[x]} is when the test or procedure is planned to happen, which
     * can be days after it was ordered. {@code authoredOn} is when it was ordered, which is the time of the
     * order itself. So a ServiceRequest resolves to its {@code authoredOn}, and only one without it to its
     * planned time.
     */
    private static final Map<ResourceType, List<TimeCandidate>> CANDIDATES = Map.ofEntries(
            Map.entry(ResourceType.Observation, List.of(
                    path("effectiveDateTime"), path("effectiveInstant"),
                    path("effectivePeriod.start"), path("issued"), path("effectivePeriod.end"))),
            Map.entry(ResourceType.Encounter, List.of(
                    path("period.start"), path("period.end"))),
            Map.entry(ResourceType.EpisodeOfCare, List.of(
                    path("period.start"), path("period.end"))),
            Map.entry(ResourceType.Procedure, List.of(
                    path("performedDateTime"), path("performedPeriod.start"),
                    path("performedPeriod.end"))),
            Map.entry(ResourceType.Immunization, List.of(
                    path("occurrenceDateTime"))),
            Map.entry(ResourceType.MedicationAdministration, List.of(
                    path("effectiveDateTime"), path("effectivePeriod.start"),
                    path("effectivePeriod.end"))),
            Map.entry(ResourceType.MedicationDispense, List.of(
                    path("whenHandedOver"), path("whenPrepared"))),
            Map.entry(ResourceType.MedicationRequest, List.of(
                    path("authoredOn"))),
            Map.entry(ResourceType.Condition, List.of(
                    path("recordedDate"), path("onsetDateTime"), path("onsetPeriod.start"))),
            Map.entry(ResourceType.AllergyIntolerance, List.of(
                    path("recordedDate"), path("onsetDateTime"), path("lastOccurrence"))),
            Map.entry(ResourceType.ServiceRequest, List.of(
                    path("authoredOn"), path("occurrenceDateTime"), path("occurrencePeriod.end"))),
            Map.entry(ResourceType.Consent, List.of(
                    path("verification.verificationDate"), path("dateTime"))),
            Map.entry(ResourceType.DiagnosticReport, List.of(
                    path("effectiveDateTime"), path("issued"), path("effectivePeriod.end"))),
            Map.entry(ResourceType.Composition, List.of(
                    path("date")))
    );

    private final MeterRegistry meterRegistry;

    public ClinicalEventTimeExtractor(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * Best-effort clinical occurrence time from a FHIR payload.
     *
     * @param resourceType the FHIR resource type (e.g. {@code "Observation"}); may be null
     * @param data         the FHIR resource payload; may be null
     * @return the clinical occurrence time, or {@code null} if it cannot be derived (unmapped type,
     * missing field, or unparseable value) — the caller should then fall back to the envelope time
     */
    public OffsetDateTime extract(ResourceType resourceType, JsonNode data) {
        if (resourceType == null || data == null || data.isNull()) {
            return null;
        }
        List<TimeCandidate> candidates = CANDIDATES.get(resourceType);
        if (candidates == null) {
            Counter.builder("cce.clinical_time.unmapped")
                    .description("Events whose resource type has no clinical-time mapping")
                    .tag("resourceType", resourceType.toString())
                    .register(meterRegistry).increment();
            log.debug("No clinical-time mapping for resourceType={} — falling back to envelope time", resourceType);
            return null;
        }
        for (TimeCandidate candidate : candidates) {
            OffsetDateTime resolved = candidate.resolve(data, raw -> parseFhirDate(resourceType, raw));
            if (resolved != null) {
                return resolved;
            }
        }
        log.debug("No clinical-time field present for resourceType={} — falling back to envelope time", resourceType);
        return null;
    }

    /**
     * Lenient FHIR date/dateTime/instant parsing via HAPI, which handles partial precision
     * ({@code 2026}, {@code 2026-03}, {@code 2026-03-15}) as well as full timestamps with offsets.
     * Returns {@code null} (and meters) for unparseable values rather than throwing.
     */
    private OffsetDateTime parseFhirDate(ResourceType resourceType, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Date value = new DateTimeType(raw).getValue();
            return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
        } catch (Exception e) {
            Counter.builder("cce.clinical_time.unparseable")
                    .description("Events carrying a clinical-time value that could not be parsed")
                    .tag("resourceType", resourceType.toString())
                    .register(meterRegistry).increment();
            log.warn("Unparseable clinical date '{}' on resourceType={} — falling back", raw, resourceType);
            return null;
        }
    }

    private static TimeCandidate path(String fieldPath) {
        return new TimeCandidate(fieldPath);
    }

    /**
     * A single candidate location for a clinical time: a dot-separated {@code fieldPath} from the top
     * of the resource, such as {@code effectiveDateTime}, {@code period.start} or
     * {@code verification.verificationDate}. An array met along the way is followed into each of its
     * elements, and when the path leads to several dates the latest is taken. A source sends the whole
     * resource again each time it changes, so the newest date is the act this event reports: a Consent
     * verified a second time arrives with two verification entries, and this event is the second
     * verification. Null when the path finds no date; {@code extract()} then tries the type's next
     * candidate.
     *
     * <p>The comments in {@link #resolve} follow two examples.
     * <pre>
     * Ex 1: a Consent, path "verification.verificationDate"
     *   { "verification": [
     *       { "verificationDate": "2026-11-11T15:00:00Z" },
     *       { "verificationDate": "2026-11-11T12:00:00Z" },
     *       { "verified": false } ] }
     *
     * Ex 2: an Encounter, path "period.start"
     *   { "period": { "start": "2026-11-11T10:00:00Z", "end": "2026-11-11T11:00:00Z" } }
     * </pre>
     */
    private record TimeCandidate(String fieldPath) {
        OffsetDateTime resolve(JsonNode resource, Function<String, OffsetDateTime> dateParser) {
            // Ex 1: nodesReachedSoFar = [ {the Consent} ]
            // Ex 2: nodesReachedSoFar = [ {the Encounter} ]
            List<JsonNode> nodesReachedSoFar = List.of(resource);

            // Ex 1: fieldName = "verification", then "verificationDate"
            // Ex 2: fieldName = "period", then "start"
            for (String fieldName : fieldPath.split("\\.")) {
                List<JsonNode> nodesReachedThroughField = new ArrayList<>();
                for (JsonNode reachedNode : nodesReachedSoFar) {
                    JsonNode fieldValue = reachedNode.get(fieldName);
                    if (fieldValue == null || fieldValue.isNull()) {
                        // Ex 1: "verificationDate" on the 3rd entry: not there, skip it.
                        // Ex 2: not hit. A period without "start" would be skipped here, and
                        //       extract() would then try the next candidate, "period.end".
                        continue;
                    }
                    if (fieldValue.isArray()) {
                        // Ex 1: "verification" is an array: add its 3 entries.
                        // Ex 2: not hit.
                        fieldValue.forEach(nodesReachedThroughField::add);
                    } else {
                        // Ex 1: "verificationDate" on the 1st and 2nd entries:
                        //       add "…15:00:00Z", then "…12:00:00Z".
                        // Ex 2: "period" is an object: add { "start": …, "end": … }.
                        //       "start" inside it: add "…10:00:00Z".
                        nodesReachedThroughField.add(fieldValue);
                    }
                }
                // Ex 1, after "verification":     [ {1st entry}, {2nd entry}, {3rd entry} ]
                // Ex 1, after "verificationDate": [ "…15:00:00Z", "…12:00:00Z" ]
                //
                // Ex 2, after "period":           [ { "start": "…10:00:00Z", "end": "…11:00:00Z" } ]
                // Ex 2, after "start":            [ "…10:00:00Z" ]
                nodesReachedSoFar = nodesReachedThroughField;
            }

            // Ex 1: latest of [ "…15:00:00Z", "…12:00:00Z" ]  ->  2026-11-11T15:00:00Z
            // Ex 2: latest of [ "…10:00:00Z" ]                ->  2026-11-11T10:00:00Z
            OffsetDateTime latestDate = null;
            for (JsonNode dateNode : nodesReachedSoFar) {
                OffsetDateTime parsedDate = dateNode.isString() ? dateParser.apply(dateNode.asString()) : null;
                if (parsedDate != null && (latestDate == null || parsedDate.isAfter(latestDate))) {
                    latestDate = parsedDate;
                }
            }
            return latestDate;
        }
    }
}
