package org.openphc.tiberbu.cce.emitter.fhir;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.hl7.fhir.r4.model.ResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ClinicalEventTimeExtractorTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private SimpleMeterRegistry meterRegistry;
    private ClinicalEventTimeExtractor extractor;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        extractor = new ClinicalEventTimeExtractor(meterRegistry);
    }

    private JsonNode json(String s) {
        try {
            return mapper.readTree(s);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Nested
    class ChoiceTypeResolution {

        @Test
        void observation_effectiveDateTime_isUsed() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": "2026-03-15T09:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 9, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void observation_effectivePeriod_prefersStart() {
            JsonNode data = json("""
                    { "resourceType": "Observation",
                      "effectivePeriod": { "start": "2026-03-15T08:00:00Z", "end": "2026-03-15T10:00:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 8, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void observation_dateTimePreferredOverIssued() {
            JsonNode data = json("""
                    { "resourceType": "Observation",
                      "effectiveDateTime": "2026-03-15T09:00:00Z",
                      "issued": "2026-03-20T00:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 9, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void observation_fallsBackToIssuedWhenNoEffective() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "issued": "2026-03-20T12:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 20, 12, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void observation_issuedPreferredOverEffectivePeriodEnd() {
            // effectivePeriod.end is the last-resort candidate — issued must win over it.
            JsonNode data = json("""
                    { "resourceType": "Observation",
                      "effectivePeriod": { "end": "2026-03-15T10:00:00Z" },
                      "issued": "2026-03-20T00:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 20, 0, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void observation_fallsBackToEffectivePeriodEndAsLastResort() {
            JsonNode data = json("""
                    { "resourceType": "Observation",
                      "effectivePeriod": { "end": "2026-03-15T10:00:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 10, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void encounter_usesPeriodStart() {
            JsonNode data = json("""
                    { "resourceType": "Encounter",
                      "period": { "start": "2026-03-15T08:00:00Z", "end": "2026-03-15T09:30:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 8, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Encounter, data));
        }

        @Test
        void encounter_fallsBackToPeriodEndWhenNoStart() {
            JsonNode data = json("""
                    { "resourceType": "Encounter", "period": { "end": "2026-03-15T09:30:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 9, 30, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Encounter, data));
        }

        @Test
        void immunization_occurrenceDateTime() {
            JsonNode data = json("""
                    { "resourceType": "Immunization", "occurrenceDateTime": "2026-01-02T00:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 1, 2, 0, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Immunization, data));
        }

        @Test
        void medicationRequest_authoredOn() {
            JsonNode data = json("""
                    { "resourceType": "MedicationRequest", "authoredOn": "2026-03-15T09:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 9, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.MedicationRequest, data));
        }

        @Test
        void medicationDispense_prefersWhenHandedOver() {
            JsonNode data = json("""
                    { "resourceType": "MedicationDispense",
                      "whenPrepared": "2026-03-15T08:00:00Z", "whenHandedOver": "2026-03-15T11:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 11, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.MedicationDispense, data));
        }

        @Test
        void medicationDispense_fallsBackToWhenPrepared() {
            JsonNode data = json("""
                    { "resourceType": "MedicationDispense", "whenPrepared": "2026-03-15T08:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 8, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.MedicationDispense, data));
        }

        @Test
        void consent_dateTime() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "dateTime": "2026-03-15T09:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 9, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void consent_verified_usesVerificationDate_notWhenItWasProposed() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "status": "active",
                      "dateTime": "2026-11-11T10:33:08+03:00",
                      "verification": [ { "verified": true, "verificationDate": "2026-11-11T15:32:21+03:00" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 12, 32, 21, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void consent_proposed_usesDateTime() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "status": "proposed",
                      "dateTime": "2026-11-11T10:33:08+03:00",
                      "verification": [ { "verified": false } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 7, 33, 8, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void consent_aVerificationDate_isUsedWhateverTheVerifiedFlagSays() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "status": "active",
                      "dateTime": "2026-11-11T10:33:08+03:00",
                      "verification": [ { "verified": false, "verificationDate": "2026-11-11T15:32:21+03:00" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 12, 32, 21, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void consent_verifiedMoreThanOnce_usesTheLatestVerificationDate() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "status": "active",
                      "dateTime": "2026-11-11T10:33:08+03:00",
                      "verification": [
                        { "verified": true, "verificationDate": "2026-11-12T09:00:00+03:00" },
                        { "verified": true, "verificationDate": "2026-11-11T15:32:21+03:00" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 12, 6, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void consent_verifiedWithoutAVerificationDate_fallsBackToDateTime() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "status": "active",
                      "dateTime": "2026-11-11T10:33:08+03:00",
                      "verification": [ { "verified": true } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 7, 33, 8, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void episodeOfCare_usesPeriodStart() {
            JsonNode data = json("""
                    { "resourceType": "EpisodeOfCare",
                      "period": { "start": "2026-10-08T07:51:30Z", "end": "2026-10-12T07:40:29Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 10, 8, 7, 51, 30, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.EpisodeOfCare, data));
        }

        @Test
        void composition_date() {
            JsonNode data = json("""
                    { "resourceType": "Composition", "date": "2026-10-08T14:10:50+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 10, 8, 11, 10, 50, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Composition, data));
        }

        @Test
        void condition_usesRecordedDate_notWhenTheIllnessBegan() {
            JsonNode data = json("""
                    { "resourceType": "Condition",
                      "onsetDateTime": "2026-12-10T08:00:00+03:00", "recordedDate": "2026-12-18T14:49:14+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 12, 18, 11, 49, 14, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Condition, data));
        }

        @Test
        void condition_anOnsetLaterThanTheRecording_isNotUsed() {
            JsonNode data = json("""
                    { "resourceType": "Condition",
                      "onsetDateTime": "2026-12-18T23:06:28+03:00", "recordedDate": "2026-12-18T14:49:14+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 12, 18, 11, 49, 14, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Condition, data));
        }

        @Test
        void condition_withoutRecordedDate_usesOnset() {
            JsonNode data = json("""
                    { "resourceType": "Condition", "onsetDateTime": "2026-12-10T08:00:00+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 12, 10, 5, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Condition, data));
        }

        @Test
        void allergyIntolerance_usesRecordedDate_notWhenTheReactionBegan() {
            JsonNode data = json("""
                    { "resourceType": "AllergyIntolerance",
                      "onsetDateTime": "2026-03-10T00:00:00Z", "recordedDate": "2026-03-15T00:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 15, 0, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.AllergyIntolerance, data));
        }

        @Test
        void allergyIntolerance_withoutRecordedDate_usesOnset() {
            JsonNode data = json("""
                    { "resourceType": "AllergyIntolerance", "onsetDateTime": "2026-03-10T00:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 3, 10, 0, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.AllergyIntolerance, data));
        }

        @Test
        void serviceRequest_usesWhenItWasOrdered_notWhenItIsPlanned() {
            JsonNode data = json("""
                    { "resourceType": "ServiceRequest",
                      "authoredOn": "2026-12-18T13:39:05+03:00", "occurrenceDateTime": "2026-12-25T09:00:00+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 12, 18, 10, 39, 5, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.ServiceRequest, data));
        }

        @Test
        void serviceRequest_withoutAuthoredOn_usesThePlannedTime() {
            JsonNode data = json("""
                    { "resourceType": "ServiceRequest", "occurrenceDateTime": "2026-12-25T09:00:00+03:00" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 12, 25, 6, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.ServiceRequest, data));
        }
    }

    @Nested
    class PartialPrecision {

        @Test
        void yearMonthPrecision_parsesToNonNull() {
            // HAPI resolves partial-precision dates to the start of the precision; we only assert
            // it is derivable (exact instant depends on the JVM default zone for date-only values).
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": "2026-03" }
                    """);
            assertNotNull(extractor.extract(ResourceType.Observation, data));
        }
    }

    @Nested
    class SafeFallback {

        @Test
        void unmappedResourceType_returnsNull_andMeters() {
            JsonNode data = json("""
                    { "resourceType": "CarePlan", "created": "2026-03-15T09:00:00Z" }
                    """);
            assertNull(extractor.extract(ResourceType.CarePlan, data));
            assertEquals(1.0, meterRegistry.counter("cce.clinical_time.unmapped",
                    "resourceType", "CarePlan").count());
        }

        @Test
        void mappedTypeButNoClinicalField_returnsNull() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "status": "final" }
                    """);
            assertNull(extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void unparseableValue_returnsNull_andMeters() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": "not-a-date" }
                    """);
            assertNull(extractor.extract(ResourceType.Observation, data));
            assertEquals(1.0, meterRegistry.counter("cce.clinical_time.unparseable",
                    "resourceType", "Observation").count());
        }

        @Test
        void nullResourceType_returnsNull() {
            assertNull(extractor.extract(null, json("{}")));
        }

        @Test
        void nullData_returnsNull() {
            assertNull(extractor.extract(ResourceType.Observation, null));
        }
    }

    /**
     * Walking a path: what each step does with what it finds. The candidate tables use only a few of
     * these shapes today, but the walk has to behave for any payload a source sends.
     */
    @Nested
    class PathResolution {

        @Test
        void aValueThatIsNotText_isSkipped_andTheNextCandidateIsTried() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": 20261111,
                      "issued": "2026-11-11T10:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 10, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void aJsonNull_isTreatedAsMissing() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": null,
                      "issued": "2026-11-11T10:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 10, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
        }

        @Test
        void anUnparseableValue_fallsThroughToTheNextCandidate() {
            JsonNode data = json("""
                    { "resourceType": "Observation", "effectiveDateTime": "not-a-date",
                      "issued": "2026-11-11T10:00:00Z" }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 10, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Observation, data));
            assertEquals(1.0, meterRegistry.counter("cce.clinical_time.unparseable",
                    "resourceType", "Observation").count());
        }

        @Test
        void aPeriodWithAnUnparseableStart_fallsBackToItsEnd() {
            JsonNode data = json("""
                    { "resourceType": "Encounter",
                      "period": { "start": "not-a-date", "end": "2026-11-11T11:00:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 11, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Encounter, data));
        }

        @Test
        void aPathThroughAValueThatIsNotAnObject_findsNothing() {
            JsonNode data = json("""
                    { "resourceType": "Encounter", "period": "2026-11-11T10:00:00Z" }
                    """);
            assertNull(extractor.extract(ResourceType.Encounter, data));
        }

        @Test
        void anEmptyArray_findsNothing() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "dateTime": "2026-11-11T07:00:00Z",
                      "verification": [] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 7, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void anUnparseableDateInAnArray_isSkipped_andTheOthersStillCount() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "dateTime": "2026-11-11T07:00:00Z",
                      "verification": [
                        { "verified": true, "verificationDate": "not-a-date" },
                        { "verified": true, "verificationDate": "2026-11-11T12:00:00Z" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 12, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
            assertEquals(1.0, meterRegistry.counter("cce.clinical_time.unparseable",
                    "resourceType", "Consent").count());
        }

        @Test
        void anArrayWithNoParseableDate_fallsThroughToTheNextCandidate() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "dateTime": "2026-11-11T07:00:00Z",
                      "verification": [ { "verified": true, "verificationDate": "not-a-date" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 7, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void theLatestIsChosenByInstant_notByTheTextOrItsOffset() {
            // 15:00 at +03:00 is 12:00 UTC, earlier than 13:00 UTC, though its text sorts later.
            JsonNode data = json("""
                    { "resourceType": "Consent",
                      "verification": [
                        { "verified": true, "verificationDate": "2026-11-11T15:00:00+03:00" },
                        { "verified": true, "verificationDate": "2026-11-11T13:00:00Z" } ] }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 13, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }

        @Test
        void theLatestDoesNotDependOnTheOrderOfTheEntries() {
            JsonNode lateFirst = json("""
                    { "resourceType": "Consent", "verification": [
                        { "verified": true, "verificationDate": "2026-11-12T09:00:00Z" },
                        { "verified": true, "verificationDate": "2026-11-11T09:00:00Z" } ] }
                    """);
            JsonNode lateLast = json("""
                    { "resourceType": "Consent", "verification": [
                        { "verified": true, "verificationDate": "2026-11-11T09:00:00Z" },
                        { "verified": true, "verificationDate": "2026-11-12T09:00:00Z" } ] }
                    """);
            OffsetDateTime latest = OffsetDateTime.of(2026, 11, 12, 9, 0, 0, 0, ZoneOffset.UTC);
            assertEquals(latest, extractor.extract(ResourceType.Consent, lateFirst));
            assertEquals(latest, extractor.extract(ResourceType.Consent, lateLast));
        }

        @Test
        void anObjectWhereAnArrayIsExpected_isFollowedAsASingleEntry() {
            JsonNode data = json("""
                    { "resourceType": "Consent", "dateTime": "2026-11-11T07:00:00Z",
                      "verification": { "verified": true, "verificationDate": "2026-11-11T12:00:00Z" } }
                    """);
            assertEquals(OffsetDateTime.of(2026, 11, 11, 12, 0, 0, 0, ZoneOffset.UTC),
                    extractor.extract(ResourceType.Consent, data));
        }
    }

    /**
     * Every candidate of every resource type, in order. For each type and each of its candidates, the
     * payload holds that candidate and every later one, each with its own hour, so the candidate under
     * test must win over all that follow it. A path written wrongly, or two candidates swapped, fails
     * here.
     */
    @Nested
    class EveryCandidateInOrder {

        private static final Map<ResourceType, List<String>> CANDIDATE_PATHS_IN_ORDER = new LinkedHashMap<>();

        static {
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Observation, List.of("effectiveDateTime",
                    "effectiveInstant", "effectivePeriod.start", "issued", "effectivePeriod.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Encounter, List.of("period.start", "period.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.EpisodeOfCare, List.of("period.start", "period.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Procedure, List.of("performedDateTime",
                    "performedPeriod.start", "performedPeriod.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Immunization, List.of("occurrenceDateTime"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.MedicationAdministration, List.of("effectiveDateTime",
                    "effectivePeriod.start", "effectivePeriod.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.MedicationDispense, List.of("whenHandedOver",
                    "whenPrepared"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.MedicationRequest, List.of("authoredOn"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Condition, List.of("recordedDate",
                    "onsetDateTime", "onsetPeriod.start"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.AllergyIntolerance, List.of("recordedDate",
                    "onsetDateTime", "lastOccurrence"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.ServiceRequest, List.of("authoredOn",
                    "occurrenceDateTime", "occurrencePeriod.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Consent, List.of("verification.verificationDate",
                    "dateTime"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.DiagnosticReport, List.of("effectiveDateTime",
                    "issued", "effectivePeriod.end"));
            CANDIDATE_PATHS_IN_ORDER.put(ResourceType.Composition, List.of("date"));
        }

        /** One case per candidate: (resource type, the candidate's path, the payload, its expected time). */
        static Stream<Arguments> candidates() {
            ObjectMapper payloadMapper = JsonMapper.builder().build();
            List<Arguments> cases = new ArrayList<>();
            CANDIDATE_PATHS_IN_ORDER.forEach((resourceType, candidatePaths) -> {
                for (int candidateIndex = 0; candidateIndex < candidatePaths.size(); candidateIndex++) {
                    ObjectNode payload = payloadMapper.createObjectNode();
                    payload.put("resourceType", resourceType.name());
                    for (int laterIndex = candidateIndex; laterIndex < candidatePaths.size(); laterIndex++) {
                        putAtPath(payload, candidatePaths.get(laterIndex), fhirDateTimeOf(laterIndex));
                    }
                    cases.add(Arguments.of(resourceType, candidatePaths.get(candidateIndex), payload,
                            hourOf(candidateIndex)));
                }
            });
            return cases.stream();
        }

        @ParameterizedTest(name = "{0}: {1}")
        @MethodSource("candidates")
        void theCandidateWins_overEveryLaterOne(ResourceType resourceType, String candidatePath,
                                                JsonNode payload, OffsetDateTime expectedTime) {
            assertEquals(expectedTime, extractor.extract(resourceType, payload),
                    resourceType + " should resolve to " + candidatePath + " in " + payload);
        }

        /** Candidate i as FHIR writes it, seconds included: "2026-11-11T0(i + 1):00:00Z". */
        private static String fhirDateTimeOf(int candidateIndex) {
            return "2026-11-11T%02d:00:00Z".formatted(candidateIndex + 1);
        }

        /** Candidate i is dated (i + 1):00 UTC, so the time found says which candidate won. */
        private static OffsetDateTime hourOf(int candidateIndex) {
            return OffsetDateTime.of(2026, 11, 11, candidateIndex + 1, 0, 0, 0, ZoneOffset.UTC);
        }

        /**
         * Sets {@code value} at a dotted path, creating the objects on the way. "verification" is an
         * array in FHIR, so it is created as one with a single entry.
         */
        private static void putAtPath(ObjectNode payload, String dottedPath, String value) {
            String[] fieldNames = dottedPath.split("\\.");
            ObjectNode parent = payload;
            for (int fieldIndex = 0; fieldIndex < fieldNames.length - 1; fieldIndex++) {
                String fieldName = fieldNames[fieldIndex];
                if ("verification".equals(fieldName)) {
                    parent = parent.putArray(fieldName).addObject().put("verified", true);
                } else {
                    parent = parent.has(fieldName) ? (ObjectNode) parent.get(fieldName) : parent.putObject(fieldName);
                }
            }
            parent.put(fieldNames[fieldNames.length - 1], value);
        }
    }
}
