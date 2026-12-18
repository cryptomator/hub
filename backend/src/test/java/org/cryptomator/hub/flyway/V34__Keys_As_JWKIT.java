package org.cryptomator.hub.flyway;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.cryptomator.hub.api.TestKeys;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Checks what the migration made of the keys inserted by {@code V33.99__Before_JWK_Migration.sql}.
 */
@QuarkusTest
@DisplayName("V34__Keys_As_JWK")
public class V34__Keys_As_JWKIT {

	// TestKeys.ecdh(4) / TestKeys.es384(4):
	private static final String JWK_4 = """
			{"alg":"%s","crv":"P-384","kty":"EC","x":"x2q3pSQNZIcHe00UGkG3fgXgWh2elFL_AYN1219i28xJjOAxzO1IveWrzyv0yM-O","y":"VuxJrC1tjQN_YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4"}""";
	// TestKeys.ecdh(5) / TestKeys.es384(5):
	private static final String JWK_5 = """
			{"alg":"%s","crv":"P-384","kty":"EC","x":"DYRPlVX8U34BW0bTki_K7LWtNVbX2ELHidsjYcQZwGcf-fAAl6WM8X8UTuaZYfDB","y":"o9utizdwSYVGSaOvIsNIojchCJISyCGIGrjN-JF50Vp74T9EMCBqPuMTQv1s7gNJ"}""";
	// TestKeys.ecdh(6) / TestKeys.es384(6):
	private static final String JWK_6 = """
			{"alg":"%s","crv":"P-384","kty":"EC","x":"pB_Ux2sEYfOSox4pC_fTvLBTxrppvBj2oJ9MHvDr-4PSuqS0ZlBueoWJzbTx3Gzi","y":"AApr8QdgPf9eOca6FiQD-bOXG_Uf7uKFQjOVLjpv0OMOTSearu1JJpqqV2CzZXdJ"}""";

	@Inject
	AgroalDataSource dataSource;

	@Test
	@DisplayName("converts both keys of a user")
	void testUserWithBothKeys() throws SQLException {
		var user = selectUser("v34_user1");

		Assertions.assertEquals(List.of(JWK_4.formatted("ECDH-ES+A256KW"), JWK_5.formatted("ES384"), "private_v34_1", "setup_v34_1"), user);
	}

	@Test
	@DisplayName("produces JWKs in exactly the form the application stores them in")
	void testSameAsApplication() throws SQLException {
		var user = selectUser("v34_user1");

		Assertions.assertEquals(TestKeys.ecdh(4).toJson(), user.get(0));
		Assertions.assertEquals(TestKeys.es384(5).toJson(), user.get(1));
	}

	@Test
	@DisplayName("keeps a user without signing key as is and pads coordinates to their full length")
	void testUserWithoutSigningKey() throws SQLException {
		var user = selectUser("v34_user2");

		Assertions.assertEquals(Arrays.asList(JWK_6.formatted("ECDH-ES+A256KW"), null, "private_v34_2", "setup_v34_2"), user);
	}

	@Test
	@DisplayName("removes an encryption key that is not a key, leaving the rest of the user untouched")
	void testUserWithInvalidEncryptionKey() throws SQLException {
		var user = selectUser("v34_user3");

		Assertions.assertEquals(Arrays.asList(null, JWK_5.formatted("ES384"), "private_v34_3", "setup_v34_3"), user);
	}

	@Test
	@DisplayName("removes a signing key on another curve, leaving the rest of the user untouched")
	void testUserWithInvalidSigningKey() throws SQLException {
		var user = selectUser("v34_user4");

		Assertions.assertEquals(Arrays.asList(JWK_4.formatted("ECDH-ES+A256KW"), null, "private_v34_4", "setup_v34_4"), user);
	}

	@Test
	@DisplayName("converts the key of a device and deletes a device whose key is not a key")
	void testDevices() throws SQLException {
		var devices = select("""
				SELECT "id", "publickey", "user_privatekeys" FROM "device" WHERE "id" LIKE 'v34\\_%' ORDER BY "id"
				""", 3);

		Assertions.assertEquals(List.of("v34_device1", JWK_6.formatted("ECDH-ES+A256KW"), "jwe.jwe.jwe.v34_user1.v34_device1"), devices);
	}

	@Test
	@DisplayName("does not convert a point that is not on the curve")
	void testPointNotOnCurve() {
		// key 1 of TestKeys with its last bit flipped:
		var spki = "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEmqWB7aNKQyE7pIj6WLKsdZpB9Y5KfnG0HycjZS+HR5xh15/B1ILcOFhqYUmrOJEnStzgiN/duUcgB3IAyGFAU9Aehe7jK8+rlqdciopjIHwLtp9Epz+UnYcG6H23uuou";

		var jwk = V34__Keys_As_JWK.toJwk(spki, "ES384");

		Assertions.assertTrue(jwk.isEmpty());
	}

	private List<String> selectUser(String id) throws SQLException {
		return select("""
				SELECT "encryption_publickey", "signing_publickey", "privatekeys", "setupcode" FROM "user_details" WHERE "id" = '%s'
				""".formatted(id), 4);
	}

	// the values of all rows, one after another
	private List<String> select(String sql, int columns) throws SQLException {
		var result = new ArrayList<String>();
		try (var c = dataSource.getConnection(); var s = c.createStatement(); var rs = s.executeQuery(sql)) {
			while (rs.next()) {
				for (int i = 1; i <= columns; i++) {
					result.add(rs.getString(i));
				}
			}
		}
		return result;
	}

}
