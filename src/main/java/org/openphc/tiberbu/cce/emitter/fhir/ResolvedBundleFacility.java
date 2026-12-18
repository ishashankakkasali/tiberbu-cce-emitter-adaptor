package org.openphc.tiberbu.cce.emitter.fhir;

import java.util.List;

/**
 * Every facility {@link BundleFacilityResolver} found in one inbound bundle, each with its own
 * name, in priority order: the KE-SHRF IDs in bundle order, then the FID IDs in bundle order.
 *
 * <p>The facility filter picks the FIRST candidate on its allowlist and stamps that one on every
 * CloudEvent of the bundle, so a matched KE-SHRF ID wins over a matched FID. With no allowlist,
 * the first candidate ({@link #defaultFacility()}) is stamped.
 *
 * <p>Example — a bundle naming {@code Organization/KE-SHRF-0001} and {@code Location/FID-234}
 * ("FACILITY 234"): candidates {@code [FacilityDetails("KE-SHRF-0001", null),
 * FacilityDetails("FID-234", "FACILITY 234")]}; allowlist {@code [FID-234]} stamps {@code FID-234}
 * / {@code FACILITY 234}.
 *
 * @param facilityCandidatesInPriorityOrder every distinct facility in the bundle, KE-SHRF first;
 *                                          empty when the bundle names none
 */
public record ResolvedBundleFacility(List<FacilityDetails> facilityCandidatesInPriorityOrder) {

    /** A bundle naming no facility: nothing to filter on, no facility on its events. */
    public static final ResolvedBundleFacility NONE = new ResolvedBundleFacility(List.of());

    /**
     * @return the first candidate — the first KE-SHRF ID, else the first FID — used when there is
     *         no allowlist to match; {@code null} when the bundle names no facility
     */
    public FacilityDetails defaultFacility() {
        return facilityCandidatesInPriorityOrder.isEmpty() ? null : facilityCandidatesInPriorityOrder.get(0);
    }
}
