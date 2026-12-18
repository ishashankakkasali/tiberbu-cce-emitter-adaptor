package org.openphc.tiberbu.cce.emitter.fhir;

/**
 * The facility ID and display name of one inbound bundle, resolved by {@link
 * BundleFacilityResolver} from the bundle's KE-SHRF and FID facility references
 * and stamped on every event of that bundle. Mirrors the equivalent {@code
 * FacilityDetails} in cce-compliance-service's {@code
 * FacilityService.upsertFacility()}, which carries the same two values.
 *
 * @param facilityId   the ID of the first KE-SHRF reference (Organization or Location) in
 *                      the bundle, e.g. {@code KE-SHRF-85959216-F689-4BE5-9F92}, else
 *                      of the first FID reference, e.g. {@code FID-37-119138-5};
 *                      never {@code null} when this record itself is non-null
 *                      — {@link BundleFacilityResolver} returns {@code null}
 *                      outright rather than a record with a null id
 * @param facilityName the first {@code display} among the bundle's references
 *                      to that same facility ID, e.g. {@code GARISSA COUNTY
 *                      REFERRAL HOSPITAL}; {@code null} when none carries one — a known
 *                      facility ID with no display name is a normal, expected
 *                      outcome, not a resolution failure
 */
public record FacilityDetails(String facilityId, String facilityName) {
}
