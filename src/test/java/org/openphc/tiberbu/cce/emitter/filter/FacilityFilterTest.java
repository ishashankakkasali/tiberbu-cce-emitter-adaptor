package org.openphc.tiberbu.cce.emitter.filter;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openphc.tiberbu.cce.emitter.exception.FacilityFilterRejectedException;
import org.openphc.tiberbu.cce.emitter.fhir.FacilityDetails;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class FacilityFilterTest {

    private static final String SOURCE = "tiberbu";

    private FacilityFilter facilityFilter(String... allowedIds) {
        return new FacilityFilter(FacilityFilterProperties.of(List.of(allowedIds)), new SimpleMeterRegistry());
    }

    @Nested
    @DisplayName("empty allowlist — filter inactive")
    class InactiveFilter {

        @Test
        @DisplayName("any facility ID passes")
        void anyFacilityIdPasses() {
            assertThatCode(() -> facilityFilter().enforceFilter("9999", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a null facility ID passes")
        void nullFacilityIdPasses() {
            assertThatCode(() -> facilityFilter().enforceFilter(null, SOURCE))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("non-empty allowlist — filter active")
    class ActiveFilter {

        @Test
        @DisplayName("an allowed facility ID passes")
        void allowedFacilityIdPasses() {
            assertThatCode(() -> facilityFilter("0030").enforceFilter("0030", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a facility ID outside the allowlist is rejected")
        void deniedFacilityIdIsRejected() {
            assertThatExceptionOfType(FacilityFilterRejectedException.class)
                    .isThrownBy(() -> facilityFilter("0030").enforceFilter("9999", SOURCE))
                    .withMessage("Event skipped by facility filter: facilityId='9999' source='tiberbu'");
        }

        @Test
        @DisplayName("a null facility ID (no facility context on the resource) passes")
        void nullFacilityIdStillPasses() {
            assertThatCode(() -> facilityFilter("0030").enforceFilter(null, SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a blank facility ID passes, same as null")
        void blankFacilityIdStillPasses() {
            assertThatCode(() -> facilityFilter("0030").enforceFilter("   ", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("matching is case-insensitive: uppercase config, lowercase inbound ID")
        void matchingIsCaseInsensitiveUpperConfigLowerInbound() {
            assertThatCode(() -> facilityFilter("ABC-123").enforceFilter("abc-123", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("matching is case-insensitive: lowercase config, uppercase inbound ID")
        void matchingIsCaseInsensitiveLowerConfigUpperInbound() {
            assertThatCode(() -> facilityFilter("abc-123").enforceFilter("ABC-123", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a configured ID with surrounding whitespace is trimmed before matching")
        void configuredIdWithWhitespaceIsTrimmedBeforeMatch() {
            assertThatCode(() -> facilityFilter("  0030  ").enforceFilter("0030", SOURCE))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("leading-zero IDs compare as strings, not numbers — '0030' and '30' are different facilities")
        void leadingZeroIdsCompareAsStrings() {
            FacilityFilter facilityFilter = facilityFilter("0030");

            assertThatCode(() -> facilityFilter.enforceFilter("0030", SOURCE)).doesNotThrowAnyException();
            assertThatExceptionOfType(FacilityFilterRejectedException.class)
                    .isThrownBy(() -> facilityFilter.enforceFilter("30", SOURCE));
        }

        @Test
        @DisplayName("the thrown exception carries facilityId, sourceKey and reason")
        void exceptionCarriesFacilityIdSourceKeyAndReason() {
            assertThatExceptionOfType(FacilityFilterRejectedException.class)
                    .isThrownBy(() -> facilityFilter("0030").enforceFilter("9999", SOURCE))
                    .satisfies(rejection -> {
                        assertThat(rejection.getFacilityId()).isEqualTo("9999");
                        assertThat(rejection.getSourceKey()).isEqualTo(SOURCE);
                        assertThat(rejection.getReason()).isEqualTo("NOT_IN_ALLOWLIST");
                    });
        }
    }

    @Nested
    @DisplayName("tiberbu.cce.emitter.entries.filtered counter")
    class FilteredEventsCounter {

        @Test
        @DisplayName("incremented, with source/facility/reason tags, only on denial")
        void incrementedOnlyOnDenial() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            FacilityFilter facilityFilter =
                    new FacilityFilter(FacilityFilterProperties.of(List.of("0030")), meterRegistry);

            assertThatExceptionOfType(FacilityFilterRejectedException.class)
                    .isThrownBy(() -> facilityFilter.enforceFilter("9999", SOURCE));

            double filteredCount = meterRegistry.counter("tiberbu.cce.emitter.entries.filtered",
                    "source", SOURCE, "facility", "9999", "reason", "NOT_IN_ALLOWLIST").count();
            assertThat(filteredCount).isEqualTo(1.0);
        }

        @Test
        @DisplayName("not incremented, and no meter registered at all, when the event is admitted")
        void notIncrementedOnAdmission() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            FacilityFilter facilityFilter =
                    new FacilityFilter(FacilityFilterProperties.of(List.of("0030")), meterRegistry);

            facilityFilter.enforceFilter("0030", SOURCE);

            assertThat(meterRegistry.getMeters()).isEmpty();
        }

        @Test
        @DisplayName("not incremented when a null facility ID passes through an active filter")
        void notIncrementedOnNullFacilityPassthrough() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            FacilityFilter facilityFilter =
                    new FacilityFilter(FacilityFilterProperties.of(List.of("0030")), meterRegistry);

            facilityFilter.enforceFilter(null, SOURCE);

            assertThat(meterRegistry.getMeters()).isEmpty();
        }

        @Test
        @DisplayName("repeated denials for the same facility accumulate on the same counter")
        void repeatedDenialsAccumulate() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            FacilityFilter facilityFilter =
                    new FacilityFilter(FacilityFilterProperties.of(List.of("0030")), meterRegistry);

            for (int denialAttempt = 0; denialAttempt < 3; denialAttempt++) {
                assertThatExceptionOfType(FacilityFilterRejectedException.class)
                        .isThrownBy(() -> facilityFilter.enforceFilter("9999", SOURCE));
            }

            double filteredCount = meterRegistry.counter("tiberbu.cce.emitter.entries.filtered",
                    "source", SOURCE, "facility", "9999", "reason", "NOT_IN_ALLOWLIST").count();
            assertThat(filteredCount).isEqualTo(3.0);
        }
    }

    @Nested
    @DisplayName("selectAdmittedFacility — the first allowlisted facility of the bundle, KE-SHRF before FID")
    class SelectAdmittedFacility {

        private static final FacilityDetails KENYA_SHR_0001 = new FacilityDetails("KE-SHRF-0001", null);
        private static final FacilityDetails KENYA_SHR_123 = new FacilityDetails("KE-SHRF-123", "FACILITY 123");
        private static final FacilityDetails FID_234 = new FacilityDetails("FID-234", "FACILITY 234");
        private static final FacilityDetails FID_999 = new FacilityDetails("FID-999", "FACILITY 999");

        @Test
        @DisplayName("only the FID is listed → the FID, with its own name")
        void onlyFidMatches() {
            assertThat(facilityFilter("KE-SHRF-123", "FID-234")
                    .selectAdmittedFacility(List.of(KENYA_SHR_0001, FID_234), SOURCE)).isEqualTo(FID_234);
        }

        @Test
        @DisplayName("only the KE-SHRF ID is listed → the KE-SHRF ID")
        void onlyKenyaShrMatches() {
            assertThat(facilityFilter("KE-SHRF-123", "FID-234")
                    .selectAdmittedFacility(List.of(KENYA_SHR_123, FID_999), SOURCE)).isEqualTo(KENYA_SHR_123);
        }

        @Test
        @DisplayName("both are listed → the KE-SHRF ID has priority")
        void bothMatchKenyaShrWins() {
            assertThat(facilityFilter("KE-SHRF-123", "FID-234")
                    .selectAdmittedFacility(List.of(KENYA_SHR_123, FID_234), SOURCE)).isEqualTo(KENYA_SHR_123);
        }

        @Test
        @DisplayName("no facility in the bundle → passes with no facility")
        void noFacilityPasses() {
            assertThat(facilityFilter("FID-234").selectAdmittedFacility(List.of(), SOURCE)).isNull();
        }

        @Test
        @DisplayName("empty allowlist (filter off) → passes with the first candidate")
        void inactiveFilterPassesWithFirstCandidate() {
            assertThat(facilityFilter().selectAdmittedFacility(List.of(KENYA_SHR_0001, FID_999), SOURCE))
                    .isEqualTo(KENYA_SHR_0001);
        }

        @Test
        @DisplayName("neither is listed → rejected; the reason and the counter name every checked ID")
        void neitherMatchesIsRejected() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            FacilityFilter facilityFilter = new FacilityFilter(
                    FacilityFilterProperties.of(List.of("KE-SHRF-123", "FID-234")), meterRegistry);

            assertThatExceptionOfType(FacilityFilterRejectedException.class)
                    .isThrownBy(() -> facilityFilter.selectAdmittedFacility(List.of(KENYA_SHR_0001, FID_999), SOURCE))
                    .satisfies(rejection -> assertThat(rejection.getFacilityId()).isEqualTo("KE-SHRF-0001,FID-999"));

            double filteredCount = meterRegistry.counter("tiberbu.cce.emitter.entries.filtered",
                    "source", SOURCE, "facility", "KE-SHRF-0001,FID-999", "reason", "NOT_IN_ALLOWLIST").count();
            assertThat(filteredCount).isEqualTo(1.0);
        }
    }
}
