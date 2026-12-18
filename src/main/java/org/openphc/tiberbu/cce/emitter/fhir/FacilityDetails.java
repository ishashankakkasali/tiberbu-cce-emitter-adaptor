package org.openphc.tiberbu.cce.emitter.fhir;

/**
 * One facility a bundle names — its ID and display name — as {@link
 * BundleFacilityResolver} collects them from the bundle's KE-SHRF and FID facility
 * references; the one the facility filter admits is stamped on every event of that
 * bundle. Mirrors the equivalent {@code
 * FacilityDetails} in cce-compliance-service's {@code
 * FacilityService.upsertFacility()}, which carries the same two values.
 *
 * @param facilityId   a KE-SHRF or FID ID as sent, e.g. {@code
 *                      KE-SHRF-85959216-F689-4BE5-9F92} or {@code FID-37-119138-5};
 *                      never {@code null}
 * @param facilityName the first {@code display} among the bundle's references
 *                      to that same facility ID, e.g. {@code GARISSA COUNTY
 *                      REFERRAL HOSPITAL}; {@code null} when none carries one — a known
 *                      facility ID with no display name is a normal, expected
 *                      outcome, not a resolution failure
 */
public record FacilityDetails(String facilityId, String facilityName) {
}
