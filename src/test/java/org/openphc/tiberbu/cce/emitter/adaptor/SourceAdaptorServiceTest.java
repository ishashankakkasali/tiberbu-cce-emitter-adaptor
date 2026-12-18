package org.openphc.tiberbu.cce.emitter.adaptor;

import tools.jackson.databind.json.JsonMapper;
import ca.uhn.fhir.context.FhirContext;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.tiberbu.cce.emitter.cloudevents.CloudEventEnvelopeBuilder;
import org.openphc.tiberbu.cce.emitter.cloudevents.EventIdGenerator;
import org.openphc.tiberbu.cce.emitter.config.EmitterProperties;
import org.openphc.tiberbu.cce.emitter.fhir.BundleEntryExtractor;
import org.openphc.tiberbu.cce.emitter.fhir.BundleFacilityExtractor;
import org.openphc.tiberbu.cce.emitter.fhir.FhirResourceParser;
import org.openphc.tiberbu.cce.emitter.fhir.PatientIdExtractor;
import org.openphc.tiberbu.cce.emitter.filter.FacilityFilter;
import org.openphc.tiberbu.cce.emitter.filter.FacilityFilterProperties;
import org.openphc.tiberbu.cce.emitter.model.BundleEntryResult;
import org.openphc.tiberbu.cce.emitter.model.InboundRequest;
import org.openphc.tiberbu.cce.emitter.model.TransformationResult;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers {@link SourceAdaptorService}'s per-entry orchestration: parsing,
 * patient/facility extraction, the facility filter, and CloudEvent building —
 * using real collaborators throughout (all cheap, already unit-tested
 * individually), so this genuinely exercises the wiring between them, not
 * just SourceAdaptorService's own logic in isolation.
 *
 * <p>The central theme: entries are independent. A facility-filtered or
 * failed entry never prevents a sibling entry in the same bundle from being
 * adapted normally.
 */
class SourceAdaptorServiceTest {

    /**
     * The redactor as production runs it (enabled, default rules): envelope building and adaptor
     * routing must behave the same with redaction on.
     */
    private static org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactor productionRedactor() {
        return new org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactor(
                new org.openphc.tiberbu.cce.emitter.redaction.ClinicalDataRedactionProperties(true, null),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private static final String PATIENT_ID = "KE-SHRP-170CDF0A-1363-4972-B36A";
    private static final String ALLOWED_ORGANIZATION_ID = "KE-SHRF-86B91A03-8D14-4E72-AFC2";
    private static final String DENIED_ORGANIZATION_ID = "KE-SHRF-99999999-0000-0000-0000";

    private SourceAdaptorService sourceAdaptorServiceWithAllowlist(String... allowedFacilityIds) {
        return new SourceAdaptorService(
                new BundleEntryExtractor(JsonMapper.builder().build()),
                new FhirResourceParser(FhirContext.forR4()),
                new PatientIdExtractor(),
                new BundleFacilityExtractor(JsonMapper.builder().build()),
                new FacilityFilter(FacilityFilterProperties.of(List.of(allowedFacilityIds)), new SimpleMeterRegistry()),
                new CloudEventEnvelopeBuilder(new EventIdGenerator(), JsonMapper.builder().build(), productionRedactor()),
                JsonMapper.builder().build(),
                new EmitterProperties("tiberbu"));
    }

    private InboundRequest inboundRequestWithBody(String rawBody) {
        return InboundRequest.from(rawBody, null, "/inbound");
    }

    private static String envelope(String traceId, String... bundleEntriesJson) {
        return """
                {"meta":{"bundleId":"sample-evt-001","traceId":%s},
                 "resource":{"resourceType":"Bundle","type":"transaction","entry":[%s]}}"""
                .formatted(traceId == null ? "null" : "\"" + traceId + "\"", String.join(",", bundleEntriesJson));
    }

    private static final String PATIENT_ENTRY = """
            {"resource": {"resourceType": "Patient", "id": "%s", "gender": "male"}}""".formatted(PATIENT_ID);

    private static String consentEntry(String organizationId) {
        return """
                {"resource": {
                  "resourceType": "Consent", "id": "VCR-20260901-57098420", "status": "active",
                  "patient": {"reference": "Patient/%s"},
                  "organization": [{"reference": "Organization/%s"}]
                }}""".formatted(PATIENT_ID, organizationId);
    }

    private static String consentEntryWithFacilityDisplay(String organizationId, String facilityDisplayName) {
        return """
                {"resource": {
                  "resourceType": "Consent", "id": "VCR-20260901-57098420", "status": "active",
                  "patient": {"reference": "Patient/%s"},
                  "organization": [{"reference": "Organization/%s", "display": "%s"}]
                }}""".formatted(PATIENT_ID, organizationId, facilityDisplayName);
    }

    private static final String OBSERVATION_ENTRY = """
            {"resource": {"resourceType": "Observation", "id": "obs-001", "status": "final",
              "subject": {"reference": "Patient/%s"}}}""".formatted(PATIENT_ID);

    @Nested
    @DisplayName("no candidate entries")
    class NoCandidateEntries {

        @Test
        @DisplayName("a Patient-only bundle adapts to an empty list")
        void patientOnlyBundleAdaptsToEmptyList() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY)));

            assertThat(bundleEntryResults).isEmpty();
        }

        @Test
        @DisplayName("a non-JSON body adapts to an empty list")
        void nonJsonBodyAdaptsToEmptyList() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody("not json at all"));

            assertThat(bundleEntryResults).isEmpty();
        }
    }

    @Nested
    @DisplayName("successful adaptation")
    class SuccessfulAdaptation {

        @Test
        @DisplayName("a single candidate entry is ready to forward, with a correctly built CloudEvent")
        void singleCandidateEntryIsReadyToForward() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isTrue();
            assertThat(bundleEntryResult.bundleEntryIndex()).isEqualTo(1);
            assertThat(bundleEntryResult.cloudEventToForward().type()).isEqualTo("Consent");
            assertThat(bundleEntryResult.cloudEventToForward().subject()).isEqualTo(PATIENT_ID);
            assertThat(bundleEntryResult.cloudEventToForward().facilityid()).isEqualTo(ALLOWED_ORGANIZATION_ID);
            assertThat(bundleEntryResult.cloudEventToForward().source()).isEqualTo("tiberbu");
        }

        @Test
        @DisplayName("the organization reference's display field threads through to the CloudEvent's facilityname")
        void facilityDisplayNameThreadsThroughToTheCloudEvent() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY,
                            consentEntryWithFacilityDisplay(ALLOWED_ORGANIZATION_ID, "Kamiriithu Health Centre"))));

            assertThat(bundleEntryResults).hasSize(1);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isEqualTo(ALLOWED_ORGANIZATION_ID);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityname()).isEqualTo("Kamiriithu Health Centre");
        }

        @Test
        @DisplayName("correlationid is the envelope's meta.traceId")
        void correlationIdIsTheEnvelopeTraceId() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).extracting(result -> result.cloudEventToForward().correlationid())
                    .containsOnly("trace-001");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "   "})
        @DisplayName("an absent or blank meta.traceId falls back to a generated UUID, shared by every entry")
        void missingTraceIdFallsBackToAGeneratedUuid(String unusableTraceId) {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope(unusableTraceId, PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            String firstCorrelationId = bundleEntryResults.get(0).cloudEventToForward().correlationid();
            assertThat(UUID.fromString(firstCorrelationId)).isNotNull();
            assertThat(bundleEntryResults.get(1).cloudEventToForward().correlationid()).isEqualTo(firstCorrelationId);
        }

        @Test
        @DisplayName("a meta.traceId longer than the Collector's 100-character column falls back to a generated UUID")
        void overlongTraceIdFallsBackToAGeneratedUuid() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            String correlationId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("t".repeat(101), PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().correlationid();

            assertThat(UUID.fromString(correlationId)).isNotNull();
        }

        @Test
        @DisplayName("the same entry re-sent in a new bundle (new meta.traceId) gets the same event id")
        void resentEntryUnderANewTraceIdGetsTheSameEventId() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            String firstId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().id();
            String resentId = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                            envelope("trace-002", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID))))
                    .get(0).cloudEventToForward().id();

            assertThat(resentId).isEqualTo(firstId);
        }

        @Test
        @DisplayName("multiple candidate entries all process independently, in bundle order")
        void multipleCandidateEntriesAdaptInBundleOrder() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().type()).isEqualTo("Consent");
            assertThat(bundleEntryResults.get(0).bundleEntryIndex()).isEqualTo(1);
            assertThat(bundleEntryResults.get(1).cloudEventToForward().type()).isEqualTo("Observation");
            assertThat(bundleEntryResults.get(1).bundleEntryIndex()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("bundle-wide facility — one facility, from any entry, on every event")
    class BundleWideFacility {

        private static final String LOCATION_ENTRY_NAMING_ORGANIZATION = """
                {"resource": {"resourceType": "Location", "id": "KE-SHRF-6717C9EB-E3B5-413C-8E81-location",
                  "managingOrganization": {"reference": "Organization/KE-SHRF-6717C9EB-E3B5-413C-8E81"}}}""";

        /** Names the allowed KE-SHRF facility WITH a display, after an FID Organization whose display must be ignored. */
        private static final String MEDICATION_DISPENSE_ENTRY_NAMING_FID_THEN_FACILITY = """
                {"resource": {"resourceType": "MedicationDispense", "id": "38a6360daea10628", "status": "completed",
                  "subject": {"reference": "Patient/%s"},
                  "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}},
                                {"actor": {"reference": "Organization/%s", "display": "KIBWEZI SUB COUNTY HOSPITAL"}}]}}"""
                .formatted(PATIENT_ID, ALLOWED_ORGANIZATION_ID);

        @Test
        @DisplayName("an Observation with no facility of its own carries the facility its bundle names elsewhere")
        void observationCarriesFacilityFromSiblingEntry() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, LOCATION_ENTRY_NAMING_ORGANIZATION, OBSERVATION_ENTRY)));

            // the Location entry itself has no patient, so it FAILs; the Observation forwards with the facility
            BundleEntryResult observationResult = bundleEntryResults.get(1);
            assertThat(observationResult.cloudEventToForward().type()).isEqualTo("Observation");
            assertThat(observationResult.cloudEventToForward().facilityid()).isEqualTo("KE-SHRF-6717C9EB-E3B5-413C-8E81");
        }

        @Test
        @DisplayName("every event of a bundle gets the first Organization's ID, named only by that reference's own display")
        void everyEventGetsTheFirstOrganizationReference() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(ALLOWED_ORGANIZATION_ID),
                            MEDICATION_DISPENSE_ENTRY_NAMING_FID_THEN_FACILITY, OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(3);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.cloudEventToForward().facilityid()).isEqualTo(ALLOWED_ORGANIZATION_ID);
                // the first reference to it (Consent) has no display; later displays are not read
                assertThat(bundleEntryResult.cloudEventToForward().facilityname()).isNull();
            }
        }

        @Test
        @DisplayName("a bundle naming no facility reference forwards its events with no facility, even under an active filter")
        void bundleWithoutFacilityReferencePassesActiveFilter() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(ALLOWED_ORGANIZATION_ID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, OBSERVATION_ENTRY)));

            // no Organization or Location reference anywhere → no facility
            assertThat(bundleEntryResults).allMatch(BundleEntryResult::isReadyToForward);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isNull();
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityname()).isNull();
        }

        @Test
        @DisplayName("a bundle naming only a Location carries that Location's ID, and an allowlist holding it admits it")
        void locationOnlyBundleCarriesLocationIdAndPassesAllowlist() {
            String allowedFid = "FID-37-119138-5";
            String procedureEntryNamingLocationFid = """
                    {"resource": {"resourceType": "Procedure", "id": "proc-1", "status": "completed",
                      "subject": {"reference": "Patient/%s"},
                      "location": {"reference": "Location/%s", "display": "ESHIKHUYU DISPENSARY"}}}"""
                    .formatted(PATIENT_ID, allowedFid);
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(allowedFid);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, procedureEntryNamingLocationFid, OBSERVATION_ENTRY)));

            // no Organization reference → the Location FID is the bundle's facility, for both events
            assertThat(bundleEntryResults).hasSize(2).allMatch(BundleEntryResult::isReadyToForward);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.cloudEventToForward().facilityid()).isEqualTo(allowedFid);
                assertThat(bundleEntryResult.cloudEventToForward().facilityname()).isEqualTo("ESHIKHUYU DISPENSARY");
            }
        }
    }

    @Nested
    @DisplayName("facility filter — only the bundle's facility (first Organization, else first Location) is checked")
    class FacilityFilterOnEveryFacility {

        /**
         * A bundle naming the facility twice: Organization/{kenyaShrId} "FACILITY {kenyaShrId}" (Consent,
         * checked first) and Location/{fid} "FACILITY {fid}" (Procedure, checked after).
         */
        private String bundleNamingKenyaShrAndFid(String kenyaShrId, String locationFid) {
            String procedureEntryNamingLocationFid = """
                    {"resource": {"resourceType": "Procedure", "id": "proc-1", "status": "completed",
                      "subject": {"reference": "Patient/%s"},
                      "location": {"reference": "Location/%s", "display": "FACILITY %s"}}}"""
                    .formatted(PATIENT_ID, locationFid, locationFid);
            return envelope("trace-001", PATIENT_ENTRY,
                    consentEntryWithFacilityDisplay(kenyaShrId, "FACILITY " + kenyaShrId), procedureEntryNamingLocationFid);
        }

        @Test
        @DisplayName("allowlist [KE-SHRF-123, FID-234], Organization KE-SHRF-0001 + Location FID-234 → SKIPPED: only the Organization is checked")
        void unlistedOrganizationSkipsEvenWhenLocationIsListed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("KE-SHRF-123", "FID-234");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(bundleNamingKenyaShrAndFid("KE-SHRF-0001", "FID-234")));

            // the bundle's facility is the Organization KE-SHRF-0001; the listed Location FID-234 is never checked
            assertThat(bundleEntryResults).hasSize(2).noneMatch(BundleEntryResult::isReadyToForward);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
                assertThat(bundleEntryResult.terminalResult().reason()).contains("KE-SHRF-0001");
            }
        }

        @Test
        @DisplayName("allowlist [KE-SHRF-123, FID-234], Organization KE-SHRF-123 + Location FID-234 → forwarded with KE-SHRF-123 (the Organization)")
        void listedOrganizationIsStamped() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("KE-SHRF-123", "FID-234");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(bundleNamingKenyaShrAndFid("KE-SHRF-123", "FID-234")));

            assertThat(bundleEntryResults).hasSize(2).allMatch(BundleEntryResult::isReadyToForward);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.cloudEventToForward().facilityid()).isEqualTo("KE-SHRF-123");
                assertThat(bundleEntryResult.cloudEventToForward().facilityname()).isEqualTo("FACILITY KE-SHRF-123");
            }
        }

        @Test
        @DisplayName("empty allowlist, Organization KE-SHRF-0001 + Location FID-999 → forwarded with KE-SHRF-0001 (first Organization)")
        void inactiveFilterStampsTheFirstOrganization() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(bundleNamingKenyaShrAndFid("KE-SHRF-0001", "FID-999")));

            assertThat(bundleEntryResults).hasSize(2).allMatch(BundleEntryResult::isReadyToForward);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isEqualTo("KE-SHRF-0001");
        }

        @Test
        @DisplayName("allowlist [30500], Organization 30500 (a numeric ID, no KE-SHRF/FID pattern) → forwarded with 30500")
        void numericOrganizationIdPassesWhenListed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("30500");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntryWithFacilityDisplay("30500", "Garasweyno Dispensary"))));

            assertThat(bundleEntryResults).hasSize(1).allMatch(BundleEntryResult::isReadyToForward);
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityid()).isEqualTo("30500");
            assertThat(bundleEntryResults.get(0).cloudEventToForward().facilityname()).isEqualTo("Garasweyno Dispensary");
        }

        @Test
        @DisplayName("allowlist [KE-SHRF-123, FID-234], Organization KE-SHRF-0001 + Location FID-999 → every entry SKIPPED, naming the Organization")
        void skippedWhenOrganizationIsNotListed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("KE-SHRF-123", "FID-234");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(bundleNamingKenyaShrAndFid("KE-SHRF-0001", "FID-999")));

            assertThat(bundleEntryResults).hasSize(2);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.isReadyToForward()).isFalse();
                assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
                assertThat(bundleEntryResult.terminalResult().reason()).contains("facilityId='KE-SHRF-0001'");
            }
        }

        @Test
        @DisplayName("allowlist [KE-SHRF-123, FID-234], only Organization KE-SHRF-0001 → every entry SKIPPED")
        void skippedWhenOnlyOrganizationIsNotListed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("KE-SHRF-123", "FID-234");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry("KE-SHRF-0001"), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2).noneMatch(BundleEntryResult::isReadyToForward);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
                assertThat(bundleEntryResult.terminalResult().reason()).contains("KE-SHRF-0001");
            }
        }

        @Test
        @DisplayName("allowlist [KE-SHRF-123, FID-234], only Location FID-999 → every entry SKIPPED (the Location is the facility)")
        void skippedWhenOnlyLocationIsNotListed() {
            String procedureEntryNamingLocation = """
                    {"resource": {"resourceType": "Procedure", "id": "proc-1", "status": "completed",
                      "subject": {"reference": "Patient/%s"},
                      "location": {"reference": "Location/FID-999", "display": "FACILITY 999"}}}"""
                    .formatted(PATIENT_ID);
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist("KE-SHRF-123", "FID-234");

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, procedureEntryNamingLocation, OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2).noneMatch(BundleEntryResult::isReadyToForward);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
                assertThat(bundleEntryResult.terminalResult().reason()).contains("FID-999");
            }
        }
    }

    @Nested
    @DisplayName("facility filter denial — a normal, terminal SKIPPED outcome")
    class FacilityFilterDenial {

        @Test
        @DisplayName("a denied entry is terminal and SKIPPED, not ready to forward")
        void deniedEntryIsTerminalAndSkipped() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(ALLOWED_ORGANIZATION_ID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, consentEntry(DENIED_ORGANIZATION_ID))));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isFalse();
            assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
            assertThat(bundleEntryResult.terminalResult().patientSubject()).isEqualTo(PATIENT_ID);
            assertThat(bundleEntryResult.terminalResult().reason()).contains(DENIED_ORGANIZATION_ID);
            assertThat(bundleEntryResult.failureCause()).isNull();
        }

        @Test
        @DisplayName("a denied bundle facility skips every entry of the bundle, the facility-less Observation included")
        void deniedBundleFacilitySkipsEveryEntry() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist(ALLOWED_ORGANIZATION_ID);

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, consentEntry(DENIED_ORGANIZATION_ID), OBSERVATION_ENTRY)));

            assertThat(bundleEntryResults).hasSize(2);
            for (BundleEntryResult bundleEntryResult : bundleEntryResults) {
                assertThat(bundleEntryResult.isReadyToForward()).isFalse();
                assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_SKIPPED);
                assertThat(bundleEntryResult.terminalResult().reason()).contains(DENIED_ORGANIZATION_ID);
            }
            assertThat(bundleEntryResults.get(1).terminalResult().resourceType()).isEqualTo("Observation");
        }
    }

    @Nested
    @DisplayName("adaptation failure — a terminal FAILED outcome")
    class AdaptationFailure {

        @Test
        @DisplayName("a resource with no usable patient reference is terminal and FAILED, with patientSubject unresolved")
        void missingPatientReferenceIsTerminalAndFailed() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();
            String observationWithNoSubject = """
                    {"resource": {"resourceType": "Observation", "id": "obs-002", "status": "final"}}""";

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(
                    inboundRequestWithBody(envelope("trace-001", PATIENT_ENTRY, observationWithNoSubject)));

            assertThat(bundleEntryResults).hasSize(1);
            BundleEntryResult bundleEntryResult = bundleEntryResults.get(0);
            assertThat(bundleEntryResult.isReadyToForward()).isFalse();
            assertThat(bundleEntryResult.terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_FAILED);
            assertThat(bundleEntryResult.terminalResult().patientSubject()).isNull();
            assertThat(bundleEntryResult.terminalResult().resourceType()).isEqualTo("Observation");
            assertThat(bundleEntryResult.failureCause()).isNotNull();
        }

        @Test
        @DisplayName("a failed entry never prevents a sibling entry in the same bundle from adapting normally")
        void failedEntryDoesNotAffectSiblingEntries() {
            SourceAdaptorService sourceAdaptorService = sourceAdaptorServiceWithAllowlist();
            String observationWithNoSubject = """
                    {"resource": {"resourceType": "Observation", "id": "obs-002", "status": "final"}}""";

            List<BundleEntryResult> bundleEntryResults = sourceAdaptorService.processBundleEntries(inboundRequestWithBody(
                    envelope("trace-001", PATIENT_ENTRY, observationWithNoSubject, consentEntry(ALLOWED_ORGANIZATION_ID))));

            assertThat(bundleEntryResults).hasSize(2);
            assertThat(bundleEntryResults.get(0).terminalResult().outcome()).isEqualTo(TransformationResult.OUTCOME_FAILED);
            assertThat(bundleEntryResults.get(1).isReadyToForward()).isTrue();
            assertThat(bundleEntryResults.get(1).cloudEventToForward().type()).isEqualTo("Consent");
        }
    }
}
