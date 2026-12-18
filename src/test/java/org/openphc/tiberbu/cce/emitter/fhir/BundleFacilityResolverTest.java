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
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BundleFacilityResolver}: pass 1 scans the {@code Organization/<id>} references and stops
 * at the first ID the allowlist allows; only if none is allowed, pass 2 scans the {@code
 * Location/<id>} references the same way. Any ID pattern counts, kept as sent; the name is the
 * display on the reference the ID was found on, as is. With no allowlist the first Organization ID wins,
 * else the first Location ID.
 */
class BundleFacilityResolverTest {

    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
    private static final String CAPTURE_FOLDER = "tiberbu/capture-2026-10-23/KE-SHRP-B4495158-2C21-4FD1-8531/";

    private final BundleFacilityResolver bundleFacilityResolver = new BundleFacilityResolver(OBJECT_MAPPER);

    /** No allowlist: every ID is allowed, so the first Organization ID wins, else the first Location ID. */
    private static final Predicate<String> NO_ALLOWLIST = facilityId -> true;

    /** The facility a raw request body resolves to with no allowlist; {@code null} when it names none. */
    private FacilityDetails firstFacilityWithoutAllowlist(String requestBody) {
        return bundleFacilityResolver.resolveFromRequestBody(requestBody, NO_ALLOWLIST).admittedFacility();
    }

    /** The facility a JSON node (a bundle or one resource) resolves to with no allowlist. */
    private FacilityDetails firstFacilityInNodeWithoutAllowlist(JsonNode nodeToScan) {
        return bundleFacilityResolver.resolveFromNode(nodeToScan, NO_ALLOWLIST).admittedFacility();
    }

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

            FacilityDetails bundleFacility = firstFacilityWithoutAllowlist(requestBody);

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

            FacilityDetails bundleFacility = firstFacilityWithoutAllowlist(requestBody);

            assertThat(bundleFacility.facilityId()).isEqualTo("KE-SHRF-6717C9EB-E3B5-413C-8E81");
        }

        @Test
        @DisplayName("with two Organization IDs, the first one in bundle order wins")
        void firstOrganizationReferenceWins() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-85959216-F689-4BE5-9F92-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"}}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody).facilityId())
                    .isEqualTo("KE-SHRF-85959216-F689-4BE5-9F92");
        }

        @Test
        @DisplayName("the first Organization wins whatever its ID pattern — an FID before a KE-SHRF ID wins")
        void firstOrganizationWinsWhateverItsPattern() {
            // the real Sankuri performer comes before the Provenance KE-SHRF reference here
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}]}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"Organization/30500", "Organization/0030", "Organization/SHRF-85959216",
                "Location/30500", "Location/KE-SHRF-85959216-F689-4BE5-9F92-location", "Location/any-id"})
        @DisplayName("any ID pattern is a facility, kept exactly as sent (e.g. the numeric 30500)")
        void anyIdPatternIsKeptAsSent(String facilityReference) {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "%s", "display": "GARASWEYNO DISPENSARY"}}""".formatted(facilityReference));

            String expectedFacilityId = facilityReference.substring(facilityReference.indexOf('/') + 1);
            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails(expectedFacilityId, "GARASWEYNO DISPENSARY"));
        }

        @Test
        @DisplayName("an Organization FID is a facility, named by its display")
        void organizationFidIsAFacility() {
            // the real Kamuthe Composition sample
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "Organization/FID-07-114932-2", "display": "KAMUTHE HEALTH CENTRE"}}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-114932-2", "KAMUTHE HEALTH CENTRE"));
        }

        @Test
        @DisplayName("no Organization reference → the Location is the facility, named by its display")
        void locationUsedWhenNoOrganization() {
            // the real Eshikhuyu Procedure sample
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Procedure", "id": "proc-1", "status": "completed",
                     "location": {"reference": "Location/FID-37-119138-5", "display": "ESHIKHUYU DISPENSARY"}}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("FID-37-119138-5", "ESHIKHUYU DISPENSARY"));
        }

        @Test
        @DisplayName("an Organization beats a Location that comes earlier in the bundle")
        void organizationBeatsEarlierLocation() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-23-118271-1", "display": "LOMIL DISPENSARY"}}""",
                    """
                    {"resourceType": "Composition", "id": "comp-1",
                     "custodian": {"reference": "Organization/FID-07-114932-2", "display": "KAMUTHE HEALTH CENTRE"}}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-114932-2", "KAMUTHE HEALTH CENTRE"));
        }

        @Test
        @DisplayName("with only Locations, the first one in bundle order wins, its ID kept as sent")
        void firstLocationWinsWhenNoOrganization() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Encounter", "id": "enc-1",
                     "location": [{"location": {"reference": "Location/KE-SHRF-85959216-F689-4BE5-9F92-location",
                                                "display": "SANKURI HEALTH CENTRE LOCATION"}},
                                  {"location": {"reference": "Location/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody)).isEqualTo(new FacilityDetails(
                    "KE-SHRF-85959216-F689-4BE5-9F92-location", "SANKURI HEALTH CENTRE LOCATION"));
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

            assertThat(firstFacilityWithoutAllowlist(patientFirst).facilityId()).isEqualTo("KE-SHRF-86B91A03-8D14-4E72-AFC2");
            assertThat(firstFacilityWithoutAllowlist(extensionOnly).facilityId()).isEqualTo("KE-SHRF-B333FEBC-94EA-40DF-A89A");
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

            assertThat(firstFacilityWithoutAllowlist(requestBody)).isNull();
        }

        @Test
        @DisplayName("the ID stops at the next '/', and an empty 'Organization/' is skipped for the next reference")
        void idIsTrimmedAndEmptyReferenceSkipped() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/"},
                     "participant": [{"individual": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92/_history/2"}}]}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody).facilityId()).isEqualTo("KE-SHRF-85959216-F689-4BE5-9F92");
        }
    }

    @Nested
    @DisplayName("where the facility name comes from")
    class FacilityNameSelection {

        @Test
        @DisplayName("no display on the first reference → null name; a later reference to the same ID is not read")
        void noDisplayOnFirstReferenceGivesNullName() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "loc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-F75DBB8A-E36C-44DE-95F4"}}""",
                    """
                    {"resourceType": "ServiceRequest", "id": "sr-1",
                     "requester": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"},
                     "performer": [{"reference": "Organization/KE-SHRF-F75DBB8A-E36C-44DE-95F4", "display": "MBAGATHI COUNTY REFERRAL HOSPITAL"}]}""");

            FacilityDetails bundleFacility = firstFacilityWithoutAllowlist(requestBody);

            // the ServiceRequest's display on the same ID is never read
            assertThat(bundleFacility).isEqualTo(new FacilityDetails("KE-SHRF-F75DBB8A-E36C-44DE-95F4", null));
        }

        @Test
        @DisplayName("a display on a reference to a different Organization ID is never used as the name")
        void nameNeverFromDifferentOrganizationId() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "KE-SHRF-85959216-F689-4BE5-9F92-location",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/KE-SHRF-6A419059-6F26-4A06-B4C7", "display": "FURQAN DISPENSARY"}}""");

            FacilityDetails bundleFacility = firstFacilityWithoutAllowlist(requestBody);

            // only KE-SHRF-6A419059-… (FURQAN DISPENSARY) has a display, and it is a different ID → null name
            assertThat(bundleFacility).isEqualTo(
                    new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null));
        }

        @Test
        @DisplayName("the default facility's name never comes from another ID's display (the real Sankuri bundle)")
        void defaultFacilityNameNeverFromAnotherId() {
            // the real Sankuri MedicationDispense sample: the first Organization is KE-SHRF, but only
            // the FID reference carries a display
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

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-85959216-F689-4BE5-9F92", null));
        }

        @Test
        @DisplayName("the Organization found in pass 1 is named by its own display, not the earlier Location reference")
        void organizationNamedByItsOwnDisplay() {
            // the Location reference to the same ID comes first, without a display, but pass 1 finds the Organization
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "location": {"reference": "Location/FID-07-115028-8"},
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE"));
        }

        @Test
        @DisplayName("no display anywhere → the facility ID with a null name")
        void noDisplayAnywhere() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "EpisodeOfCare", "id": "eoc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-E8C6AF09-AC4A-4BDE-A436", "display": "  "}}""");

            assertThat(firstFacilityWithoutAllowlist(requestBody))
                    .isEqualTo(new FacilityDetails("KE-SHRF-E8C6AF09-AC4A-4BDE-A436", null));
        }
    }

    @Nested
    @DisplayName("two passes against the allowlist: Organizations, then Locations, stopping at the first allowed ID")
    class TwoPassScanAgainstAllowlist {

        /** An allowlist check holding exactly these IDs. */
        private static Predicate<String> allowlistOf(String... allowedFacilityIds) {
            return Set.of(allowedFacilityIds)::contains;
        }

        @Test
        @DisplayName("pass 1 stops at the first allowed Organization: later Organizations are never checked")
        void organizationPassStopsAtFirstAllowedId() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "loc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-85959216-F689-4BE5-9F92"}}""",
                    """
                    {"resourceType": "MedicationDispense", "id": "38a6360daea10628",
                     "performer": [{"actor": {"reference": "Organization/FID-07-115028-8", "display": "SANKURI HEALTH CENTRE"}}]}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/FID-99-999999-9"}}]}""");

            ResolvedBundleFacility resolvedBundleFacility =
                    bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("FID-07-115028-8", "FID-99-999999-9"));

            assertThat(resolvedBundleFacility.admittedFacility())
                    .isEqualTo(new FacilityDetails("FID-07-115028-8", "SANKURI HEALTH CENTRE"));
            // FID-99-999999-9 is listed too, but the scan stopped before reaching it
            assertThat(resolvedBundleFacility.checkedFacilityIds())
                    .containsExactly("KE-SHRF-85959216-F689-4BE5-9F92", "FID-07-115028-8");
        }

        @Test
        @DisplayName("no Organization allowed → pass 2 finds the allowed Location, even one earlier in the bundle")
        void locationPassRunsWhenNoOrganizationAllowed() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-234", "display": "FACILITY 234"}}""",
                    """
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/KE-SHRF-0001", "display": "FACILITY 0001"}]}""");

            ResolvedBundleFacility resolvedBundleFacility =
                    bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("KE-SHRF-123", "FID-234"));

            assertThat(resolvedBundleFacility.admittedFacility()).isEqualTo(new FacilityDetails("FID-234", "FACILITY 234"));
            assertThat(resolvedBundleFacility.checkedFacilityIds()).containsExactly("KE-SHRF-0001", "FID-234");
        }

        @Test
        @DisplayName("an allowed Organization wins, and pass 2 never runs, even when an allowed Location comes first")
        void allowedOrganizationBeatsEarlierAllowedLocation() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-234", "display": "FACILITY 234"}}""",
                    """
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/KE-SHRF-123", "display": "FACILITY 123"}]}""");

            ResolvedBundleFacility resolvedBundleFacility =
                    bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("KE-SHRF-123", "FID-234"));

            assertThat(resolvedBundleFacility.admittedFacility()).isEqualTo(new FacilityDetails("KE-SHRF-123", "FACILITY 123"));
            assertThat(resolvedBundleFacility.checkedFacilityIds()).containsExactly("KE-SHRF-123");
        }

        @Test
        @DisplayName("any ID pattern can be allowed: Organization/30500 matches an allowlisted 30500")
        void numericIdIsAllowed() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/30500", "display": "Garasweyno Dispensary"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("30500")).admittedFacility())
                    .isEqualTo(new FacilityDetails("30500", "Garasweyno Dispensary"));
        }

        @Test
        @DisplayName("nothing allowed → no facility, and every distinct ID checked: Organizations, then Locations")
        void nothingAllowedListsEveryCheckedId() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Procedure", "id": "proc-1",
                     "location": {"reference": "Location/FID-999", "display": "FACILITY 999"}}""",
                    """
                    {"resourceType": "Consent", "id": "consent-1",
                     "organization": [{"reference": "Organization/KE-SHRF-0001"}]}""",
                    """
                    {"resourceType": "Provenance", "id": "prov-1",
                     "agent": [{"onBehalfOf": {"reference": "Organization/KE-SHRF-0001"}},
                               {"onBehalfOf": {"reference": "Organization/FID-999"}}]}""");

            ResolvedBundleFacility resolvedBundleFacility =
                    bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("KE-SHRF-123", "FID-234"));

            assertThat(resolvedBundleFacility.admittedFacility()).isNull();
            // KE-SHRF-0001 is checked once; Location/FID-999 was already checked as an Organization
            assertThat(resolvedBundleFacility.checkedFacilityIds()).containsExactly("KE-SHRF-0001", "FID-999");
        }

        @Test
        @DisplayName("the allowed ID's reference has no display → null name, even when a later reference to it has one")
        void allowedIdWithoutDisplayHasNullName() {
            String requestBody = envelopeWithEntryResources(
                    """
                    {"resourceType": "Location", "id": "loc-1",
                     "managingOrganization": {"reference": "Organization/KE-SHRF-0001"}}""",
                    """
                    {"resourceType": "Encounter", "id": "enc-1",
                     "serviceProvider": {"reference": "Organization/FID-555", "display": "OTHER FACILITY"},
                     "location": [{"location": {"reference": "Location/KE-SHRF-0001", "display": "FACILITY 0001"}}]}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("KE-SHRF-0001")).admittedFacility())
                    .isEqualTo(new FacilityDetails("KE-SHRF-0001", null));
        }

        @Test
        @DisplayName("a bundle naming no facility, or a body that is not JSON, resolves to NONE: no facility, no IDs checked")
        void noFacilityResolvesToNone() {
            String requestBody = envelopeWithEntryResources("""
                    {"resourceType": "Condition", "id": "cond-1", "subject": {"reference": "Patient/KE-SHRP-TEST-0001"}}""");

            assertThat(bundleFacilityResolver.resolveFromRequestBody(requestBody, allowlistOf("FID-234")))
                    .isEqualTo(ResolvedBundleFacility.NONE);
            assertThat(bundleFacilityResolver.resolveFromRequestBody("not json", allowlistOf("FID-234")))
                    .isEqualTo(new ResolvedBundleFacility(null, List.of()));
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
            assertThat(firstFacilityWithoutAllowlist(requestBody)).isNull();
        }

        @Test
        @DisplayName("an Organization reference under meta is ignored: only the bundle is scanned")
        void metaIsNotScanned() {
            String requestBody = """
                    {"meta": {"source": {"reference": "Organization/KE-SHRF-00000000-0000-0000-0000"}},
                     "resource": {"resourceType": "Bundle", "entry": []}}""";

            assertThat(firstFacilityWithoutAllowlist(requestBody)).isNull();
        }
    }

    @Nested
    @DisplayName("captured tibERbu bundles (capture-2026-10-23)")
    class CapturedBundles {

        @Test
        @DisplayName("an Encounter bundle resolves to Mbagathi's Organization ID; its first reference has no display")
        void capturedEncounterBundle() throws IOException {
            FacilityDetails bundleFacility = firstFacilityWithoutAllowlist(
                    capturedRequestBody("05-103826-Encounter-finished-58df1ce9e0.1-tiberbu-request.json"));

            assertThat(bundleFacility).isEqualTo(new FacilityDetails("KE-SHRF-F75DBB8A-E36C-44DE-95F4", null));
        }

        @Test
        @DisplayName("a Procedure bundle naming only Location/FID-47-114751-8 resolves to that FID and its display")
        void capturedProcedureBundleResolvesToLocationFid() throws IOException {
            assertThat(firstFacilityWithoutAllowlist(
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
            assertThat(firstFacilityInNodeWithoutAllowlist(consentResource).facilityId())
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
