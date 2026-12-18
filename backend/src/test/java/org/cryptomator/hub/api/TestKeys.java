package org.cryptomator.hub.api;

import org.cryptomator.hub.entities.PublicJwk;

/**
 * Public keys for tests.
 * <p>
 * The first three of the six P-384 keys are part of {@code V9999__Test_Data.sql}: key 1 is the encryption key of user1, key 2 the signing key of user1 and key 3 the key of all devices.
 * The y coordinate of key 6 starts with a zero byte.
 */
public final class TestKeys {

	// x and y coordinates
	private static final String[][] P384_POINTS = {
			{"mqWB7aNKQyE7pIj6WLKsdZpB9Y5KfnG0HycjZS-HR5xh15_B1ILcOFhqYUmrOJEn", "StzgiN_duUcgB3IAyGFAU9Aehe7jK8-rlqdciopjIHwLtp9Epz-UnYcG6H23uuov"},
			{"vn0MSHU-4cw4fER4WfR_nKmxIBU7DrBN0CxBsWjN1f0wfZUOQFt9dg-ex34sYbze", "5ixpkYwgPI5Z1RrZbv7FsGVsvms2Fld5aGLiB4aOjQ-fj057JVKBqC2ybpJqt_kb"},
			{"KrT6wTPnRkUBWA_bm_5minsv8eS3UXy7jl5FFZ7ZDemcit7MadGColAJiAbINpX2", "SuuiU4qb6a9wialc0-BWVuReVr7VnzJyzLaPOVuF6-pIcV3gURkrJWXhra7_8AJ8"},
			{"x2q3pSQNZIcHe00UGkG3fgXgWh2elFL_AYN1219i28xJjOAxzO1IveWrzyv0yM-O", "VuxJrC1tjQN_YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4"},
			{"DYRPlVX8U34BW0bTki_K7LWtNVbX2ELHidsjYcQZwGcf-fAAl6WM8X8UTuaZYfDB", "o9utizdwSYVGSaOvIsNIojchCJISyCGIGrjN-JF50Vp74T9EMCBqPuMTQv1s7gNJ"},
			{"pB_Ux2sEYfOSox4pC_fTvLBTxrppvBj2oJ9MHvDr-4PSuqS0ZlBueoWJzbTx3Gzi", "AApr8QdgPf9eOca6FiQD-bOXG_Uf7uKFQjOVLjpv0OMOTSearu1JJpqqV2CzZXdJ"}
	};

	private TestKeys() {
	}

	/**
	 * Gets one of the P-384 keys, bound to {@code ECDH-ES+A256KW}.
	 *
	 * @param n the number of the key, 1 to 6
	 * @return the key
	 */
	public static PublicJwk ecdh(int n) {
		return new PublicJwk("EC", PublicJwk.ECDH_ES_A256KW, "P-384", P384_POINTS[n - 1][0], P384_POINTS[n - 1][1]);
	}

	/**
	 * Gets one of the P-384 keys, bound to {@code ES384}.
	 *
	 * @param n the number of the key, 1 to 6
	 * @return the key
	 */
	public static PublicJwk es384(int n) {
		return new PublicJwk("EC", PublicJwk.ES384, "P-384", P384_POINTS[n - 1][0], P384_POINTS[n - 1][1]);
	}

	/**
	 * Gets one of the P-384 keys in the format used before keys were exchanged as JWKs.
	 *
	 * @param n the number of the key, 1 to 6
	 * @return the key as base64-encoded SubjectPublicKeyInfo
	 */
	public static String spki(int n) {
		// the DER encoding up to the point's coordinates is 24 bytes long, so its base64 encoding ends at a byte boundary
		var coordinates = P384_POINTS[n - 1][0] + P384_POINTS[n - 1][1];
		return "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAE" + coordinates.replace('-', '+').replace('_', '/');
	}

}
