package org.openphc.tiberbu.cce.emitter.fhir;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BundleFacilityResolver}: one facility per bundle — the first {@code Organization/} or
 * {@code Location/} reference to a {@code KE-SHRF-} ID anywhere in it, or, when there is none,
 * the first one to an {@code FID-} ID — named by the first display on a reference to that same
 * ID. Every other reference is ignored.
 */
class BundleFacilityResolverTest {

    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
    private static final String CAPTURE_FOLDER = "tiberbu/capture-2026-10-23/KE-SHRP-B4495158-2C21-4FD1-8531/";

    private final BundleFacilityResolver bundleFacilityResolver = new BundleFacilityResolver(OBJECT_MAPPER);

    /** A tibERbu envelope whose bundle holds the given entry resources, in order. */
    private static String envelopeWithEntryResources(String... entryResourcesJson) {
        StringBuilder bundleEntriesJson = new StringBuilder();
        for (String entryResourceJson : entryResourcesJson) {
            if (!bundleEntriesJson.isEmpty()) {
                bundleEntriesJson.append(',');
            }
            bundleEntriesJson.append("{\"resource\": ").append(entryResourceJson).append('}');
        }
        return """
                {"meta": {"traceId": "b3e9406a69"},
                 "resource": {"resourceType": "Bundle", "type": "transaction", "entry": [%s]}}"""
                .formatted(bundleEntriesJson);
    }

    @Nested
    @DisplayName("which reference becomes the bundle's facility")
    class FacilityIdSelection {

        @Test
        @DisplayName("a single Organization reference gives the facility ID and its display as the name")
        void singleOrganizationReference() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Consent", "id": "VCR-20261217-011DD38A",
                     "organization": [{"reference": "Organization/KE-SHRF-C6C3CFB5-7DFE-4A7F-90BE", "display": "QASIMS HOSPITAL LIMITED"}]}""");

            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(requestBody);

            assertThat(bundleFacility).isEqualTo(
                    new FacilityDetails("KE-SHRF-C6C3CFB5-7DFE-4A7F-90BE", "QASIMS HOSPITAL LIMITED"));
        }

        @Test
        @DisplayName("the facility can come from a non-clinical entry (Location.managingOrganization)")
        void facilityFromLocationEntry() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-6717C9EB-E3B5-413C-8E81-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-6717C9EB-E3B5-413C-8E81", "display": "SANGAILO HEALTH CENTRE"}}""",
                    """
                    {"resourceType": "Condition", "id": "cond-1", "subject": {"reference": "Patient/KE-SHRP-TEST-0001"}}""");

            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(requestBody);

            assertThat(bundleFacility.facilityId()).isEqualTo("KE-SHRF-6717C9EB-E3B5-413C-8E81");
        }

        @Test
        @DisplayName("with two different KE-SHRF IDs, the first one in bundle order wins")
        void firstKenyaShrFacilityReferenceWins() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-85959216-F689-4BE5-9F92-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"}}""");

            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(requestBody);

            assertThat(bundleFacility.facilityId()).isEqualTo("KE-SHRF-85959216-F689-4BE5-9F92");
        }

        @Test
        @DisplayName("KE-SHRF wins over an FID, even when the FID comes first")
        void kenyaShrFacilityWinsOverEarlierFid() {
            // FID first in bundle order, KE-SHRF later: the KE-SHRF reference is still the facility,
            // and the FID's display names a different ID, so the name is null
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Organization/0030", "Organization/SHRF-85959216", "Organization/XKE-SHRF-1",
                "Organization/XFID-07-1", "Location/0030", "Location/XKE-SHRF-1"})
        @DisplayName("a bundle whose only reference is neither KE-SHRF (Organization) nor FID resolves to null")
        void onlyUnrecognisedFacilityIdResolvesToNull(String organizationReference) {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "%s", "display": "KAMUTHE HEALTH CENTRE"}}""".formatted(organizationReference));

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody)).isNull();
        }

        @Test
        @DisplayName("the KE-SHRF prefix is matched case-insensitively, the ID kept as sent")
        void kenyaShrFacilityPrefixIgnoresCase() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/ke-shrf-c6c3cfb5-7dfe-4a7f-90be"}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody).facilityId())
                    .isEqualTo("ke-shrf-c6c3cfb5-7dfe-4a7f-90be");
        }

        @Test
        @DisplayName("no KE-SHRF reference → an Organization FID is the facility, named by its display")
        void organizationFidUsedWhenNoKenyaShrFacility() {
            // the real Kamuthe Composition sample
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "Organization/FID-07-114932-2", "display": "KAMUTHE HEALTH CENTRE"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-114932-2", "KAMUTHE HEALTH CENTRE"));
        }

        @Test
        @DisplayName("no KE-SHRF reference → a Location FID is the facility, named by its display")
        void locationFidUsedWhenNoKenyaShrFacility() {
            // the real Eshikhuyu Procedure sample
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Procedure", "id": "proc-1", "status": "completed",
                     "location": {"reference": "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("FID-37-119138-5", "ESHIKHUYU DISPENSARY"));
        }

        @Test
        @DisplayName("with several FIDs and no KE-SHRF, the first FID in bundle order wins, Location or Organization")
        void firstFidWinsWhenNoKenyaShrFacility() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-23-118271-1", "display": "LOMIL DISPENSARY"}}""",
                    """
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "Organization/FID-07-114932-2", "display": "KAMUTHE HEALTH CENTRE"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("FID-23-118271-1", "LOMIL DISPENSARY"));
        }

        @Test
        @DisplayName("a Location KE-SHRF reference is a KE-SHRF facility, its ID kept as sent, and wins over an FID")
        void locationKenyaShrFacilityCountsAndKeepsItsId() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Encounter", "id": "enc-1",
                     "location": [{"location": {"reference": "Location/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}},
                                  {"location": {"reference": "Location/KE-SHRF-85959216-F689-4BE5-9F92-location",
                                                "display": "SANKURI HEALTH CENTRE LOCATION"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody)).isEqualTo(new FacilityDetails(
                    "KE-SHRF-85959216-F689-4BE5-9F92-location", "SANKURI HEALTH CENTRE LOCATION"));
        }

        @Test
        @DisplayName("the first KE-SHRF reference wins whether it is a Location or an Organization")
        void firstKenyaShrFacilityWinsAcrossLocationAndOrganization() {
            // the Location's "-location" ID differs from its Organization's, so the Organization's
            // display does not name it
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "location": [{"location": {"reference": "Location/KE-SHRF-85959216-F689-4BE5-9F92-location"}}]}""",
                    """
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92", "display": "SANKURI HEALTH CENTRE"}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92-location", null));
        }

        @Test
        @DisplayName("the FID prefix is matched case-insensitively, the ID kept as sent")
        void fidPrefixIgnoresCase() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/fid-37-119138-5"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody).facilityId())
                    .isEqualTo("fid-37-119138-5");
        }

        @Test
        @DisplayName("every entry counts, including Patient, and references inside extensions")
        void patientAndExtensionReferencesCount() {
            String patientFirst = envelopeWithEntryResources("""
                    {"resourceType": "Patient", "id": "KE-SHRP-TEST-0001",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-86B91A03-8D14-4E72-AFC2"}}""");
            String extensionOnly = envelopeWithEntryResources("""
                    {"resourceType": "ServiceRequest", "id": "sr-1",
                     "extension": [{"url": "https://example.org/em-evacuation-destination",
                                    "valueReference": {"reference": "Organization/KE-SHRF-B333FEBC-94EA-40DF-A89A"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(patientFirst).facilityId()).isEqualTo("KE-SHRF-86B91A03-8D14-4E72-AFC2");
            assertThat(bundleFacilityResolver.resolveFromRequestBody(extensionOnly).facilityId()).isEqualTo("KE-SHRF-B333FEBC-94EA-40DF-A89A");
        }

        @Test
        @DisplayName("Practitioner, contained and absolute references are not facility references")
        void nonFacilityReferencesAreSkipped() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "#contained-location"},
                     "performer": [{"actor": {"reference": "Practitioner/KE-SHRPR-E569D57C-24E1-4D5C-89F6"}},
                                   {"actor": {"reference": "#contained-org"}},
                                   {"actor": {"reference": "https://example.org/fhir/Organization/KE-SHRF-00000000-0000-0000-0000"}},
                                   {"actor": {"reference": "https://example.org/fhir/Location/FID-00-000000-0"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody)).isNull();
        }

        @Test
        @DisplayName("the ID stops at the next '/', and an empty 'Organization/' is skipped for the next reference")
        void idIsTrimmedAndEmptyReferenceSkipped() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/"},
                     "participant": [{"individual": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92/_history/2"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody).facilityId()).isEqualTo("KE-SHRF-85959216-F689-4BE5-9F92");
        }
    }

    @Nested
    @DisplayName("where the facility name comes from")
    class FacilityNameSelection {

        @Test
        @DisplayName("no display on the first reference → the next reference to the SAME facility that has one")
        void nameFromLaterReferenceToSameFacility() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "loc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-F75DBB8A-E36C-44DE-95F4"}}""",
                    """
                    {"resourceType": "ServiceRequest", "id": "sr-1",
                     "requester": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"},
                     "performer": [{"reference": "Organization/KE-SHRF-F75DBB8A-E36C-44DE-95F4", "display": "MBAGATHI COUNTY REFERRAL HOSPITAL"}]}""");

            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(requestBody);

            assertThat(bundleFacility).isEqualTo(
                    new FacilityDetails("KE-SHRF-F75DBB8A-E36C-44DE-95F4", "MBAGATHI COUNTY REFERRAL HOSPITAL"));
        }

        @Test
        @DisplayName("a display on a reference to a different KE-SHRF ID is never used as the name")
        void nameNeverFromDifferentKenyaShrFacilityId() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-85959216-F689-4BE5-9F92-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"}}""");

            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(requestBody);

            // only KE-SHRF-6A419059-… (FURQAN DISPENSARY) has a display, and it is a different ID → null name
            assertThat(bundleFacility).isEqualTo(
                    new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null));
        }

        @Test
        @DisplayName("a display on an FID reference is never the name of a KE-SHRF facility")
        void nameNeverFromFidWhenFacilityIsKenyaShr() {
            // the real Sankuri MedicationDispense sample: KE-SHRF is the facility, but only the FID
            // reference carries a display
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-85959216-F689-4BE5-9F92-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}],
                     "location": {"reference": "Location/FID-07-115028-8"}}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null));
        }

        @Test
        @DisplayName("an FID facility takes its name from a Location or an Organization reference to the same ID")
        void fidNameFromLocationOrOrganizationWithSameId() {
            // the Location reference comes first but has no display; the Organization one names it
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "location": {"reference": "Location/FID-07-115028-8"},
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE"));
        }

        @Test
        @DisplayName("no display anywhere → the facility ID with a null name")
        void noDisplayAnywhere() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "EpisodeOfCare", "id": "eoc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-E8C6AF09-AC4A-4BDE-A436", "display": "  "}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-E8C6AF09-AC4A-4BDE-A436", null));
        }
    }

    @Nested
    @DisplayName("every facility in the bundle, for the filter")
    class AllFacilityCandidates {

        @Test
        @DisplayName("every distinct facility with its own name: KE-SHRF IDs in bundle order, then FID IDs in bundle order")
        void kenyaShrIdsFirstThenFidIdsEachWithItsOwnName() {
            // FID-234 comes first in the bundle, but KE-SHRF IDs lead the candidates
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-234", "display": "FACILITY 234"}}""",
                    """
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/KE-SHRF-0001", "display": "FACILITY 0001"}]}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/KE-SHRF-0001"}},
                               {"onBehalfOf": {"reference": "Organization/FID-567"}}]}""");

            ResolvedBundleFacility resolvedBundleFacility = bundleFacilityResolver.resolveAllFromRequestBody(requestBody);

            assertThat(resolvedBundleFacility.facilityCandidatesInPriorityOrder()).containsExactly(
                    new FacilityDetails("KE-SHRF-0001", "FACILITY 0001"),
                    new FacilityDetails("FID-234", "FACILITY 234"),
                    new FacilityDetails("FID-567", null));
            // with no allowlist, the first candidate is the bundle's facility
            assertThat(resolvedBundleFacility.defaultFacility()).isEqualTo(new FacilityDetails("KE-SHRF-0001", "FACILITY 0001"));
        }

        @Test
        @DisplayName("a bundle naming no facility resolves to NONE: no facility and no IDs")
        void noFacilityResolvesToNone() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Condition", "id": "cond-1", "subject": {"reference": "Patient/KE-SHRP-TEST-0001"}}""");

            assertThat(bundleFacilityResolver.resolveAllFromRequestBody(requestBody)).isEqualTo(ResolvedBundleFacility.NONE);
            assertThat(bundleFacilityResolver.resolveAllFromRequestBody("not json")).isEqualTo(ResolvedBundleFacility.NONE);
        }
    }

    @Nested
    @DisplayName("bodies that name no facility")
    class NoFacility {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "not json", "[1, 2]", "{\"meta\": {}}", "{\"resource\": \"Bundle\"}"})
        @DisplayName("a blank, non-JSON or resource-less body resolves to null")
        void unusableBodyResolvesToNull(String requestBody) {
            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody)).isNull();
        }

        @Test
        @DisplayName("an Organization reference under meta is ignored: only the bundle is scanned")
        void metaIsNotScanned() {
            String requestBody = """
                    {"meta": {"source": {"reference": "Organization/KE-SHRF-00000000-0000-0000-0000"}},
                     "resource": {"resourceType": "Bundle", "entry": []}}""";

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody)).isNull();
        }
    }

    @Nested
    @DisplayName("captured tibERbu bundles (capture-2026-10-23)")
    class CapturedBundles {

        @Test
        @DisplayName("an Encounter bundle resolves to Mbagathi's KE-SHRF ID and name")
        void capturedEncounterBundle() throws IOException {
            FacilityDetails bundleFacility = bundleFacilityResolver.resolveFromRequestBody(
                    capturedRequestBody("05-103826-Encounter-finished-58df1ce9e0.1-tiberbu-request.json"));

            assertThat(bundleFacility).isEqualTo(
                    new FacilityDetails("KE-SHRF-F75DBB8A-E36C-44DE-95F4", "MBAGATHI COUNTY REFERRAL HOSPITAL"));
        }

        @Test
        @DisplayName("a Procedure bundle naming only Location/FID-47-114751-8 resolves to that FID and its display")
        void capturedProcedureBundleResolvesToLocationFid() throws IOException {
            assertThat(bundleFacilityResolver.resolveFromRequestBody(
                    capturedRequestBody("11-105036-Procedure-completed-b87317ce02.1-tiberbu-request.json")))
                    .isEqualTo(new FacilityDetails("FID-47-114751-8", "MBAGATHI COUNTY REFERRAL HOSPITAL"));
        }

        @Test
        @DisplayName("resolveFromNode reads a single resource as well as a bundle")
        void resolveFromSingleResourceNode() throws IOException {
            JsonNode capturedBundle = OBJECT_MAPPER.readTree(
                    capturedRequestBody("01-103341-Consent-proposed-db8546541d.1-tiberbu-request.json")).path("resource");
            JsonNode consentResource = capturedBundle.path("entry").get(capturedBundle.path("entry").size() - 1).path("resource");

            assertThat(consentResource.path("resourceType").asString()).isEqualTo("Consent");
            assertThat(bundleFacilityResolver.resolveFromNode(consentResource).facilityId())
                    .isEqualTo("KE-SHRF-F75DBB8A-E36C-44DE-95F4");
        }

        /** The raw POST /inbound body recorded in one capture file. */
        private String capturedRequestBody(String captureFileName) throws IOException {
            try (InputStream captureStream = getClass().getClassLoader().getResourceAsStream(CAPTURE_FOLDER + captureFileName)) {
                assertThat(captureStream).as(captureFileName).isNotNull();
                JsonNode captureFile = OBJECT_MAPPER.readTree(captureStream);
                return OBJECT_MAPPER.writeValueAsString(captureFile.path("tiberbuRequest").path("body"));
            }
        }
    }
}
