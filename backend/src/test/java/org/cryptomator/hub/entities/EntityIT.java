package org.cryptomator.hub.entities;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.TestTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.cryptomator.hub.api.TestKeys;
import org.hamcrest.CoreMatchers;
import org.hamcrest.MatcherAssert;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;
import java.util.UUID;

@QuarkusTest
@DisplayName("Persistent Entities")
public class EntityIT {

	@Inject
	AccessToken.Repository accessTokenRepo;
	@Inject
	User.Repository userRepo;
	@Inject
	Device.Repository deviceRepo;
	@Inject
	AgroalDataSource dataSource;

	@Test
	@TestTransaction
	@DisplayName("Removing a User cascades to Access")
	void removingUserCascadesToAccess() throws SQLException {
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			// test data will be removed via @TestTransaction
			s.execute("""
					INSERT INTO "authority" ("id", "type", "name") VALUES ('user999', 'USER', 'User 999');
					INSERT INTO "user_details" ("id") VALUES ('user999');
					INSERT INTO "access_token" ("user_id", "vault_id", "vault_masterkey") VALUES ('user999', '7E57C0DE-0000-4000-8000-000100001111', 'jwe.jwe.jwe.vault1.user999');
					""");
		}

		var deleted = userRepo.deleteById("user999");
		var matchAfter = accessTokenRepo.findAll().stream().anyMatch(a -> "user999".equals(a.getUser().getId()));
		Assertions.assertTrue(deleted);
		Assertions.assertFalse(matchAfter);
	}

	@Test
	@TestTransaction
	@DisplayName("Retrieve the correct token when a user has access to multiple vaults")
	void testGetCorrectTokenForDeviceWithAccessToMultipleVaults() {
		var token = accessTokenRepo.unlock(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111"), "user1");
		Assertions.assertEquals(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111"), token.getVault().getId());
		Assertions.assertEquals("user1", token.getUser().getId());
		Assertions.assertEquals("jwe.jwe.jwe.vault1.user1", token.getVaultKey());
	}

	@Test
	@TestTransaction
	@DisplayName("Keys are read as JWKs")
	void testReadKeys() {
		var user = userRepo.findById("user1");
		var userWithoutKeys = userRepo.findById("user2");
		var device = deviceRepo.findById("device1");

		Assertions.assertAll(
				() -> Assertions.assertEquals(TestKeys.ecdh(1), user.getEncryptionPublicKey()),
				() -> Assertions.assertEquals(TestKeys.es384(2), user.getSigningPublicKey()),
				() -> Assertions.assertEquals(TestKeys.ecdh(3), device.getPublickey()),
				() -> Assertions.assertNull(userWithoutKeys.getEncryptionPublicKey()),
				() -> Assertions.assertNull(userWithoutKeys.getSigningPublicKey())
		);
	}

	@Test
	@TestTransaction
	@DisplayName("Keys are stored as JWKs")
	void testStoreKeys() throws SQLException {
		var user = userRepo.findById("user2");
		user.setEncryptionPublicKey(TestKeys.ecdh(4));
		user.setSigningPublicKey(TestKeys.es384(5));
		userRepo.persistAndFlush(user);

		try (var c = dataSource.getConnection(); var s = c.createStatement(); var rs = s.executeQuery("""
				SELECT "encryption_publickey", "signing_publickey" FROM "user_details" WHERE "id" = 'user2'
				""")) {
			Assertions.assertTrue(rs.next());
			Assertions.assertEquals(TestKeys.ecdh(4).toJson(), rs.getString(1));
			Assertions.assertEquals(TestKeys.es384(5).toJson(), rs.getString(2));
		}
	}

	@ParameterizedTest(name = "{0} fails due to {1}")
	@TestTransaction
	@DisplayName("Anything but a JWK bound to the algorithm it is used with is rejected by the database")
	@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
			UPDATE "user_details" SET "encryption_publickey" = '{"alg":"ES384"}' WHERE "id" = 'user1'                   | check_encryption_publickey_alg
			UPDATE "user_details" SET "signing_publickey" = '{"kty":"EC"}' WHERE "id" = 'user1'                         | check_signing_publickey_alg
			UPDATE "user_details" SET "encryption_publickey" = 'MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAE' WHERE "id" = 'user1'  | invalid input syntax for type json
			UPDATE "device" SET "publickey" = '{"alg":"ES384"}' WHERE "id" = 'device1'                                  | check_publickey_alg
			""")
	void testKeyConstraints(String sql, String expectedError) throws SQLException {
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			var e = Assertions.assertThrows(SQLException.class, () -> s.execute(sql));
			MatcherAssert.assertThat(e.getMessage(), CoreMatchers.containsString(expectedError));
		}
	}
}