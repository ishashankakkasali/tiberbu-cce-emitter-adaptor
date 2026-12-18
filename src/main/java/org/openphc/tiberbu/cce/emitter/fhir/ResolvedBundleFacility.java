package org.openphc.tiberbu.cce.emitter.fhir;

import java.util.List;

/**
 * What {@link BundleFacilityResolver} found in one inbound bundle: the allowed facility, and
 * every facility ID it checked against the allowlist on the way.
 *
 * <p>The three outcomes:
 * <ul>
 *   <li>{@code admittedFacility} set → the bundle passes, and every CloudEvent of it carries that
 *       facility, e.g. {@code (FacilityDetails("FID-234", "FACILITY 234"), [KE-SHRF-0001,
 *       FID-234])};</li>
 *   <li>{@code admittedFacility} null, no IDs checked → the bundle names no facility; it passes
 *       with none ({@link #NONE});</li>
 *   <li>{@code admittedFacility} null, IDs checked → none of them is allowed; the facility filter
 *       skips the bundle, naming every checked ID, e.g. {@code (null, [KE-SHRF-0001,
 *       FID-999])}.</li>
 * </ul>
 *
 * @param admittedFacility   the first allowed Organization ID, else the first allowed Location ID,
 *                           with its name; {@code null} when no ID is allowed or there is none
 * @param checkedFacilityIds every distinct facility ID checked, in the order checked; empty when
 *                           the bundle names no facility
 */
public record ResolvedBundleFacility(FacilityDetails admittedFacility, List<String> checkedFacilityIds) {

    /** A bundle naming no facility: nothing to filter on, no facility on its events. */
    public static final ResolvedBundleFacility NONE = new ResolvedBundleFacility(null, List.of());
}
