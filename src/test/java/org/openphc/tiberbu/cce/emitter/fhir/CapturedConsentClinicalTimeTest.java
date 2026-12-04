package org.openphc.tiberbu.cce.emitter.fhir;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hl7.fhir.r4.model.ResourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Consent rule run on Consents tibERbu really sent, not hand-written ones. The 2026-10-23 capture
 * holds one consent twice: first proposed, then active once the patient verified it by OTP six seconds
 * later. Both carry the same {@code dateTime}, the proposal time, so only the verification date tells
 * the two events apart.
 */
class CapturedConsentClinicalTimeTest {

    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
    private static final String CAPTURE_FOLDER = "tiberbu/capture-2026-10-23/KE-SHRP-B4495158-2C21-4FD1-8531/";

    private final ClinicalEventTimeExtractor clinicalEventTimeExtractor =
            new ClinicalEventTimeExtractor(new SimpleMeterRegistry());

    @Test
    @DisplayName("captured proposed Consent resolves to its dateTime, the proposal time")
    void capturedProposedConsentResolvesToDateTime() throws IOException {
        JsonNode proposedConsent = consentFromCapture("01-103341-Consent-proposed-db8546541d.1-tiberbu-request.json");

        assertThat(proposedConsent.path("status").asString()).isEqualTo("proposed");
        assertThat(clinicalEventTimeExtractor.extract(ResourceType.Consent, proposedConsent))
                .isEqualTo(OffsetDateTime.parse("2026-10-23T13:33:37.010Z"));
    }

    @Test
    @DisplayName("captured verified Consent resolves to its verificationDate, not the proposal dateTime it still carries")
    void capturedVerifiedConsentResolvesToVerificationDate() throws IOException {
        JsonNode verifiedConsent = consentFromCapture("02-103346-Consent-active-0993b20b17.1-tiberbu-request.json");

        assertThat(verifiedConsent.path("status").asString()).isEqualTo("active");
        assertThat(verifiedConsent.path("dateTime").asString()).startsWith("2026-10-23T13:33:37");
        assertThat(clinicalEventTimeExtractor.extract(ResourceType.Consent, verifiedConsent))
                .isEqualTo(OffsetDateTime.parse("2026-10-23T13:33:43.131Z"));
    }

    @Test
    @DisplayName("the fhir/consent.json fixture resolves to its verificationDate")
    void consentFixtureResolvesToVerificationDate() throws IOException {
        JsonNode consentFixture = readClasspathJson("fhir/consent.json");

        assertThat(clinicalEventTimeExtractor.extract(ResourceType.Consent, consentFixture))
                .isEqualTo(OffsetDateTime.parse("2026-09-01T12:21:18.706Z"));
    }

    /** The Consent entry of the tibERbu bundle recorded in a capture file. */
    private static JsonNode consentFromCapture(String captureFileName) throws IOException {
        JsonNode bundleEntries = readClasspathJson(CAPTURE_FOLDER + captureFileName)
                .path("tiberbuRequest").path("body").path("resource").path("entry");
        for (JsonNode bundleEntry : bundleEntries) {
            if ("Consent".equals(bundleEntry.path("resource").path("resourceType").asString())) {
                return bundleEntry.path("resource");
            }
        }
        throw new IllegalStateException("No Consent entry in " + captureFileName);
    }

    private static JsonNode readClasspathJson(String classpathLocation) throws IOException {
        try (InputStream jsonStream = CapturedConsentClinicalTimeTest.class.getClassLoader()
                .getResourceAsStream(classpathLocation)) {
            if (jsonStream == null) {
                throw new IllegalStateException("Missing test resource " + classpathLocation);
            }
            return OBJECT_MAPPER.readTree(jsonStream);
        }
    }
}
