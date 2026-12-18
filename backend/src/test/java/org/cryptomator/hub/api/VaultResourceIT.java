package org.cryptomator.hub.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import io.agroal.api.AgroalDataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.validation.Validator;
import org.cryptomator.hub.entities.Device;
import org.cryptomator.hub.entities.EffectiveGroupMembership;
import org.cryptomator.hub.entities.EffectiveVaultAccess;
import org.cryptomator.hub.entities.Group;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.entities.Vault;
import org.cryptomator.hub.entities.VaultAccess;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.entities.events.VaultKeyRetrievedEvent;
import org.cryptomator.hub.license.HubLicenseEntitlements;
import org.cryptomator.hub.license.LicenseHolder;
import org.cryptomator.hub.metrics.VaultUnlockMetrics;
import org.cryptomator.hub.rollback.DBRollbackAfter;
import org.cryptomator.hub.rollback.DBRollbackBefore;
import org.flywaydb.core.Flyway;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.when;
import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.Matchers.comparesEqualTo;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.text.IsEqualIgnoringCase.equalToIgnoringCase;
import static org.mockito.Mockito.*;

@QuarkusTest
@DisplayName("Resource /vaults")
public class VaultResourceIT {

	@InjectMock
	EventLogger eventLogger;

	@Inject
	AgroalDataSource dataSource;
	@Inject
	EffectiveVaultAccess.Repository effectiveVaultAccessRepo;
	@Inject
	Vault.Repository vaultRepo;
	@Inject
	Group.Repository groupRepo;
	@Inject
	User.Repository userRepo;
	@InjectSpy
	Device.Repository deviceRepo;
	@Inject
	EffectiveGroupMembership.Repository effectiveGroupMembershipRepo;
	@Inject
	Validator validator;
	@InjectMock
	LicenseHolder licenseHolder;
	@InjectMock
	VaultUnlockMetrics vaultUnlockMetrics;

	@Inject
	@SuppressWarnings("unused") // needed for @DBRollbackBefore, @DBRollbackAfter
	public Flyway flyway;

	@BeforeAll
	static void beforeAll() {
		RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();
	}

	@BeforeEach
	@Transactional
	void setupTestData() {
		var user997 = new User();
		user997.setId("user997");
		user997.setName("User 997");
		user997.setEncryptionPublicKey(TestKeys.ecdh(4));
		user997.setSigningPublicKey(TestKeys.es384(5));
		user997.setPrivateKeys("private997");
		user997.setSetupCode("setup997");

		var user998 = new User();
		user998.setId("user998");
		user998.setName("User 998");

		var user999 = new User();
		user999.setId("user999");
		user999.setName("User 999");
		user999.setEncryptionPublicKey(TestKeys.ecdh(5));
		user999.setSigningPublicKey(TestKeys.es384(6));
		user999.setPrivateKeys("private999");
		user999.setSetupCode("setup999");

		userRepo.persist(user997, user998, user999);

		var group1 = groupRepo.findById("group1");
		group1.getMembers().add(user997);
		group1.getMembers().add(user998);
		group1.getMembers().add(user999);
		groupRepo.persist(group1);

		var group2 = groupRepo.findById("group2");
		group2.getMembers().add(user999);
		groupRepo.persist(group2);

		effectiveGroupMembershipRepo.updateUsers(List.of("user997", "user998", "user999"));
		effectiveGroupMembershipRepo.updateGroups(List.of("group1", "group2"));

		var entitlements = HubLicenseEntitlements.create().withSeats(6L);
		Mockito.doReturn(entitlements).when(licenseHolder).getEntitlements();
		Mockito.doReturn(false).when(licenseHolder).isExpired();
	}

	@AfterEach
	@Transactional
	void cleanupTestData() {
		userRepo.deleteByIds(List.of("user997", "user998", "user999"));
	}

	@Nested
	@DisplayName("Test VaultDto validation")
	class TestVaultDtoValidation {

		private static final UUID VALID_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000100001111");
		private static final String VALID_NAME = "foobar";
		private static final String VALID_MASTERKEY = "base64";
		private static final String VALID_SALT = "base64";
		private static final String VALID_AUTH_PUB = "base64";
		private static final String VALID_AUTH_PRI = "base64";
		private static final String VALID_UVF_METADATA_FILE = "{json}";

		@Test
		void testValidDto() {
			var dto = new VaultResource.VaultDto(VALID_ID, VALID_NAME, Instant.parse("2020-02-20T20:20:20Z"), "foobarbaz", false, 0, Map.of(), Vault.Format.UVF, VALID_UVF_METADATA_FILE, VALID_MASTERKEY, 8, VALID_SALT, VALID_AUTH_PUB, VALID_AUTH_PRI);
			var violations = validator.validate(dto);
			MatcherAssert.assertThat(violations, Matchers.empty());
		}

	}

	@Nested
	@DisplayName("As user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	class AsAuthorizedUser1 {

		@Test
		@DisplayName("GET /vaults/accessible returns 200")
		void testGetSharedOrOwnedNotArchived() {
			when().get("/vaults/accessible")
					.then().statusCode(200)
					.body("id", hasItems(equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100001111"), equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100002222")));
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111 returns 200")
		void testGetVault1() {
			when().get("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100001111"));
		}

		@Test
		@DisplayName("GET /vaults/nonExistingVault returns 404")
		void testGetVault2() {
			when().get("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-BADBADBADBAD")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token returns 200 using user access")
		void testUnlock1() {
			when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordSuccess();
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/access-token returns 200 using group access")
		void testUnlock2() {
			when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault2.user1"));

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordSuccess();
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token returns 200 using user access with evenIfArchived set")
		void testUnlock3() {
			when().get("/vaults/{vaultId}/access-token?evenIfArchived=true", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordSuccess();
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token with remote IP and device ID stores it in audit log")
		void testUnlock4() {
			given().header("HUB-DEVICE-ID", "device3")
					.header("X-Forwarded-For", "1.2.3.4")
					.when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			var timestampCaptor = ArgumentCaptor.forClass(Instant.class);
			Mockito.verify(eventLogger).logVaultKeyRetrieved(
					timestampCaptor.capture(),
					eq("user1"),
					eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111")),
					eq(VaultKeyRetrievedEvent.Result.SUCCESS),
					eq("1.2.3.4"),
					eq("device3")
			);
			Mockito.verify(deviceRepo).updateLastAccess(
					eq("device3"),
					eq(timestampCaptor.getValue()),
					eq("1.2.3.4")
			);
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token without IP and device ID creates audit log")
		void testUnlock5() {
			given().when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			var timestampCaptor = ArgumentCaptor.forClass(Instant.class);
			Mockito.verify(eventLogger).logVaultKeyRetrieved(
					timestampCaptor.capture(),
					eq("user1"),
					eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111")),
					eq(VaultKeyRetrievedEvent.Result.SUCCESS),
					anyString(),
					isNull()
			);
			Mockito.verify(deviceRepo, never()).updateLastAccess(any(), any(), any());
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token with remote IP and unknown device ID (e.g. not yet registered) returns 200 and creates audit log without device")
		void testUnlock6() {
			given().header("HUB-DEVICE-ID", "d3v1c33")
					.header("X-Forwarded-For", "5.6.7.8")
					.when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			Mockito.verify(eventLogger).logVaultKeyRetrieved(
					any(),
					eq("user1"),
					eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111")),
					eq(VaultKeyRetrievedEvent.Result.SUCCESS),
					eq("5.6.7.8"),
					isNull()
			);
			Mockito.verify(deviceRepo, never()).updateLastAccess(any(), any(), any());
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token with remote IP and device ID of another user returns 200 and creates audit log without device")
		void testUnlock7() {
			given().header("HUB-DEVICE-ID", "device2")
					.header("X-Forwarded-For", "5.6.7.8")
					.when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body(is("jwe.jwe.jwe.vault1.user1"));

			Mockito.verify(eventLogger).logVaultKeyRetrieved(
					any(),
					eq("user1"),
					eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111")),
					eq(VaultKeyRetrievedEvent.Result.SUCCESS),
					eq("5.6.7.8"),
					isNull()
			);
			Mockito.verify(deviceRepo, never()).updateLastAccess(any(), any(), any());
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/access-token returns 410 for archived vaults")
		void testUnlockArchived1() {
			when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-00010000AAAA")
					.then().statusCode(410);

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordFailure();
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/access-token returns 410 for archived vaults with evenIfArchived set to false")
		void testUnlockArchived2() {
			when().get("/vaults/{vaultId}/access-token?evenIfArchived=false", "7E57C0DE-0000-4000-8000-00010000AAAA")
					.then().statusCode(410);

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordFailure();
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/access-token returns 200 for archived vaults with evenIfArchived set to true")
		void testUnlockArchived3() {
			when().get("/vaults/{vaultId}/access-token?evenIfArchived=true", "7E57C0DE-0000-4000-8000-00010000AAAA")
					.then().statusCode(200);

			Mockito.verify(vaultUnlockMetrics).recordUnlock();
			Mockito.verify(vaultUnlockMetrics).recordSuccess();
		}

		@Test
		@DisplayName("GET /vaults/users-requiring-access-grant?wait=0 returns 200 with decryptable pending member user997 on vault2")
		void testGetUsersRequiringAccessGrant() {
			// user1 holds a token for vault2 (V9999) and has access to it, so it can re-share and sees vault2's pending members.
			// The Web-of-Trust decision is left to the client, so no trust setup is needed. user997 (group1, member of vault2) has
			// an ecdh key but no token yet, so it is pending. user998 (also group1) has no ecdh key. user999 is a member via group1
			// but an owner via group2, and owners are never granted automatically. We don't assert the total vault count: other
			// tests may leave vaults around.
			given().queryParam("wait", 0)
					.when().get("/vaults/users-requiring-access-grant")
					.then().statusCode(200)
					.body("'7e57c0de-0000-4000-8000-000100002222'", hasItems("user997"))
					.body("'7e57c0de-0000-4000-8000-000100002222'", not(hasItems("user998")))
					.body("'7e57c0de-0000-4000-8000-000100002222'", not(hasItems("user999")));
		}

		@Test
		@DisplayName("GET /vaults/users-requiring-access-grant?wait=0 omits vaults user1 holds a token for but has no access to")
		void testGetUsersRequiringAccessGrantWithoutAccess() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "vault" ("id", "name", "description", "creation_time", "archived", "format")
						VALUES ('7E57C0DE-0000-4000-8000-00010000CCCC', 'Vault C', 'This is a testvault.', '2020-02-20 20:20:20', FALSE, 'VAULT_FORMAT_8');
						INSERT INTO "vault_access" ("vault_id", "authority_id", "role")
						VALUES ('7E57C0DE-0000-4000-8000-00010000CCCC', 'user999', 'MEMBER');
						INSERT INTO "access_token" ("user_id", "vault_id", "vault_masterkey")
						VALUES ('user1', '7E57C0DE-0000-4000-8000-00010000CCCC', 'jwe.jwe.jwe.vaultC.user1');
						""");
			}

			given().queryParam("wait", 0)
					.when().get("/vaults/users-requiring-access-grant")
					.then().statusCode(200)
					.body("'7e57c0de-0000-4000-8000-00010000cccc'", nullValue());

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "vault" WHERE "id" = '7E57C0DE-0000-4000-8000-00010000CCCC';
						""");
			}
		}

		@Test
		@DisplayName("GET /vaults/users-requiring-access-grant?wait=-1 returns 400 (validation)")
		void testGetUsersRequiringAccessGrantNegativeWait() {
			given().queryParam("wait", -1)
					.when().get("/vaults/users-requiring-access-grant")
					.then().statusCode(400);
		}

		@Nested
		@DisplayName("legacy unlock")
		@TestSecurity(user = "User Name 1", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user1")
		})
		class LegacyUnlock {

			@Test
			@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/keys/legacyDevice1 returns 200 using user access")
			void testUnlock1() {
				when().get("/vaults/{vaultId}/keys/{deviceId}", "7E57C0DE-0000-4000-8000-000100001111", "legacyDevice1")
						.then().statusCode(200)
						.body(is("legacy.jwe.jwe.vault1.device1"));
			}

			@Test
			@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/keys/legacyDevice3 returns 200 using group access")
			void testUnlock2() {
				when().get("/vaults/{vaultId}/keys/{deviceId}", "7E57C0DE-0000-4000-8000-000100002222", "legacyDevice3")
						.then().statusCode(200)
						.body(is("legacy.jwe.jwe.vault2.device3"));
			}

			@Test
			@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/keys/noSuchDevice returns 403")
				// legacy unlock must not encourage to register a legacy device by responding with 404 here
			void testUnlock3() {
				when().get("/vaults/{vaultId}/keys/{deviceId}", "7E57C0DE-0000-4000-8000-000100001111", "noSuchDevice")
						.then().statusCode(403);
			}

			@Test
			@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/keys/legacyDevice2 returns 403 and creates audit log without device")
			void testUnlock4() {
				when().get("/vaults/{vaultId}/keys/{deviceId}", "7E57C0DE-0000-4000-8000-000100001111", "legacyDevice2")
						.then().statusCode(403);

				Mockito.verify(eventLogger).logVaultKeyRetrieved(
						any(),
						eq("user1"),
						eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100001111")),
						eq(VaultKeyRetrievedEvent.Result.UNAUTHORIZED),
						anyString(),
						isNull()
				);
			}

			@Test
			@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/keys/someDevice returns 410 for archived vaults")
			void testUnlockArchived() {
				when().get("/vaults/{vaultId}/keys/{deviceId}", "7E57C0DE-0000-4000-8000-00010000AAAA", "legacyDevice1")
						.then().statusCode(410);
			}

		}

	}

	@Nested
	@DisplayName("As user2")
	@TestSecurity(user = "User Name 2", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	class AsAuthorizedUser2 {

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token returns 449, because user2 is not initialized")
		@DBRollbackBefore
		void testUnlock() {
			when().get("/vaults/{vaultId}/access-token", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(449);
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100003333 returns 403 for missing role")
		void testCreateVaultWithMissingRole() {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100003333");
			var vaultDto = new VaultResource.VaultDto(uuid, "My Vault", Instant.parse("2112-12-21T21:12:21Z"), "Test vault 3", false, 0, Map.of(), Vault.Format.UVF, "uvfMetadata3", "masterkey3", 42, "NaCl", "authPubKey3", "authPrvKey3");

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100003333")
					.then().statusCode(403);
		}

	}

	@Nested
	@DisplayName("As vault admin user1")
	@TestSecurity(user = "User Name 1", roles = {"user", "create-vaults"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class CreateVaults {

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100003333 returns 201 ignoring body id")
		void testCreateVault1() {
			var bodyId = UUID.fromString("7E57C0DE-0000-4000-8000-000100007777");
			var vaultDto = new VaultResource.VaultDto(bodyId, "My Vault", Instant.parse("2112-12-21T21:12:21Z"), "Test vault 3", false, 0, Map.of(), Vault.Format.UVF, "uvfMetadata3", "masterkey3", 42, "NaCl", "authPubKey3", "authPrvKey3");

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100003333")
					.then().statusCode(201)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100003333"))
					.body("name", equalTo("My Vault"))
					.body("description", equalTo("Test vault 3"))
					.body("archived", equalTo(false))
					.body("format", equalTo("UVF"))
					.body("uvfMetadataFile", equalTo("uvfMetadata3"));
		}

		@ParameterizedTest(name = "format {0} with uvfMetadataFile {1}")
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100008888 returns 400 if the format contradicts the presence of a UVF metadata file")
		@CsvSource(value = {"UVF, ", "VAULT_FORMAT_8, uvfMetadata8"})
		void testCreateVaultWithContradictingFormat(Vault.Format format, String uvfMetadataFile) {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100008888");
			var vaultDto = new VaultResource.VaultDto(uuid, "My Vault", Instant.parse("2112-12-21T21:12:21Z"), "Test vault 8", false, 0, Map.of(), format, uvfMetadataFile, null, null, null, null, null);

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100008888")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD returns 400 due to malformed request body")
		void testCreateVault2() {
			given().contentType(ContentType.JSON)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-BADBADBADBAD") // invalid body (expected json)
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100006666 returns 400 due to missing emergencyKeyShares")
		void testCreateVaultWithoutEmergencyKeyShares() {
			var body = Map.of("id", "7E57C0DE-0000-4000-8000-000100006666", "name", "My Vault");

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100006666")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100004444 returns 201 ignoring archived flag and implying the format if not given")
		void testCreateVault3() {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100004444");
			var vaultDto = new VaultResource.VaultDto(uuid, "My Vault", Instant.parse("2112-12-21T21:12:21Z"), "Test vault 4", true, 0, Map.of(), null, null, "masterkey4", 42, "NaCl", "authPubKey4", "authPrvKey4");

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100004444")
					.then().statusCode(201)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100004444"))
					.body("name", equalTo("My Vault"))
					.body("description", equalTo("Test vault 4"))
					.body("archived", equalTo(false))
					.body("format", equalTo("VAULT_FORMAT_8"))
					.body("uvfMetadataFile", nullValue());
		}

		@Test
		@Order(2)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100003333 returns 200, updating only name and description (archived flag, format and UVF metadata file ignored)")
		void testUpdateVault() {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100003333");
			var vaultDto = new VaultResource.VaultDto(uuid, "VaultUpdated", Instant.parse("2222-11-11T11:11:11Z"), "Vault updated.", true, 0, Map.of(), Vault.Format.VAULT_FORMAT_8, "doNotUpdate", "doNotUpdate", 27, "doNotUpdate", "doNotUpdate", "doNotUpdate");
			given().contentType(ContentType.JSON)
					.body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100003333")
					.then().statusCode(200)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100003333"))
					.body("name", equalTo("VaultUpdated"))
					.body("description", equalTo("Vault updated."))
					.body("archived", equalTo(false))
					.body("creationTime", not("2222-11-11T11:11:11Z"))
					.body("format", equalTo("UVF"))
					.body("uvfMetadataFile", equalTo("uvfMetadata3"));
			verify(eventLogger, never()).logEmergencyAccessSetup(any(), any(), any(), any());
		}

		@ParameterizedTest(name = "{0}")
		@Order(3)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100003333 returns 200 and records an emergency access setup only if there are new emergency key shares")
		@CsvSource(value = {"new key shares, 1", "unchanged key shares, 0"})
		void testUpdateEmergencyKeyShares(String scenario, int expectedSetupEvents) {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100003333");
			// not a VaultDto, as the order of the council members must be defined:
			var body = """
					{
						"id": "7E57C0DE-0000-4000-8000-000100003333", "name": "VaultUpdated", "description": "Vault updated.", "archived": false,
						"requiredEmergencyKeyShares": 2,
						"emergencyKeyShares": {"user1": "jwe.jwe.jwe.emergency3.user1", "user2": "jwe.jwe.jwe.emergency3.user2"}
					}
					""";

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100003333")
					.then().statusCode(200)
					.body("requiredEmergencyKeyShares", is(2))
					.body("emergencyKeyShares.user1", equalTo("jwe.jwe.jwe.emergency3.user1"))
					.body("emergencyKeyShares.user2", equalTo("jwe.jwe.jwe.emergency3.user2"));
			verify(eventLogger, times(expectedSetupEvents)).logEmergencyAccessSetup(eq(uuid), eq("user1"), contains("\"requiredEmergencyKeyShares\": 2, \"emergencyCouncilMemberIds\": [\"user1\", \"user2\"]"), any());
		}

	}

	@Nested
	@DisplayName("As vault owner user1, replacing vault.uvf")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	class ReplaceUvfMetadata {

		private static final String VAULT_ID = "7E57C0DE-0000-4000-8000-00010000DDDD";
		private static final String CURRENT_FILE = "{\"protected\":\"current\"}";

		@BeforeEach
		void setup() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "vault" ("id", "name", "description", "creation_time", "archived", "format", "uvf_metadata_file")
						VALUES ('%1$s', 'Vault D', 'This is a UVF testvault.', '2020-02-20 20:20:20', FALSE, 'UVF', '%2$s');
						INSERT INTO "vault_access" ("vault_id", "authority_id", "role")
						VALUES ('%1$s', 'user1', 'OWNER'), ('%1$s', 'user2', 'MEMBER');
						INSERT INTO "access_token" ("user_id", "vault_id", "vault_masterkey")
						VALUES ('user1', '%1$s', 'jwe.jwe.jwe.vaultD.user1'), ('user2', '%1$s', 'jwe.jwe.jwe.vaultD.user2');
						""".formatted(VAULT_ID, CURRENT_FILE));
			}
		}

		@AfterEach
		void teardown() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "vault" WHERE "id" = '%s';
						""".formatted(VAULT_ID));
			}
		}

		private static String digest(String file) throws NoSuchAlgorithmException {
			var digest = MessageDigest.getInstance("SHA-256").digest(file.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
		}

		private Map<String, String> storedState() throws SQLException {
			var result = new HashMap<String, String>();
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				try (var rs = s.executeQuery("SELECT \"uvf_metadata_file\" FROM \"vault\" WHERE \"id\" = '%s'".formatted(VAULT_ID))) {
					rs.next();
					result.put("vault.uvf", rs.getString(1));
				}
				try (var rs = s.executeQuery("SELECT \"user_id\", \"vault_masterkey\" FROM \"access_token\" WHERE \"vault_id\" = '%s'".formatted(VAULT_ID))) {
					while (rs.next()) {
						result.put(rs.getString(1), rs.getString(2));
					}
				}
			}
			return result;
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-00010000DDDD/uvf returns 204, replacing vault.uvf and all access tokens")
		void testReplace() throws Exception {
			var body = Map.of("previousUvfMetadataFileDigest", digest(CURRENT_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}", "accessTokens", Map.of("user1", "jwe.jwe.jwe.vaultD.newUser1"));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}/uvf", VAULT_ID)
					.then().statusCode(204);

			Assertions.assertEquals(Map.of("vault.uvf", "{\"protected\":\"new\"}", "user1", "jwe.jwe.jwe.vaultD.newUser1"), storedState(), "user2's token for the previous key material is gone");
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-00010000DDDD/uvf returns 409 and changes nothing if vault.uvf has been changed in the meantime")
		void testReplaceStale() throws Exception {
			var before = storedState();
			var body = Map.of("previousUvfMetadataFileDigest", digest("{\"protected\":\"outdated\"}"), "uvfMetadataFile", "{\"protected\":\"new\"}", "accessTokens", Map.of("user1", "jwe.jwe.jwe.vaultD.newUser1"));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}/uvf", VAULT_ID)
					.then().statusCode(409);

			Assertions.assertEquals(before, storedState());
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-00010000DDDD/uvf returns 400 for an empty set of access tokens")
		void testReplaceWithoutTokens() throws Exception {
			var body = Map.of("previousUvfMetadataFileDigest", digest(CURRENT_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}", "accessTokens", Map.of());

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}/uvf", VAULT_ID)
					.then().statusCode(400);
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100001111/uvf returns 400 for a Vault Format 8 vault")
		void testReplaceVaultFormat8() throws Exception {
			var body = Map.of("previousUvfMetadataFileDigest", digest(CURRENT_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}", "accessTokens", Map.of("user1", "jwe.jwe.jwe.vault1.newUser1"));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}/uvf", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/uvf returns 403 for a mere member")
		void testReplaceAsMember() throws Exception {
			var body = Map.of("previousUvfMetadataFileDigest", digest(CURRENT_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}", "accessTokens", Map.of("user1", "jwe.jwe.jwe.vault2.newUser1"));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/vaults/{vaultId}/uvf", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(403);
		}

	}

	@Nested
	@DisplayName("As vault owner user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class GrantAccess {

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 404 for [user1, user666]")
		void testGrantAccess0() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "jwe.jwe.jwe.vault1.user1", "user666", "jwe.jwe.jwe.vault1.user666"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 200 for [user998, user999]")
		void testGrantAccess1() {
			given().contentType(ContentType.JSON).body(Map.of("user998", "jwe.jwe.jwe.vault1.user998", "user999", "jwe.jwe.jwe.vault1.user999"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 200 for user1")
		void testGrantAccess2() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "jwe.jwe.jwe.vault1.user1"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD/access-tokens returns 403 (not owning this vault)")
		void testGrantAccess3() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "jwe.jwe.jwe.vault666.user1"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-BADBADBADBAD")
					.then().statusCode(403);

			Mockito.verify(deviceRepo, never()).updateLastAccess(any(), any(), any());
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 404 for nonExistingUser")
		void testGrantAccess4() {
			given().contentType(ContentType.JSON).body(Map.of("user666", "jwe.jwe.jwe.vault1.user666"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 400 for empty body")
		void testGrantAccess5() {
			given().contentType(ContentType.JSON).body(Map.of())
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 400 for syntactically invalid token (not a JWE)")
		void testGrantAccessInvalidToken() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "not-a-jwe"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens returns 400 for syntactically invalid user id")
		void testGrantAccessInvalidUserId() {
			given().contentType(ContentType.JSON).body(Map.of("bad!id", "jwe.jwe.jwe.vault1.user1"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/access-tokens returns 200 for user1 and vault archived")
		void testGrantAccessArchived() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "jwe.jwe.jwe.vaultAAA.user1"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-00010000AAAA")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens (manual) returns 403 for non-owner member user1")
		void testManualGrantByNonOwnerForbidden() {
			// user1 is only a MEMBER of vault2 (via group1), so the owner-only manual endpoint must reject the grant.
			given().contentType(ContentType.JSON).body(Map.of("user999", "jwe.jwe.jwe.vault2.user999"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(403);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens/auto returns 200 for user997 (member-initiated automatic grant to a pending member)")
		void testAutoGrantByMember() {
			// Same member (user1, non-owner of vault2) as above, but via the auto endpoint, which any member may call.
			// user997 is in group1 (member of vault2), has a public key, and holds no token yet → pending.
			given().contentType(ContentType.JSON).body(Map.of("user997", "jwe.jwe.jwe.vault2.user997"))
					.when().post("/vaults/{vaultId}/access-tokens/auto", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200);

			// the grant must be recorded as automatic (true), attributed to the member who performed it
			Mockito.verify(eventLogger).logVaultAccessGranted("user1", UUID.fromString("7E57C0DE-0000-4000-8000-000100002222"), "user997", true);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens/auto returns 400 for user999 (pending owner)")
		void testAutoGrantToOwner() {
			// user999 is pending on vault2 but owns it via group2, so the auto endpoint must reject them.
			given().contentType(ContentType.JSON).body(Map.of("user999", "jwe.jwe.jwe.vault2.user999"))
					.when().post("/vaults/{vaultId}/access-tokens/auto", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens/auto returns 402 if license seats are exceeded")
		void testAutoGrantExceedingSeats() {
			var entitlements = HubLicenseEntitlements.create().withSeats(1L);
			Mockito.doReturn(entitlements).when(licenseHolder).getEntitlements();

			given().contentType(ContentType.JSON).body(Map.of("user997", "jwe.jwe.jwe.vault2.user997"))
					.when().post("/vaults/{vaultId}/access-tokens/auto", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(402);
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens/auto returns 400 for user998 (not awaiting a grant: no public key)")
		void testAutoGrantToNonPending() {
			// user998 is in group1 (member of vault2) but has no public key, so it is not awaiting a grant and must be rejected.
			given().contentType(ContentType.JSON).body(Map.of("user998", "jwe.jwe.jwe.vault2.user998"))
					.when().post("/vaults/{vaultId}/access-tokens/auto", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);
		}

	}

	@Nested
	@DisplayName("Managing members as user2")
	@TestSecurity(user = "User Name 2", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class ManageAccessAsUser2 {

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/users/user9999 returns 404 - no such user")
		void addNonExistingUser() {
			given().when().put("/vaults/{vaultId}/users/{userId}", "7E57C0DE-0000-4000-8000-000100002222", "user9999")
					.then().statusCode(404);
		}

		@Test
		@Order(2)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD/users/user2 returns 403 - not owning a nonexisting vault")
		void addUserToNonExistingVault() {
			given().when().put("/vaults/{vaultId}/users/{userId}", "7E57C0DE-0000-4000-8000-BADBADBADBAD", "user2")
					.then().statusCode(403);
		}

		@Test
		@Order(4)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/members does not contain user2")
		void getMembersOfVault2a() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("users.id", not(hasItems("user2")));
		}

		@Test
		@Order(4)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/members returns 403")
		void getMembersOfVault1() {
			when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(403);
		}

		@Test
		@Order(5)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/users-requiring-access-grant contains user2 via group membership")
		void testGetUsersRequiringAccess1() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE "user_details"
						SET encryption_publickey='%s', signing_publickey='%s', privatekeys='private2', setupcode='setup2'
						WHERE id='user2';
						""".formatted(TestKeys.ecdh(4).toJson(), TestKeys.es384(5).toJson()));
			}

			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", hasItems("user2"));

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE
						"user_details" SET encryption_publickey=NULL, signing_publickey=NULL, privatekeys=NULL, setupcode=NULL
						WHERE id='user2';
						""");
			}
		}

		@Test
		@Order(6)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/members/user2 returns 201")
		void testGrantDirectAccessToSelf() {
			given().when().put("/vaults/{vaultId}/users/{userId}", "7E57C0DE-0000-4000-8000-000100002222", "user2")
					.then().statusCode(201);
		}

		@Test
		@Order(7)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/members does contain user2 directly")
		void getMembersOfVault2b() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", hasItems("user2"));
		}

		@Test
		@Order(8)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/users-requiring-access-grant contains not disabled user2")
		void testGetUsersRequiringAccessExcludesDisabledUser() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE
						"user_details" SET encryption_publickey='%s', signing_publickey='%s', privatekeys='private2', setupcode='setup2', enabled=FALSE
						WHERE id='user2';
						""".formatted(TestKeys.ecdh(4).toJson(), TestKeys.es384(5).toJson()));
			}

			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", not(hasItems("user2")));

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE
						"user_details" SET encryption_publickey=NULL, signing_publickey=NULL, privatekeys=NULL, setupcode=NULL, enabled=TRUE
						WHERE id='user2';
						""");
			}
		}

		@Test
		@Order(10)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/users-requiring-access-grant contains user2 once with highest role")
		void testGetUsersRequiringAccess2() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE
						"user_details" SET encryption_publickey='%s', signing_publickey='%s', privatekeys='private2', setupcode='setup2'
						WHERE id='user2';
						""".formatted(TestKeys.ecdh(4).toJson(), TestKeys.es384(5).toJson()));
			}

			// user2 is OWNER via group2 and MEMBER directly (added in testGrantDirectAccessToSelf())
			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("findAll { it.id == 'user2' }", hasSize(1))
					.body("find { it.id == 'user2' }.vaultRole", is("OWNER"));

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						UPDATE
						"user_details" SET encryption_publickey=NULL, signing_publickey=NULL, privatekeys=NULL, setupcode=NULL
						WHERE id='user2';
						""");
			}
		}

		@Test
		@Order(11)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/access-tokens for user2 returns 200")
		void testGrantAccess() {
			given().contentType(ContentType.JSON).body(Map.of("user2", "jwe.jwe.jwe.vault2.user2"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200);
		}

		@Test
		@Order(12)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/users-requiring-access-grant contains not user2")
		void testGetUsersRequiringAccess3() {
			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", not(hasItems("user2")));
		}

		@Test
		@Order(13)
		@DisplayName("DELETE /vaults/7E57C0DE-0000-4000-8000-000100002222/members/user2 returns 204")
		void testRevokeAccess() { // previously added in testGrantAccess()
			given().when().delete("/vaults/{vaultId}/authority/{userId}", "7E57C0DE-0000-4000-8000-000100002222", "user2")
					.then().statusCode(204);
		}

		@Test
		@Order(14)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/members adds, removes and updates members")
		void setMembersOfVault2() {
			given().when().contentType(ContentType.JSON).body("""
							{
								"user1": "MEMBER",
								"user2": "OWNER",
								"group2": "MEMBER"
							}
							""").put("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(204);
			var vaultId = UUID.fromString("7E57C0DE-0000-4000-8000-000100002222");
			Mockito.verify(eventLogger).logVaultMemberAdded("user2", vaultId, "user1", VaultAccess.Role.MEMBER);
			Mockito.verify(eventLogger).logVaultMemberAdded("user2", vaultId, "user2", VaultAccess.Role.OWNER);
			Mockito.verify(eventLogger).logVaultMemberRemoved("user2", vaultId, "group1");
			Mockito.verify(eventLogger).logVaultMemberUpdated("user2", vaultId, "group2", VaultAccess.Role.MEMBER);
		}

		@Test
		@Order(15)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/members restores original members")
		void restoreOriginalMembersOfVault2() { // as defined in V9999__Tst_Data.sql
			given().when().contentType(ContentType.JSON).body("""
							{
								"group1": "MEMBER",
								"group2": "OWNER"
							}
							""").put("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(204);
			var vaultId = UUID.fromString("7E57C0DE-0000-4000-8000-000100002222");
			Mockito.verify(eventLogger).logVaultMemberRemoved("user2", vaultId, "user1");
			Mockito.verify(eventLogger).logVaultMemberRemoved("user2", vaultId, "user2");
			Mockito.verify(eventLogger).logVaultMemberAdded("user2", vaultId, "group1", VaultAccess.Role.MEMBER);
			Mockito.verify(eventLogger).logVaultMemberUpdated("user2", vaultId, "group2", VaultAccess.Role.OWNER);

		}

		@Test
		@Order(16)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/members does not contain user2")
		@DBRollbackAfter
		void getMembersOfVault2c() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", not(hasItems("user2")))
					.body("id", hasItems("group1", "group2"))
			;
		}

		@Test
		@Order(17)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/effective-users/preview resolves prospective members without persisting them")
		void previewEffectiveUsers() {
			// user997 (direct OWNER, MEMBER via group1) → OWNER; user999 (via group1 only) → MEMBER; user1 (group1) → MEMBER, even though already holding a token for vault2;
			// user998 (group1) has no key; user2 (group2) is not part of the prospective members:
			given().when().contentType(ContentType.JSON).body("""
							{
								"group1": "MEMBER",
								"user997": "OWNER"
							}
							""").post("/vaults/{vaultId}/effective-users/preview", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", hasItems("user997", "user999", "user1"))
					.body("id", not(hasItems("user998", "user2")))
					.body("findAll { it.id == 'user997' }", hasSize(1))
					.body("find { it.id == 'user997' }.vaultRole", is("OWNER"))
					.body("find { it.id == 'user999' }.vaultRole", is("MEMBER"))
					.body("find { it.id == 'user1' }.vaultRole", is("MEMBER"));

			// nothing persisted:
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", hasItems("group1", "group2"))
					.body("id", not(hasItems("user997")));
			Mockito.verify(eventLogger, Mockito.never()).logVaultMemberAdded(any(), eq(UUID.fromString("7E57C0DE-0000-4000-8000-000100002222")), eq("user997"), any());
		}

		@Test
		@Order(17)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/effective-users/preview returns 400 for empty body")
		void previewEffectiveUsersEmpty() {
			given().when().contentType(ContentType.JSON).body("{}").post("/vaults/{vaultId}/effective-users/preview", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);
		}

		@Test
		@Order(17)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100002222/effective-users/preview returns 400 for null role")
		void previewEffectiveUsersNullRole() {
			given().when().contentType(ContentType.JSON).body("""
							{
								"user997": null
							}
							""").post("/vaults/{vaultId}/effective-users/preview", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);
		}

		@Test
		@Order(17)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/members returns 400 for null role")
		void setMembersNullRole() {
			given().when().contentType(ContentType.JSON).body("""
							{
								"user997": null
							}
							""").put("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);
		}

		@Test
		@Order(17)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100002222/members returns 400 and changes nothing if none of the given members exists")
		void setMembersNoneExisting() {
			given().when().contentType(ContentType.JSON).body("""
							{
								"nonExistingUser": "OWNER",
								"nonExistingGroup": "MEMBER"
							}
							""").put("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(400);

			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(200)
					.body("id", hasItems("group1", "group2"));
		}

		@Test
		@Order(17)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD/effective-users/preview returns 403 - not owning a nonexisting vault")
		void previewEffectiveUsersUnknownVault() {
			given().when().contentType(ContentType.JSON).body("""
							{
								"user997": "OWNER"
							}
							""").post("/vaults/{vaultId}/effective-users/preview", "7E57C0DE-0000-4000-8000-BADBADBADBAD")
					.then().statusCode(403);
		}
	}

	@Nested
	@DisplayName("Managing groups as user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class ManageAccessAsUser1 {

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100001111/groups/group3000 returns 404")
		void addNonExistingGroup() {
			given().when().put("/vaults/{vaultId}/groups/{groupId}", "7E57C0DE-0000-4000-8000-000100001111", "group3000")
					.then().statusCode(404);
		}

		@Test
		@Order(2)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100001111/groups/group2 returns 201")
		void addGroupToVault() {
			given().when().put("/vaults/{vaultId}/groups/{groupId}", "7E57C0DE-0000-4000-8000-000100001111", "group2")
					.then().statusCode(201);
		}

		@Test
		@Order(3)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/members does contain group2 with memberSize=2")
		void getMembersOfVault1a() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("find { it.id == 'group2' }.memberSize", equalTo(2));
		}

		@Test
		@Order(3)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100002222/members returns 403")
		void getMembersOfVault2() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(403);
		}

		@Test
		@Order(4)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/users-requiring-access-grant contains user999")
		void testGetUsersRequiringAccess3() {
			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("id", hasItems("user999"));
		}

		@Test
		@Order(5)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/access-tokens for user999 returns 200")
		void testGrantAccess2() {
			given().contentType(ContentType.JSON).body(Map.of("user999", "jwe.jwe.jwe.vault2.user999"))
					.when().post("/vaults/{vaultId}/access-tokens/", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200);

			given().when().get("/vaults/{vaultId}/users-requiring-access-grant", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("id", not(hasItems("user999")));
		}

		@Test
		@Order(7)
		@DisplayName("DELETE /vaults/7E57C0DE-0000-4000-8000-000100001111/groups/group2 returns 204")
		void removeGroup2() {
			given().when().delete("/vaults/{vaultId}/authority/{groupId}", "7E57C0DE-0000-4000-8000-000100001111", "group2")
					.then().statusCode(204);
		}

		@Test
		@Order(8)
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/members does not contain group2")
		@DBRollbackAfter
		void getMembersOfVault1b() {
			given().when().get("/vaults/{vaultId}/members", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("id", not(hasItems("group2")));
		}

	}

	@Nested
	@DisplayName("Deleting vaults as user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class DeleteVaultAsUser1 {

		@Test
		@Order(1)
		@DisplayName("DELETE /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD returns 403 for non-existing vault")
		void deleteNonExistingVault() {
			when().delete("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-BADBADBADBAD")
					.then().statusCode(403);
		}

		@Test
		@Order(2)
		@DisplayName("DELETE /vaults/7E57C0DE-0000-4000-8000-000100002222 returns 403, because user1 is only a member")
		void deleteVault2() {
			when().delete("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100002222")
					.then().statusCode(403);
		}

		@Test
		@Order(3)
		@DisplayName("DELETE /vaults/7E57C0DE-0000-4000-8000-000100001111 returns 204, subsequent GET returns 404")
		@DBRollbackAfter
		void deleteVault1() {
			when().delete("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(204);

			when().get("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(404);
		}
	}

	@Nested
	@DisplayName("Claim Ownership")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class ClaimOwnership {

		private static Algorithm JWT_ALG;

		@BeforeAll
		void setup() throws GeneralSecurityException {
			var keyPairGen = KeyPairGenerator.getInstance("EC");
			keyPairGen.initialize(new ECGenParameterSpec("secp384r1"));
			var keyPair = keyPairGen.generateKeyPair();
			JWT_ALG = Algorithm.ECDSA384((ECPrivateKey) keyPair.getPrivate());

			//transaction context required for persistence
			QuarkusTransaction.requiringNew()
					.timeout(10)
					.call(() -> {
						Vault v = new Vault();
						v.setId(UUID.fromString("7E57C0DE-0000-4000-8000-000100009999"));
						v.setName("ownership-test-vault");
						v.setFormat(Vault.Format.VAULT_FORMAT_8);
						v.setCreationTime(Instant.now());
						v.setAuthenticationPublicKey(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
						vaultRepo.persist(v);
						return 0;
					});
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT has wrong SUB")
		void testClaimOwnershipIncorrectJWT1() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("userBAD")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT missing NBF")
		void testClaimOwnershipIncorrectJWT2() {
			var proof = JWT.create()
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT not yet valid")
		void testClaimOwnershipIncorrectJWT3() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().plusSeconds(60))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT missing EXP")
		void testClaimOwnershipIncorrectJWT4() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT expired")
		void testClaimOwnershipIncorrectJWT5() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().minusSeconds(60))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT wrong vaultId")
		void testClaimOwnershipIncorrectJWT6() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "wrong")
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 400 - JWT wrong signature")
		void testClaimOwnershipIncorrectJWT7() throws GeneralSecurityException {
			var keyPairGen = KeyPairGenerator.getInstance("EC");
			keyPairGen.initialize(new ECGenParameterSpec("secp384r1"));
			var differentKey = keyPairGen.generateKeyPair();
			var alg = Algorithm.ECDSA384((ECPrivateKey) differentKey.getPrivate());

			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(alg);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(400);
		}

		@Test
		@Order(1)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-BADBADBADBAD/claim-ownership returns 404")
		void testClaimOwnershipNoSuchVault() {
			var proof = JWT.create()
					.withJWTId(UUID.randomUUID().toString())
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.withIssuedAt(Instant.now())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-BADBADBADBAD")
					.then().statusCode(404);
		}

		@Test
		@Order(2)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 200")
		void testClaimOwnershipSuccess() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(200);
		}

		@Test
		@Order(3)
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100009999/claim-ownership returns 409")
		void testClaimOwnershipAlreadyClaimed() {
			var proof = JWT.create()
					.withNotBefore(Instant.now().minusSeconds(10))
					.withExpiresAt(Instant.now().plusSeconds(10))
					.withSubject("user1")
					.withClaim("vaultId", "7E57C0DE-0000-4000-8000-000100009999".toLowerCase())
					.sign(JWT_ALG);

			given().param("proof", proof)
					.when().post("/vaults/{vaultId}/claim-ownership", "7E57C0DE-0000-4000-8000-000100009999")
					.then().statusCode(409);
		}

		@AfterAll
		void cleanup() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "vault" WHERE "id" = '7E57C0DE-0000-4000-8000-000100009999';
						""");
			}
		}

	}

	@Nested
	@DisplayName("As admin user2 (non-owner)")
	@TestSecurity(user = "User Name 2", roles = {"user", "admin"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class AdminArchiveVault {

		@Test
		@Order(1)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100001111/archived returns 200 for admin archiving vault")
		@DBRollbackAfter
		void testAdminArchiveVault() {
			given().contentType(ContentType.TEXT).body("true")
					.when().put("/vaults/{vaultId}/archived", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(200)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100001111"))
					.body("name", equalTo("Vault 1"))
					.body("archived", equalTo(true));
		}

		@Test
		@Order(2)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-00010000AAAA/archived returns 200 for admin unarchiving vault")
		@DBRollbackAfter
		void testAdminUnarchiveVault() {
			given().contentType(ContentType.TEXT).body("false")
					.when().put("/vaults/{vaultId}/archived", "7E57C0DE-0000-4000-8000-00010000AAAA")
					.then().statusCode(200)
					.body("id", equalToIgnoringCase("7E57C0DE-0000-4000-8000-00010000AAAA"))
					.body("name", equalTo("Vault Archived"))
					.body("archived", equalTo(false));
		}

		@Test
		@Order(3)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100001111 returns 403 for admin updating vault they don't own")
		void testAdminCannotUpdateVaultTheyDontOwn() {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100001111");
			var vaultDto = new VaultResource.VaultDto(uuid, "Vault 1", Instant.parse("2020-02-20T20:20:20Z"), "This is a testvault.", true, 0, Map.of(), Vault.Format.UVF, "uvfMetadata1", "masterkey1", 42, "salt1", "authPubKey1", "authPrvKey1");

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100001111")
					.then().statusCode(403);
		}

		@Test
		@Order(4)
		@DisplayName("PUT /vaults/7E57C0DE-0000-4000-8000-000100005555 returns 403 for admin creating vault without create-vaults role")
		void testAdminCannotCreateVaultWithoutCreateVaultsRole() {
			var uuid = UUID.fromString("7E57C0DE-0000-4000-8000-000100005555");
			var vaultDto = new VaultResource.VaultDto(uuid, "New Vault", Instant.parse("2112-12-21T21:12:21Z"), "Should not be created", false, 0, Map.of(), Vault.Format.UVF, "uvfMetadata5", "masterkey5", 42, "NaCl", "authPubKey5", "authPrvKey5");

			given().contentType(ContentType.JSON).body(vaultDto)
					.when().put("/vaults/{vaultId}", "7E57C0DE-0000-4000-8000-000100005555")
					.then().statusCode(403);
		}

	}

	@Nested
	@DisplayName("As emergency access council member user2, who is no vault owner")
	@TestSecurity(user = "User Name 2", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	class AsCouncilMemberUser2 {

		private static final String VAULT_ID = "7E57C0DE-0000-4000-8000-000100001111";

		@BeforeEach
		void setup() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "emergency_key_shares" ("vault_id", "council_member_id", "emergency_key_share")
						VALUES ('%s', 'user2', 'jwe.jwe.jwe.emergency.user2');
						""".formatted(VAULT_ID));
			}
		}

		@AfterEach
		void teardown() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "emergency_key_shares" WHERE "vault_id" = '%s' AND "council_member_id" = 'user2';
						""".formatted(VAULT_ID));
			}
		}

		@Test
		@DisplayName("GET /vaults/7E57C0DE-0000-4000-8000-000100001111/members returns 200")
		void testGetMembers() {
			when().get("/vaults/{vaultId}/members", VAULT_ID)
					.then().statusCode(200)
					.body("id", hasItems("user1", "user2"));
		}

		@Test
		@DisplayName("POST /vaults/7E57C0DE-0000-4000-8000-000100001111/effective-users/preview returns 200")
		void testPreviewEffectiveUsers() {
			given().contentType(ContentType.JSON).body(Map.of("user1", "OWNER"))
					.when().post("/vaults/{vaultId}/effective-users/preview", VAULT_ID)
					.then().statusCode(200)
					.body("id", hasItems("user1"));
		}

		// a single council member must not change the vault, this takes a recovery process approved by the required number of council members
		@ParameterizedTest(name = "{0} {1}")
		@DisplayName("owner-only endpoints changing the vault (or not needed for emergency access) return 403")
		@CsvSource(delimiter = '|', value = {
				"PUT    | /vaults/{vaultId}/members                       | {\"user2\": \"OWNER\"}",
				"PUT    | /vaults/{vaultId}/users/user2?role=OWNER        | {}",
				"DELETE | /vaults/{vaultId}/authority/user1               | {}",
				"GET    | /vaults/{vaultId}/users-requiring-access-grant  | {}",
				"PUT    | /vaults/{vaultId}/uvf                           | {\"previousUvfMetadataFileDigest\": \"digest\", \"uvfMetadataFile\": \"file\", \"accessTokens\": {\"user2\": \"jwe.jwe.jwe.vault1.user2\"}}",
				"POST   | /vaults/{vaultId}/access-tokens                 | {\"user2\": \"jwe.jwe.jwe.vault1.user2\"}",
				"PUT    | /vaults/{vaultId}                               | {\"id\": \"7E57C0DE-0000-4000-8000-000100001111\", \"name\": \"Vault 1\", \"archived\": false, \"requiredEmergencyKeyShares\": 1, \"emergencyKeyShares\": {\"user2\": \"jwe.jwe.jwe.emergency.user2\"}}",
		})
		void testChangesAreForbidden(String method, String path, String body) {
			given().contentType(ContentType.JSON).body(body)
					.when().request(method, path, VAULT_ID)
					.then().statusCode(403);
		}

	}

	@Nested
	@DisplayName("As unauthenticated user")
	class AsAnonymous {

		@DisplayName("401 Unauthorized")
		@ParameterizedTest(name = "{0} {1}")
		@CsvSource(value = {
				"GET, /vaults/accessible",
				"GET, /vaults/7E57C0DE-0000-4000-8000-000100001111",
				"GET, /vaults/7E57C0DE-0000-4000-8000-000100001111/members",
				"PUT, /vaults/7E57C0DE-0000-4000-8000-000100001111/members",
				"PUT, /vaults/7E57C0DE-0000-4000-8000-000100001111/users/user1",
				"DELETE, /vaults/7E57C0DE-0000-4000-8000-000100001111/authority/user1",
				"GET, /vaults/7E57C0DE-0000-4000-8000-000100001111/users-requiring-access-grant",
				"GET, /vaults/7E57C0DE-0000-4000-8000-000100001111/access-token",
				"PUT, /vaults/7E57C0DE-0000-4000-8000-000100001111/archived"
		})
		void testGet(String method, String path) {
			when().request(method, path)
					.then().statusCode(401);
		}

	}

	@Nested
	@DisplayName("/vaults/all")
	class GetAllVaults {

		@Test
		@DisplayName("GET /vaults/all returns 403 as user")
		@TestSecurity(user = "User Name 1", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user1")
		})
		void testGetAllVaultsAsUser() {
			when().get("/vaults/all")
					.then().statusCode(403);
		}

		@Test
		@DisplayName("GET /vaults/all returns 200 as user")
		@TestSecurity(user = "User Name 1", roles = {"admin"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user1")
		})
		void testGetAllVaultsAsAdmin() {
			when().get("/vaults/all")
					.then().statusCode(200)
					.body("id", hasItems(equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100001111"), equalToIgnoringCase("7E57C0DE-0000-4000-8000-000100002222"), equalToIgnoringCase("7E57C0DE-0000-4000-8000-00010000AAAA")));
		}
	}

	@Nested
	@DisplayName("/vaults/some")
	class GetSomeVaults {

		@Nested
		@DisplayName("as admin")
		@TestSecurity(user = "User Name 1", roles = {"user", "admin"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user1")
		})
		class AsAdmin {

			@Test
			@DisplayName("GET /vaults/some?ids=7e57c0de-0000-4000-8000-000100001111&ids=7e57c0de-0000-4000-8000-000100002222")
			void testListSomeVaults() {
				given().param("ids", "7e57c0de-0000-4000-8000-000100001111", "7e57c0de-0000-4000-8000-000100002222")
						.when().get("/vaults/some")
						.then().statusCode(200)
						.body("id", Matchers.containsInAnyOrder(comparesEqualTo("7e57c0de-0000-4000-8000-000100001111"), comparesEqualTo("7e57c0de-0000-4000-8000-000100002222")));
			}

			@Test
			@DisplayName("GET /vaults/some?ids=7e57c0de-0000-4000-8000-BADBADBADBAD")
			void testListSomeVaultsNotExistingId() {
				given().param("ids", "7e57c0de-0000-4000-8000-BADBADBADBAD")
						.when().get("/vaults/some")
						.then().statusCode(200)
						.body("", hasSize(0));
			}

			@Test
			@DisplayName("GET /vaults/some")
			void testListSomeVaultsNoParams() {
				given().when().get("/vaults/some")
						.then().statusCode(200)
						.body("", hasSize(0));
			}
		}

		@Test
		@DisplayName("GET /vaults/some?ids=7e57c0de-0000-4000-8000-000100001111 returns 403 as user")
		@TestSecurity(user = "User Name 1", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user1")
		})
		void testListSomeVaultsAsUser() {
			given().param("ids", "7e57c0de-0000-4000-8000-000100001111")
					.when().get("/vaults/some")
					.then().statusCode(403);
		}
	}
}
