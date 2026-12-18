package org.cryptomator.hub.api;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.cryptomator.hub.keycloak.KeycloakAuthorityPuller;
import org.cryptomator.hub.keycloak.RealmRole;
import org.cryptomator.hub.license.HubLicenseEntitlements;
import org.cryptomator.hub.license.LicenseHolder;
import org.junit.jupiter.api.AfterAll;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.representations.idm.UserRepresentation;
import org.mockito.Mockito;

import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.when;
import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

@QuarkusTest
@DisplayName("Resource /users")
class UsersResourceIT {

	@Inject
	AgroalDataSource dataSource;

	@InjectMock
	LicenseHolder licenseHolder;

	@InjectMock
	KeycloakAuthorityPuller keycloakAuthorityPuller;

	@BeforeAll
	static void beforeAll() {
		RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();
	}

	private void seedOnboardingCompleted(String userId, boolean completed) throws SQLException {
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			s.execute("""
					UPDATE "user_details" SET "onboarding_completed" = %s WHERE "id" = '%s';
					""".formatted(completed, userId));
		}
	}

	@Nested
	@DisplayName("As user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	class AsAuthorzedUser1 {

		@BeforeEach
		void setup() {
			var entitlements = HubLicenseEntitlements.create().withSeats(5L);
			Mockito.doReturn(entitlements).when(licenseHolder).getEntitlements();
		}

		@Test
		@DisplayName("PUT /users/me returns 201")
		void testSyncMe() {
			when().put("/users/me")
					.then().statusCode(201);
		}

		@Test
		@DisplayName("GET /users/me returns 200")
		void testGetMe1() {
			when().get("/users/me")
					.then().statusCode(200)
					.body("id", is("user1"))
					.body("onboardingCompleted", is(false))
					.body("encryptionPublicKey.kty", is("EC"))
					.body("encryptionPublicKey.crv", is("P-384"))
					.body("encryptionPublicKey.alg", is("ECDH-ES+A256KW"))
					.body("encryptionPublicKey.x", is(TestKeys.ecdh(1).x()))
					.body("encryptionPublicKey.y", is(TestKeys.ecdh(1).y()))
					.body("signingPublicKey.alg", is("ES384"))
					.body("signingPublicKey.x", is(TestKeys.es384(2).x()))
					.body("publicKey", is(TestKeys.spki(1))) // deprecated, read by released apps
					.body("devices.flatten()", empty());
		}

		@Test
		@DisplayName("GET /users/me?withDevices=true returns 200")
		void testGetMe2() {
			when().get("/users/me?withDevices=true")
					.then().statusCode(200)
					.body("id", is("user1"))
					.body("devices.find { it.id == 'device1' }.lastAccessTime", equalTo("2020-02-20T20:20:24.242Z"))
					.body("devices.find { it.id == 'device1' }.lastIpAddress", equalTo("1.2.3.4"))
					.body("devices.find { it.id == 'device1' }.legacyDevice", equalTo(false))
					.body("devices.find { it.id == 'device3' }.lastAccessTime", nullValue())
					.body("devices.find { it.id == 'legacyDevice1' }", nullValue());
		}

		@Test
		@DisplayName("GET /users/me-with-legacy-devices-and-access returns 200")
		void testGetMe3() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "audit_event" (id, timestamp, type) VALUES (30000, '2020-02-20T20:20:24.242Z', 'VAULT_KEY_RETRIEVE');
						INSERT INTO "audit_event" (id, timestamp, type) VALUES (30001, '2020-02-20T20:20:24.242Z', 'VAULT_KEY_RETRIEVE');
						INSERT INTO "audit_event_vault_key_retrieve" (id, retrieved_by, vault_id, result, device_id, ip_address) VALUES (30000, 'user1', '7E57C0DE-0000-4000-8000-000100001111', 'SUCCESS', 'device1', '1.2.3.4');
						INSERT INTO "audit_event_vault_key_retrieve" (id, retrieved_by, vault_id, result, device_id, ip_address) VALUES (30001, 'user1', '7E57C0DE-0000-4000-8000-000100001111', 'SUCCESS', 'legacyDevice1', '1.2.3.4');
						""");
			}

			when().get("/users/me-with-legacy-devices-and-access")
					.then().statusCode(200)
					.body("id", is("user1"))
					.body("devices.find { it.id == 'legacyDevice1' }.lastAccessTime", equalTo("2020-02-20T20:20:24.242Z"))
					.body("devices.find { it.id == 'legacyDevice1' }.lastIpAddress", equalTo("1.2.3.4"))
					.body("devices.find { it.id == 'legacyDevice1' }.legacyDevice", equalTo(true));

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "audit_event" WHERE id=30000;
						DELETE FROM "audit_event" WHERE id=30001;
						""");
			}
		}

		@Test
		@DisplayName("POST /users/me/access-tokens returns 200")
		void testPostAccessTokens1() {
			var body = """
					{
						"7E57C0DE-0000-4000-8000-000100001111": "jwe.jwe.jwe.vault1.user1",
						"7E57C0DE-0000-4000-8000-BADBADBADBAD": "jwe.jwe.jwe.noSuchVault.token"
					},
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users/me/access-tokens")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("POST /users/me/access-tokens skips vaults the user has no access to")
		void testPostAccessTokensForInaccessibleVault() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "vault" ("id", "name", "description", "creation_time", "archived", "format")
						VALUES ('7E57C0DE-0000-4000-8000-00010000BBBB', 'Vault B', 'This is a testvault.', '2020-02-20 20:20:20', FALSE, 'VAULT_FORMAT_8');
						""");
			}

			var body = """
					{
						"7E57C0DE-0000-4000-8000-00010000BBBB": "jwe.jwe.jwe.vaultB.user1"
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users/me/access-tokens")
					.then().statusCode(200);

			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				var rs = s.executeQuery("""
						SELECT * FROM "access_token" WHERE "vault_id" = '7E57C0DE-0000-4000-8000-00010000BBBB';
						""");
				Assertions.assertFalse(rs.next());

				s.execute("""
						DELETE FROM "vault" WHERE "id" = '7E57C0DE-0000-4000-8000-00010000BBBB';
						""");
			}
		}

		@Test
		@DisplayName("POST /users/me/access-tokens returns 402 if license seats are exceeded")
		void testPostAccessTokensExceedingSeats() {
			var entitlements = HubLicenseEntitlements.create().withSeats(1L);
			Mockito.doReturn(entitlements).when(licenseHolder).getEntitlements();

			var body = """
					{
						"7E57C0DE-0000-4000-8000-000100001111": "jwe.jwe.jwe.vault1.user1"
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users/me/access-tokens")
					.then().statusCode(402);
		}

		@Test
		@DisplayName("POST /users/me/access-tokens returns 200 for empty list")
		void testPostAccessTokens2() {
			given().contentType(ContentType.JSON).body("{}")
					.when().post("/users/me/access-tokens")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("POST /users/me/access-tokens returns 400 for malformed body")
		void testPostAccessTokens3() {
			given().contentType(ContentType.JSON).body("")
					.when().post("/users/me/access-tokens")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("POST /users/me/access-tokens returns 400 for syntactically invalid token (not a JWE)")
		void testPostAccessTokens4() {
			var body = """
					{
						"7E57C0DE-0000-4000-8000-000100001111": "not-a-jwe"
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users/me/access-tokens")
					.then().statusCode(400);
		}

	}

	@Nested
	@DisplayName("As user2")
	@TestSecurity(user = "User Name 2", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class AsAuthorzedUser2 {

		@DisplayName("PUT /users/me/onboarding-completed returns 204 and stores the onboarding flag")
		@ParameterizedTest(name = "onboardingCompleted = {0}")
		@ValueSource(booleans = {true, false})
		void testSetMyOnboardingCompleted(boolean onboardingCompleted) throws SQLException {
			seedOnboardingCompleted("user2", !onboardingCompleted);

			given().contentType(ContentType.TEXT).body(String.valueOf(onboardingCompleted))
					.when().put("/users/me/onboarding-completed")
					.then().statusCode(204);

			when().get("/users/me")
					.then().statusCode(200)
					.body("onboardingCompleted", is(onboardingCompleted));
		}

		@DisplayName("PUT /users/me returns 201 and ignores the onboarding flag in the body")
		@ParameterizedTest(name = "stored onboardingCompleted = {0}")
		@ValueSource(booleans = {true, false})
		void testPutMeKeepsOnboardingFlag(boolean onboardingCompleted) throws SQLException {
			seedOnboardingCompleted("user2", onboardingCompleted);

			var body = """
					{
						"id": "user2",
						"name": "User Name 2",
						"email": "user2@example.com",
						"onboardingCompleted": %s
					}
					""".formatted(!onboardingCompleted);
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/me")
					.then().statusCode(201);

			when().get("/users/me")
					.then().statusCode(200)
					.body("onboardingCompleted", is(onboardingCompleted));
		}

		@Test
		@DisplayName("PUT /users/me returns 201 and stores keys given as JWKs")
		void testPutMeWithKeys() throws SQLException {
			// further members, as added by the Web Crypto API, are neither rejected nor stored; the same goes for the deprecated "publicKey", which clients may send back:
			var body = """
					{
						"id": "user2",
						"name": "User Name 2",
						"email": "user2@example.com",
						"publicKey": "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAE",
						"encryptionPublicKey": {"kty": "EC", "crv": "P-384", "x": "%s", "y": "%s", "alg": "ECDH-ES+A256KW", "ext": true, "key_ops": []},
						"signingPublicKey": {"kty": "EC", "crv": "P-384", "x": "%s", "y": "%s", "alg": "ES384"},
						"privateKeys": "a.b.c.d.e",
						"setupCode": "a.b.c.d.e"
					}
					""".formatted(TestKeys.ecdh(4).x(), TestKeys.ecdh(4).y(), TestKeys.es384(5).x(), TestKeys.es384(5).y());
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/me")
					.then().statusCode(201);

			when().get("/users/me")
					.then().statusCode(200)
					.body("encryptionPublicKey.x", is(TestKeys.ecdh(4).x()))
					.body("signingPublicKey.y", is(TestKeys.es384(5).y()));
			try (var c = dataSource.getConnection(); var s = c.createStatement(); var rs = s.executeQuery("""
					SELECT "encryption_publickey", "signing_publickey" FROM "user_details" WHERE "id" = 'user2'
					""")) {
				Assertions.assertTrue(rs.next());
				Assertions.assertEquals(TestKeys.ecdh(4).toJson(), rs.getString(1));
				Assertions.assertEquals(TestKeys.es384(5).toJson(), rs.getString(2));
			}
		}

		@DisplayName("PUT /users/me returns 400 for a key that is malformed or bound to another algorithm")
		@ParameterizedTest(name = "{0}")
		@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
				SubjectPublicKeyInfo    | "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEx2q3pSQNZIcHe00UGkG3fgXgWh2elFL/AYN1219i28xJjOAxzO1IveWrzyv0yM+OVuxJrC1tjQN/YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4"
				no algorithm            | {"kty": "EC", "crv": "P-384", "x": "x2q3pSQNZIcHe00UGkG3fgXgWh2elFL_AYN1219i28xJjOAxzO1IveWrzyv0yM-O", "y": "VuxJrC1tjQN_YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4"}
				point not on the curve  | {"kty": "EC", "crv": "P-384", "x": "x2q3pSQNZIcHe00UGkG3fgXgWh2elFL_AYN1219i28xJjOAxzO1IveWrzyv0yM-O", "y": "o9utizdwSYVGSaOvIsNIojchCJISyCGIGrjN-JF50Vp74T9EMCBqPuMTQv1s7gNJ", "alg": "ECDH-ES+A256KW"}
				signing key             | {"kty": "EC", "crv": "P-384", "x": "x2q3pSQNZIcHe00UGkG3fgXgWh2elFL_AYN1219i28xJjOAxzO1IveWrzyv0yM-O", "y": "VuxJrC1tjQN_YOduChboUbiw2cbcpqvD1iLQcqpRq7Nblz4FYtExe9kxdY2hSPt4", "alg": "ES384"}
				""")
		void testPutMeWithMalformedKey(String description, String key) {
			var body = """
					{
						"id": "user2",
						"name": "User Name 2",
						"email": "user2@example.com",
						"encryptionPublicKey": %s,
						"privateKeys": "a.b.c.d.e"
					}
					""".formatted(key);

			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/me")
					.then().statusCode(400);
		}

		@AfterAll
		void tearDown() throws SQLException {
			seedOnboardingCompleted("user2", false);
			try (var c = dataSource.getConnection(); var s = c.createStatement()) { // as defined in V9999__Test_Data.sql
				s.execute("""
						UPDATE "user_details" SET "encryption_publickey" = NULL, "signing_publickey" = NULL, "privatekeys" = NULL, "setupcode" = NULL WHERE "id" = 'user2';
						""");
			}
		}

	}

	@Nested
	@DisplayName("As unauthenticated user")
	class AsAnonymous {

		@DisplayName("401 Unauthorized")
		@ParameterizedTest(name = "{0} {1}")
		@CsvSource(value = {
				"GET, /users/me",
				"PUT, /users/me",
				"PUT, /users/me/onboarding-completed",
				"GET, /users"
		})
		void testGet(String method, String path) {
			when().request(method, path)
					.then().statusCode(401);
		}

	}

	@Nested
	@DisplayName("Test Web of Trust")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
	class WebOfTrust {

		private Instant testStart;

		@BeforeAll
		void setup() throws SQLException {
			testStart = Instant.now();
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "authority" ("id", "type", "name") VALUES ('user997', 'USER', 'User 997');
						INSERT INTO "authority" ("id", "type", "name") VALUES ('user998', 'USER', 'User 998');
						INSERT INTO "authority" ("id", "type", "name") VALUES ('user999', 'USER', 'User 999');
						INSERT INTO "user_details" ("id", "signing_publickey") VALUES ('user997', '%s');
						INSERT INTO "user_details" ("id", "signing_publickey") VALUES ('user998', '%s');
						INSERT INTO "user_details" ("id", "signing_publickey") VALUES ('user999', '%s');
						""".formatted(TestKeys.es384(4).toJson(), TestKeys.es384(5).toJson(), TestKeys.es384(6).toJson()));
			}
		}

		@Test
		@Order(1)
		@DisplayName("PUT /users/trusted/user998 as user 997")
		@TestSecurity(user = "User 997", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user997")
		})
		void test997Trusts998() {
			given().contentType(ContentType.TEXT).body("997 trusts 998")
					.when().put("/users/trusted/user998")
					.then().statusCode(204);
		}

		@Test
		@Order(1)
		@DisplayName("PUT /users/trusted/user999 as user 998")
		@TestSecurity(user = "User 998", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user998")
		})
		void test998Trusts999() {
			given().contentType(ContentType.TEXT).body("998 trusts 999")
					.when().put("/users/trusted/user999")
					.then().statusCode(204);
		}

		@Test
		@Order(1)
		@DisplayName("PUT /users/trusted/user997 as user 998")
		@TestSecurity(user = "User 998", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user998")
		})
		void test998Trusts997() {
			given().contentType(ContentType.TEXT).body("998 trusts 997")
					.when().put("/users/trusted/user997")
					.then().statusCode(204);
		}

		@Test
		@Order(2)
		@DisplayName("GET /users/trusted as user 997")
		@TestSecurity(user = "User 997", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user997")
		})
		void testGetTrustedBy997() {
			given().when().get("/users/trusted")
					.then().statusCode(200)
					.body("$", hasSize(2))
					.body("trustedUserId", hasItems("user998", "user999"))
					.body("find{it.trustedUserId==\"user998\"}.signatureChain", hasItems("997 trusts 998"))
					.body("find{it.trustedUserId==\"user999\"}.signatureChain", hasItems("997 trusts 998", "998 trusts 999"));
		}

		@Test
		@Order(2)
		@DisplayName("GET /users/trusted as user 998")
		@TestSecurity(user = "User 998", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user998")
		})
		void testGetTrustedBy998() {
			given().when().get("/users/trusted")
					.then().statusCode(200)
					.body("$", hasSize(2))
					.body("trustedUserId", hasItems("user997", "user999"))
					.body("find{it.trustedUserId==\"user997\"}.signatureChain", hasItems("998 trusts 997"))
					.body("find{it.trustedUserId==\"user999\"}.signatureChain", hasItems("998 trusts 999"));
		}

		@Test
		@Order(2)
		@DisplayName("GET /users/trusted as user 999")
		@TestSecurity(user = "User 999", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user999")
		})
		void testGetTrustedBy999() {
			given().when().get("/users/trusted")
					.then().statusCode(200)
					.body("$", hasSize(0));
		}

		@Test
		@Order(3)
		@DisplayName("GET /users/trusted/user998 as user 997")
		@TestSecurity(user = "User 997", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user997")
		})
		void test997Gets998() {
			given().when().get("/users/trusted/user998")
					.then().statusCode(200)
					.body("signatureChain", hasItems("997 trusts 998"));
		}

		@Test
		@Order(3)
		@DisplayName("GET /users/trusted/user999 as user 997")
		@TestSecurity(user = "User 997", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user997")
		})
		void test997Gets999() {
			given().when().get("/users/trusted/user999")
					.then().statusCode(200)
					.body("signatureChain", hasItems("997 trusts 998", "998 trusts 999"));
		}

		@Test
		@Order(3)
		@DisplayName("GET /users/trusted/user998 as user 999")
		@TestSecurity(user = "User 999", roles = {"user"})
		@OidcSecurity(claims = {
				@Claim(key = "sub", value = "user999")
		})
		void test999Gets998() {
			given().when().get("/users/trusted/user998")
					.then().statusCode(404);
		}

		@Test
		@Order(4)
		@TestSecurity(user = "Admin", roles = {"admin"})
		@DisplayName("As admin, GET /auditlog contains signature events")
		void testGetAuditLogEntries() {
			var entitlements = HubLicenseEntitlements.create().withAuditLogRetentionDays(7L);
			Mockito.doReturn(entitlements).when(licenseHolder).getEntitlements();
			Mockito.doReturn(false).when(licenseHolder).isExpired();

			given().param("startDate", DateTimeFormatter.ISO_INSTANT.format(testStart))
					.param("endDate", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
					.param("paginationId", 9999L)
					.when().get("/auditlog")
					.then().statusCode(200)
					.body("signature", contains("997 trusts 998", "998 trusts 999", "998 trusts 997"));
		}


		@AfterAll
		void tearDown() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "authority" WHERE "id" IN ('user997', 'user998', 'user999');
						""");
			}
		}

	}

	@Nested
	@DisplayName("User CRUD Operations")
	@TestSecurity(user = "Admin User", roles = {"admin"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "admin")
	})
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class UserCrudOperations {

		@BeforeEach
		void resetMocks() {
			Mockito.reset(keycloakAuthorityPuller);
		}

		@BeforeAll
		void setup() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "authority" ("id", "type", "name") VALUES ('newUserId123', 'USER', 'newuser');
						INSERT INTO "user_details" ("id") VALUES ('newUserId123');
						""");
			}
		}

		@AfterAll
		void tearDown() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "authority" WHERE "id" = 'newUserId123';
						""");
			}
		}

		@Test
		@DisplayName("GET /users returns 200")
		void testGetAll() {
			when().get("/users")
					.then().statusCode(200)
					.body("id", hasItems("user1", "user2"))
					.body("find { it.id == 'user1' }.onboardingCompleted", nullValue());
		}

		@Test
		@DisplayName("POST /users returns 201 when user created successfully")
		void testCreateUserSuccess() {
			var userRep = new UserRepresentation();
			userRep.setId("newUserId123");
			userRep.setUsername("newuser");
			userRep.setEmail("newuser@example.com");

			Mockito.when(keycloakAuthorityPuller.createUser(
					Mockito.eq("newuser"),
					Mockito.eq("newuser@example.com"),
					Mockito.eq("New"),
					Mockito.eq("User"),
					Mockito.eq("password123"),
					Mockito.isNull()
			)).thenReturn(userRep);

			var body = """
					{
						"name": "newuser",
						"email": "newuser@example.com",
						"firstName": "New",
						"lastName": "User",
						"password": "password123",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users")
					.then().statusCode(201);
		}

		@Test
		@DisplayName("POST /users assigns realm roles when provided")
		void testCreateUserWithRealmRolesSuccess() {
			var userRep = new UserRepresentation();
			userRep.setId("newUserId123");
			userRep.setUsername("newuser");
			userRep.setEmail("newuser@example.com");

			Mockito.when(keycloakAuthorityPuller.createUser(
					Mockito.eq("newuser"),
					Mockito.eq("newuser@example.com"),
					Mockito.eq("New"),
					Mockito.eq("User"),
					Mockito.eq("password123"),
					Mockito.isNull()
			)).thenReturn(userRep);

			var body = """
					{
						"name": "newuser",
						"email": "newuser@example.com",
						"firstName": "New",
						"lastName": "User",
						"password": "password123",
						"realmRoles": ["create-vaults"]
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users")
					.then().statusCode(201);

			Mockito.verify(keycloakAuthorityPuller).updateUserRoles("newUserId123", Set.of(RealmRole.CREATE_VAULTS));
		}

		@Test
		@DisplayName("POST /users returns 409 when user already exists")
		void testCreateUserConflict() {
			Mockito.when(keycloakAuthorityPuller.createUser(
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.any()
			)).thenThrow(new AlreadyExistsException());

			var body = """
					{
						"name": "existinguser",
						"email": "new@example.com",
						"firstName": "Test",
						"lastName": "User",
						"password": "password123",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users")
					.then().statusCode(409);
		}

		@Test
		@DisplayName("POST /users returns 500 when Keycloak user operation fails")
		void testCreateUserOperationFailed() {
			Mockito.when(keycloakAuthorityPuller.createUser(
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.anyString(),
					Mockito.any()
			)).thenThrow(new IllegalStateException());

			var body = """
					{
						"name": "newuser",
						"email": "new@example.com",
						"firstName": "Test",
						"lastName": "User",
						"password": "password123",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users")
					.then().statusCode(500);
		}

		@Test
		@DisplayName("POST /users returns 400 for invalid body")
		void testCreateUserInvalidBody() {
			var body = """
					{
						"username": "newuser"
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().post("/users")
					.then().statusCode(400);
		}

		@Test
		@DisplayName("GET /users/{id} returns 200 for existing user with device last access")
		void testGetUserSuccess() {
			when().get("/users/user1")
					.then().statusCode(200)
					.body("id", is("user1"))
					.body("onboardingCompleted", is(false))
					.body("devices.find { it.id == 'device1' }.lastAccessTime", equalTo("2020-02-20T20:20:24.242Z"))
					.body("devices.find { it.id == 'device1' }.lastIpAddress", equalTo("1.2.3.4"))
					.body("devices.find { it.id == 'device3' }.lastAccessTime", nullValue());
		}

		@Test
		@DisplayName("GET /users/{id} returns the onboarding flag for a completed user")
		void testGetUserOnboardingCompleted() throws SQLException {
			seedOnboardingCompleted("newUserId123", true);

			when().get("/users/newUserId123")
					.then().statusCode(200)
					.body("onboardingCompleted", is(true));
		}

		@Test
		@DisplayName("GET /users/{id} returns 404 for non-existing user")
		void testGetUserNotFound() {
			when().get("/users/nonexistent")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("GET /users/{id} returns realm roles fetched from Keycloak")
		void testGetUserReturnsRoles() {
			Mockito.when(keycloakAuthorityPuller.realmRolesOf("user1")).thenReturn(Set.of("user", "admin"));

			when().get("/users/user1")
					.then().statusCode(200)
					.body("realmRoles", containsInAnyOrder("user", "admin"));

			Mockito.verify(keycloakAuthorityPuller).realmRolesOf("user1");
		}

		@Test
		@DisplayName("PUT /users/{id} returns 200 when update successful")
		void testUpdateUserSuccess() {
			var userRep = new UserRepresentation();
			userRep.setId("user1");
			userRep.setEmail("email1");
			userRep.setUsername("User Name 1");
			userRep.setFirstName("Updated");
			userRep.setLastName("Name");

			Mockito.when(keycloakAuthorityPuller.updateUser(
					Mockito.eq("user1"),
					Mockito.isNull(),
					Mockito.eq("Updated"),
					Mockito.eq("Name"),
					Mockito.isNull(),
					Mockito.isNull()
			)).thenReturn(userRep);

			var body = """
					{
						"firstName": "Updated",
						"lastName": "Name",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/user1")
					.then().statusCode(200);
		}

		@Test
		@DisplayName("PUT /users/{id} returns 404 for non-existing user")
		void testUpdateUserNotFound() {
			Mockito.when(keycloakAuthorityPuller.updateUser(
					Mockito.eq("nonexistent"),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any()
			)).thenThrow(new NotFoundException());

			var body = """
					{
						"firstName": "Updated",
						"lastName": "Name",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/nonexistent")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("PUT /users/{id} returns 403 for federated user")
		void testUpdateUserForbidden() {
			Mockito.when(keycloakAuthorityPuller.updateUser(
					Mockito.eq("federatedUser"),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any()
			)).thenThrow(new ForbiddenException());

			var body = """
					{
						"firstName": "Updated",
						"lastName": "Name",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/federatedUser")
					.then().statusCode(403);
		}

		@Test
		@DisplayName("PUT /users/{id} returns 409 when email already exists")
		void testUpdateUserConflict() {
			Mockito.when(keycloakAuthorityPuller.updateUser(
					Mockito.eq("user1"),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any(),
					Mockito.any()
			)).thenThrow(new AlreadyExistsException());

			var body = """
					{
						"email": "existing@example.com",
						"realmRoles": []
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/user1")
					.then().statusCode(409);
		}

		@Test
		@DisplayName("PUT /users/{id} returns 409 when revoking own admin role")
		void testUpdateOwnAdminRoleConflict() {
			var body = """
					{
						"firstName": "Admin",
						"lastName": "User",
						"realmRoles": ["user"]
					}
					""";
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/admin")
					.then().statusCode(409);

			Mockito.verify(keycloakAuthorityPuller, Mockito.never()).updateUser(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
			Mockito.verify(keycloakAuthorityPuller, Mockito.never()).updateUserRoles(Mockito.anyString(), Mockito.any());
		}

		@Test
		@DisplayName("PUT /users/{id} passes the guard when updating own account while keeping admin role")
		void testUpdateOwnAccountKeepingAdminRole() {
			var userRep = new UserRepresentation();
			userRep.setId("admin");
			userRep.setUsername("Admin User");
			Mockito.doReturn(userRep).when(keycloakAuthorityPuller).updateUser(Mockito.eq("admin"), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());

			var body = """
					{
						"firstName": "Admin",
						"lastName": "User",
						"realmRoles": ["user", "admin"]
					}
					""";
			// the self-guard is not triggered (admin role retained); the request proceeds past it and only 404s
			// because there is no "admin" user in the test DB, proving the role update was actually attempted.
			given().contentType(ContentType.JSON).body(body)
					.when().put("/users/admin")
					.then().statusCode(404);

			Mockito.verify(keycloakAuthorityPuller).updateUserRoles("admin", Set.of(RealmRole.USER, RealmRole.ADMIN));
		}

		@Test
		@DisplayName("PUT /users/{id}/enabled returns 204 when disabled successfully")
		void testSetUserEnabledSuccess() {
			Mockito.doNothing().when(keycloakAuthorityPuller).setUserEnabled("user1", false);

			given().contentType(ContentType.TEXT).body("false")
					.when().put("/users/user1/enabled")
					.then().statusCode(204);

			Mockito.verify(keycloakAuthorityPuller).setUserEnabled("user1", false);
		}

		@Test
		@DisplayName("PUT /users/{id}/enabled returns 409 when disabling own account")
		void testDisableOwnAccountConflict() {
			given().contentType(ContentType.TEXT).body("false")
					.when().put("/users/admin/enabled")
					.then().statusCode(409);

			Mockito.verify(keycloakAuthorityPuller, Mockito.never()).setUserEnabled(Mockito.anyString(), Mockito.anyBoolean());
		}

		@Test
		@DisplayName("PUT /users/{id}/enabled returns 204 when enabling own account")
		void testEnableOwnAccountSuccess() {
			Mockito.doNothing().when(keycloakAuthorityPuller).setUserEnabled("admin", true);

			given().contentType(ContentType.TEXT).body("true")
					.when().put("/users/admin/enabled")
					.then().statusCode(204);

			Mockito.verify(keycloakAuthorityPuller).setUserEnabled("admin", true);
		}

		@Test
		@DisplayName("DELETE /users/{id} returns 204 when deleted successfully")
		void testDeleteUserSuccess() {
			Mockito.doNothing().when(keycloakAuthorityPuller).deleteUser("mockedUserId");

			when().delete("/users/mockedUserId")
					.then().statusCode(204);

			Mockito.verify(keycloakAuthorityPuller).deleteUser("mockedUserId");
		}

		@Test
		@DisplayName("DELETE /users/{id} returns 404 for non-existing user")
		void testDeleteUserNotFound() {
			Mockito.doThrow(new NotFoundException())
					.when(keycloakAuthorityPuller).deleteUser("nonexistent");

			when().delete("/users/nonexistent")
					.then().statusCode(404);
		}

		@Test
		@DisplayName("DELETE /users/{id} returns 403 for federated user")
		void testDeleteUserForbidden() {
			Mockito.doThrow(new ForbiddenException())
					.when(keycloakAuthorityPuller).deleteUser("federatedUser");

			when().delete("/users/federatedUser")
					.then().statusCode(403);
		}

		@Test
		@DisplayName("DELETE /users/{id} returns 409 when deleting own account")
		void testDeleteOwnAccountConflict() {
			when().delete("/users/admin")
					.then().statusCode(409);

			Mockito.verify(keycloakAuthorityPuller, Mockito.never()).deleteUser(Mockito.anyString());
		}

	}

}