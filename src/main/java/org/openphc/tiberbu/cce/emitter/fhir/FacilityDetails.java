package org.openphc.tiberbu.cce.emitter.fhir;

/**
 * A bundle's facility — its ID and display name — as {@link BundleFacilityExtractor}
 * finds it: the first Organization reference, else the first Location reference.
 * It is stamped on every event of that bundle. Mirrors the equivalent {@code
 * FacilityDetails} in cce-compliance-service's {@code
 * FacilityService.upsertFacility()}, which carries the same two values.
 *
 * @param facilityId   the ID as sent, whatever its pattern, e.g. {@code
 *                      KE-SHRF-85959216-F689-4BE5-9F92}, {@code FID-37-119138-5} or {@code 30500};
 *                      never {@code null}
 * @param facilityName the {@code display} on the reference the ID was found on,
 *                      as is, e.g. {@code GARISSA COUNTY REFERRAL HOSPITAL};
 *                      {@code null} when that reference carries none — a known
 *                      facility ID with no display name is a normal, expected
 *                      outcome, not a resolution failure
 */
public record FacilityDetails(String facilityId, String facilityName) {
}
