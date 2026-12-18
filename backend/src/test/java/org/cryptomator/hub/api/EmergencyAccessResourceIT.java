package org.cryptomator.hub.api;

import io.agroal.api.AgroalDataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.cryptomator.hub.entities.EmergencyRecoveryProcess;
import org.cryptomator.hub.entities.VaultAccess;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.rollback.DBRollbackAfter;
import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.ArgumentMatchers.any;

@QuarkusTest
@DisplayName("Resource /emergency-access")
public class EmergencyAccessResourceIT {

	// user1 is a member of this vault's emergency access council (see V9999__Test_Data.sql); user2 is not.
	private static final UUID COUNCIL_VAULT_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000100001111");
	// user1 is NOT a member of this vault's emergency access council.
	private static final UUID OTHER_VAULT_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000100002222");
	// existing recovery process for COUNCIL_VAULT started by user1:
	private static final UUID STARTED_RECOVERY_PROCESS_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000200000001");
	private static final String DETAILS = """
			{"newOwnerIds": ["user2"], "newMemberIds": []}
			""";

	private static KeyPair user1Key;
	private static KeyPair user2Key;

	@InjectMock
	EventLogger eventLogger; // mocked so starting a process does not persist audit events

	@Inject
	EmergencyRecoveryProcess.Repository recoveryRepo;

	@Inject
	AgroalDataSource dataSource;

	@Inject
	@SuppressWarnings("unused") // needed for @DBRollbackAfter
	public Flyway flyway;

	@BeforeAll
	static void beforeAll() throws GeneralSecurityException {
		RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();
		user1Key = RecoveryApprovalVerifierTest.generateKeyPair();
		user2Key = RecoveryApprovalVerifierTest.generateKeyPair();
	}

	// approvals are verified against the users' ECDSA keys, so the users need real ones:
	@BeforeEach
	void setUserKeys() throws SQLException {
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			s.execute("""
					UPDATE "user_details" SET "signing_publickey" = '%s' WHERE "id" = 'user1';
					UPDATE "user_details" SET "signing_publickey" = '%s' WHERE "id" = 'user2';
					""".formatted(RecoveryApprovalVerifierTest.encodePublicKey(user1Key).toJson(), RecoveryApprovalVerifierTest.encodePublicKey(user2Key).toJson()));
		}
	}

	@AfterEach
	void resetUserKeys() throws SQLException { // as defined in V9999__Test_Data.sql
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			s.execute("""
					UPDATE "user_details" SET "signing_publickey" = '%s' WHERE "id" = 'user1';
					UPDATE "user_details" SET "signing_publickey" = NULL WHERE "id" = 'user2';
					""".formatted(TestKeys.es384(2).toJson()));
		}
	}

	// A CHANGE_PERMISSIONS process with the given members, none of which approved yet.
	private static EmergencyRecoveryProcess process(UUID processId, UUID vaultId, int requiredKeyShares, String... memberIds) {
		return RecoveryApprovalVerifierTest.process(processId, vaultId, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, requiredKeyShares, memberIds);
	}

	// Builds a valid RecoveryProcessDto payload in which {@code memberId} is the sole council member of the process and approved it using {@code memberKey}.
	private static String recoveryProcessBody(UUID processId, UUID vaultId, String memberId, KeyPair memberKey) {
		// matches the canonical share stored in emergency_key_shares for user1 (see V9999__Test_Data.sql):
		return recoveryProcessBody(processId, vaultId, memberId, 2, "jwe.jwe.jwe.emergency." + memberId, RecoveryApprovalVerifierTest.sign(process(processId, vaultId, 2, memberId), memberId, memberKey));
	}

	private static String recoveryProcessBody(UUID processId, UUID vaultId, String memberId, int requiredKeyShares, String unrecoveredKeyShare, @Nullable String signedProcessInfo) {
		return """
				{
					"id": "%s",
					"vaultId": "%s",
					"type": "CHANGE_PERMISSIONS",
					"details": %s,
					"requiredKeyShares": %d,
					"processPublicKey": "processPublicKey",
					"recoveredKeyShares": {
						"%s": %s
					}
				}
				""".formatted(processId, vaultId, DETAILS, requiredKeyShares, memberId, recoveredKeyShareBody(unrecoveredKeyShare, "jwe.jwe.jwe.recovered.share", signedProcessInfo));
	}

	// Builds a RecoveredKeyShareDto payload.
	private static String recoveredKeyShareBody(String unrecoveredKeyShare, @Nullable String recoveredKeyShare, @Nullable String signedProcessInfo) {
		return """
				{
					"processPrivateKey": "jwe.jwe.jwe.process.privatekey",
					"unrecoveredKeyShare": "%s",
					"recoveredKeyShare": %s,
					"signedProcessInfo": %s
				}
				""".formatted(unrecoveredKeyShare, quote(recoveredKeyShare), quote(signedProcessInfo));
	}

	private static String quote(@Nullable String value) {
		return value == null ? "null" : "\"" + value + "\"";
	}

	private boolean processExists(UUID processId) {
		return QuarkusTransaction.requiringNew().call(() -> recoveryRepo.findByIdOptional(processId).isPresent());
	}

	// the signed process info stored for the given member of the given process
	private @Nullable String storedApproval(UUID processId, String memberId) {
		return QuarkusTransaction.requiringNew().call(() -> recoveryRepo.findById(processId).getRecoveredKeyShares().get(memberId).getSignedProcessInfo());
	}

	@Nested
	@DisplayName("As non-council user2")
	@TestSecurity(user = "User Name 2", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user2")
	})
	class AsNonCouncilUser2 {

		@Test
		@DisplayName("PUT /emergency-access/{processId} self-enrolling into the council returns 403")
		void testSelfEnrollIsForbidden() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000002");

			// attacker submits a process listing their own (non-council) user id as recovery participant
			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user2", user2Key))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(403);

			// the process must not have been persisted, otherwise the attacker would gain bypassForEmergencyAccess
			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/recovered-key-shares returns 404 for a process the user is no member of")
		void testApproveIsNotFound() {
			var started = RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, null, 2, "user1");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(started, "user2", user2Key);

			given().contentType(ContentType.JSON).body(recoveredKeyShareBody("jwe.jwe.jwe.unrecovered.share", "jwe.jwe.jwe.recovered.share", signedProcessInfo))
					.when().post("/emergency-access/{processId}/recovered-key-shares", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(404);
		}

		@Test
		@DisplayName("GET /emergency-access/{vaultId} returns 403")
		void testFindByVaultIdIsForbidden() {
			given().when().get("/emergency-access/{vaultId}", COUNCIL_VAULT_ID)
					.then().statusCode(403);
		}

		@Test
		@DisplayName("DELETE /emergency-access/{processId}/abort returns 403")
		void testAbortIsForbidden() {
			given().when().delete("/emergency-access/{processId}/abort", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(403);
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-council-change returns 403 for a process the user is no member of")
		void testCompleteIsForbidden() {
			var started = RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, null, 2, "user1");
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(started, "user2", user2Key), "emergencyKeyShares", Map.of("user2", "jwe.jwe.jwe.emergency.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-council-change", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(403);

			assertThat(processExists(STARTED_RECOVERY_PROCESS_ID), is(true));
		}
	}

	@Nested
	@DisplayName("As council member user1")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	class AsCouncilMemberUser1 {

		@Test
		@DisplayName("PUT /emergency-access/{processId} for a vault the user is council of returns 204")
		@DBRollbackAfter
		void testCouncilMemberCanStartRecovery() throws SQLException {
			setUserKeys(); // again, as DBRollbackBeforeExtension also resets the database before tests annotated with @DBRollbackAfter
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");

			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user1", user1Key))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(204);

			assertThat(processExists(processId), is(true));
			Mockito.verify(eventLogger).logEmergencyAccessRecoveryApproved(Mockito.eq(processId), Mockito.eq("user1"), any());
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} without the starter's approval returns 204")
		@DBRollbackAfter
		void testStartRecoveryWithoutApproval() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");
			var body = """
					{
						"id": "%s", "vaultId": "%s", "type": "CHANGE_PERMISSIONS", "details": %s, "requiredKeyShares": 2, "processPublicKey": "processPublicKey",
						"recoveredKeyShares": {"user1": %s}
					}
					""".formatted(processId, COUNCIL_VAULT_ID, DETAILS, recoveredKeyShareBody("jwe.jwe.jwe.emergency.user1", null, null));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(204);

			assertThat(processExists(processId), is(true));
			Mockito.verify(eventLogger, Mockito.never()).logEmergencyAccessRecoveryApproved(any(), any(), any());
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} with an approval signed for a different process returns 400")
		void testStartRecoveryWithMismatchingApproval() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(process(processId, OTHER_VAULT_ID, 2, "user1"), "user1", user1Key);

			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user1", 2, "jwe.jwe.jwe.emergency.user1", signedProcessInfo))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(400);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} with a recovered key share lacking a signed process info returns 400")
		void testStartRecoveryWithUnsignedApproval() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");

			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user1", 2, "jwe.jwe.jwe.emergency.user1", null))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(400);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} with an approval of another council member returns 400")
		@DBRollbackAfter
		void testStartRecoveryWithApprovalOfOtherMember() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "emergency_key_shares" ("vault_id", "council_member_id", "emergency_key_share")
						VALUES ('7E57C0DE-0000-4000-8000-000100001111', 'user2', 'jwe.jwe.jwe.emergency.user2');
						""");
			}
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");
			var process = process(processId, COUNCIL_VAULT_ID, 2, "user1", "user2");
			// even a genuine approval of user2 must be submitted by user2:
			var body = """
					{
						"id": "%s", "vaultId": "%s", "type": "CHANGE_PERMISSIONS", "details": %s, "requiredKeyShares": 2, "processPublicKey": "processPublicKey",
						"recoveredKeyShares": {"user1": %s, "user2": %s}
					}
					""".formatted(processId, COUNCIL_VAULT_ID, DETAILS,
					recoveredKeyShareBody("jwe.jwe.jwe.emergency.user1", "jwe.jwe.jwe.recovered.share", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key)),
					recoveredKeyShareBody("jwe.jwe.jwe.emergency.user2", "jwe.jwe.jwe.recovered.share", RecoveryApprovalVerifierTest.sign(process, "user2", user2Key)));

			given().contentType(ContentType.JSON).body(body)
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(400);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} with a substituted unrecovered key share returns 400")
		void testSubstitutedKeyShareIsRejected() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000004");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(process(processId, COUNCIL_VAULT_ID, 2, "user1"), "user1", user1Key);

			// a malicious starter copies a ciphertext of their choosing (e.g. another vault's key share) into the process
			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user1", 2, "jwe.jwe.jwe.emergency.othervault.user1", signedProcessInfo))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(400);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} with mismatching requiredKeyShares returns 400")
		void testMismatchingRequiredKeySharesIsRejected() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000005");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(process(processId, COUNCIL_VAULT_ID, 3, "user1"), "user1", user1Key);

			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, COUNCIL_VAULT_ID, "user1", 3, "jwe.jwe.jwe.emergency.user1", signedProcessInfo))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(400);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("PUT /emergency-access/{processId} for a vault the user is NOT council of returns 403")
		void testCouncilMembershipIsVaultSpecific() {
			var processId = UUID.fromString("7E57C0DE-0000-4000-8000-000200000003");

			// user1 is council of COUNCIL_VAULT_ID but not of OTHER_VAULT_ID
			given().contentType(ContentType.JSON).body(recoveryProcessBody(processId, OTHER_VAULT_ID, "user1", user1Key))
					.when().put("/emergency-access/{processId}", processId)
					.then().statusCode(403);

			assertThat(processExists(processId), is(false));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/recovered-key-shares with a valid approval returns 204")
		@DBRollbackAfter
		void testApprove() throws SQLException {
			setUserKeys(); // again, as DBRollbackBeforeExtension also resets the database before tests annotated with @DBRollbackAfter
			var started = RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, null, 2, "user1");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(started, "user1", user1Key);

			given().contentType(ContentType.JSON).body(recoveredKeyShareBody("jwe.jwe.jwe.unrecovered.share", "jwe.jwe.jwe.recovered.share", signedProcessInfo))
					.when().post("/emergency-access/{processId}/recovered-key-shares", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(204);

			assertThat(storedApproval(STARTED_RECOVERY_PROCESS_ID, "user1"), is(signedProcessInfo));
			Mockito.verify(eventLogger).logEmergencyAccessRecoveryApproved(Mockito.eq(STARTED_RECOVERY_PROCESS_ID), Mockito.eq("user1"), any());
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/recovered-key-shares with an approval signed for a different process returns 400")
		void testApproveWithMismatchingApproval() {
			var otherProcess = RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, 2, "user1");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(otherProcess, "user1", user1Key);

			given().contentType(ContentType.JSON).body(recoveredKeyShareBody("jwe.jwe.jwe.unrecovered.share", "jwe.jwe.jwe.recovered.share", signedProcessInfo))
					.when().post("/emergency-access/{processId}/recovered-key-shares", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(400);

			assertThat(storedApproval(STARTED_RECOVERY_PROCESS_ID, "user1"), nullValue());
			Mockito.verify(eventLogger, Mockito.never()).logEmergencyAccessRecoveryApproved(any(), any(), any());
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/recovered-key-shares without a recovered key share returns 400")
		void testApproveWithoutRecoveredKeyShare() {
			var started = RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, null, 2, "user1");
			var signedProcessInfo = RecoveryApprovalVerifierTest.sign(started, "user1", user1Key);

			given().contentType(ContentType.JSON).body(recoveredKeyShareBody("jwe.jwe.jwe.unrecovered.share", null, signedProcessInfo))
					.when().post("/emergency-access/{processId}/recovered-key-shares", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(400);

			assertThat(storedApproval(STARTED_RECOVERY_PROCESS_ID, "user1"), nullValue());
		}

		@Test
		@DisplayName("GET /emergency-access/{vaultId} returns 200")
		void testFindByVaultId() {
			given().when().get("/emergency-access/{vaultId}", COUNCIL_VAULT_ID)
					.then().statusCode(200);
		}

		@Test
		@DisplayName("DELETE /emergency-access/{processId}/abort returns 204")
		@DBRollbackAfter
		void testAbort() {
			given().when().delete("/emergency-access/{processId}/abort", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(204);
		}

	}

	@Nested
	@DisplayName("As member user1 of a process that user2 is a member of, too")
	@TestSecurity(user = "User Name 1", roles = {"user"})
	@OidcSecurity(claims = {
			@Claim(key = "sub", value = "user1")
	})
	class CompleteAsUser1 {

		private static final UUID PERMISSION_CHANGE_PROCESS_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000200000010");
		// user1 stays a member via group1:
		private static final String PERMISSION_CHANGE_DETAILS = """
				{"newOwnerIds": ["user2"], "newMemberIds": ["group1"]}
				""";
		private static final String COUNCIL_CHANGE_DETAILS = """
				{"newCouncilMemberIds": ["user1", "user2"], "newRequiredKeyShares": 3}
				""";
		private static final UUID UVF_VAULT_ID = UUID.fromString("7E57C0DE-0000-4000-8000-00010000DDDD");
		private static final String UVF_METADATA_FILE = "{\"protected\":\"current\"}";

		private static EmergencyRecoveryProcess permissionChangeProcess(UUID vaultId) {
			return RecoveryApprovalVerifierTest.process(PERMISSION_CHANGE_PROCESS_ID, vaultId, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, PERMISSION_CHANGE_DETAILS, 2, "user1", "user2");
		}

		private static EmergencyRecoveryProcess councilChangeProcess() {
			return RecoveryApprovalVerifierTest.process(STARTED_RECOVERY_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, COUNCIL_CHANGE_DETAILS, 2, "user1", "user2");
		}

		/**
		 * Stores a process that user1 did not approve yet. To be called by the test itself, as DBRollbackBeforeExtension resets the database before tests annotated with @DBRollbackAfter.
		 *
		 * @param process                the process, either a new one or the one from V9999__Test_Data.sql
		 * @param user2SignedProcessInfo the approval of user2, if any
		 */
		private void store(EmergencyRecoveryProcess process, @Nullable String user2SignedProcessInfo) throws SQLException {
			setUserKeys();
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						DELETE FROM "emergency_recovery_processes" WHERE "id" = '%1$s';
						INSERT INTO "emergency_recovery_processes" ("id", "vault_id", "type", "details", "required_key_shares", "process_public_key")
						VALUES ('%1$s', '%2$s', '%3$s', '%4$s', 2, 'processPublicKey');
						INSERT INTO "recovered_emergency_key_shares" ("recovery_process_id", "council_member_id", "process_private_key", "unrecovered_key_share", "recovered_key_share", "signed_process_info")
						VALUES
							('%1$s', 'user1', 'jwe.jwe.jwe.process.privatekey', 'jwe.jwe.jwe.unrecovered.share1', NULL, NULL),
							('%1$s', 'user2', 'jwe.jwe.jwe.process.privatekey', 'jwe.jwe.jwe.unrecovered.share2', %5$s, %6$s);
						""".formatted(process.getId(), process.getVaultId(), process.getType(), process.getDetails(),
						user2SignedProcessInfo == null ? "NULL" : "'jwe.jwe.jwe.recovered.share2'", user2SignedProcessInfo == null ? "NULL" : "'" + user2SignedProcessInfo + "'"));
			}
		}

		private void storeUvfVault() throws SQLException {
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				s.execute("""
						INSERT INTO "vault" ("id", "name", "description", "creation_time", "archived", "format", "uvf_metadata_file")
						VALUES ('%1$s', 'Vault D', 'This is a UVF testvault.', '2020-02-20 20:20:20', FALSE, 'UVF', '%2$s');
						INSERT INTO "vault_access" ("vault_id", "authority_id", "role")
						VALUES ('%1$s', 'user1', 'OWNER'), ('%1$s', 'user2', 'MEMBER');
						INSERT INTO "access_token" ("user_id", "vault_id", "vault_masterkey")
						VALUES ('user1', '%1$s', 'jwe.jwe.jwe.vaultD.user1'), ('user2', '%1$s', 'jwe.jwe.jwe.vaultD.user2');
						""".formatted(UVF_VAULT_ID, UVF_METADATA_FILE));
			}
		}

		private static String digest(String file) throws NoSuchAlgorithmException {
			var digest = MessageDigest.getInstance("SHA-256").digest(file.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
		}

		// direct members, access tokens, vault.uvf file and emergency access council of a vault
		private Map<String, String> storedState(UUID vaultId) throws SQLException {
			var result = new TreeMap<String, String>();
			try (var c = dataSource.getConnection(); var s = c.createStatement()) {
				try (var rs = s.executeQuery("SELECT \"authority_id\", \"role\" FROM \"vault_access\" WHERE \"vault_id\" = '%s'".formatted(vaultId))) {
					while (rs.next()) {
						result.put("member " + rs.getString(1), rs.getString(2));
					}
				}
				try (var rs = s.executeQuery("SELECT \"user_id\", \"vault_masterkey\" FROM \"access_token\" WHERE \"vault_id\" = '%s'".formatted(vaultId))) {
					while (rs.next()) {
						result.put("token " + rs.getString(1), rs.getString(2));
					}
				}
				try (var rs = s.executeQuery("SELECT \"council_member_id\", \"emergency_key_share\" FROM \"emergency_key_shares\" WHERE \"vault_id\" = '%s'".formatted(vaultId))) {
					while (rs.next()) {
						result.put("key share " + rs.getString(1), rs.getString(2));
					}
				}
				try (var rs = s.executeQuery("SELECT \"uvf_metadata_file\", \"required_emergency_key_shares\" FROM \"vault\" WHERE \"id\" = '%s'".formatted(vaultId))) {
					rs.next();
					result.put("vault.uvf", String.valueOf(rs.getString(1)));
					result.put("required key shares", rs.getString(2));
				}
			}
			return result;
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 204, applying the approved members and storing the access tokens")
		@DBRollbackAfter
		void testCompletePermissionChange() throws SQLException {
			var process = permissionChangeProcess(COUNCIL_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user1", "jwe.jwe.jwe.vault1.new1", "user2", "jwe.jwe.jwe.vault1.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(204);

			assertThat(storedState(COUNCIL_VAULT_ID), is(Map.of(
					"member user2", "OWNER", "member group1", "MEMBER",
					"token user1", "jwe.jwe.jwe.vault1.new1", "token user2", "jwe.jwe.jwe.vault1.new2",
					"key share user1", "jwe.jwe.jwe.emergency.user1", "required key shares", "2", "vault.uvf", "null")));
			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(false));
			Mockito.verify(eventLogger).logVaultMemberRemoved("user1", COUNCIL_VAULT_ID, "user1");
			Mockito.verify(eventLogger).logVaultMemberUpdated("user1", COUNCIL_VAULT_ID, "user2", VaultAccess.Role.OWNER);
			Mockito.verify(eventLogger).logVaultMemberAdded("user1", COUNCIL_VAULT_ID, "group1", VaultAccess.Role.MEMBER);
			Mockito.verify(eventLogger).logEmergencyAccessRecoveryCompleted(Mockito.eq(PERMISSION_CHANGE_PROCESS_ID), Mockito.eq("user1"), any());
		}

		@ParameterizedTest(name = "{0}")
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 403 and changes nothing, if the process lacks approvals")
		@ValueSource(strings = {"not approved by user2", "approval of user2 forged by user1"})
		@DBRollbackAfter
		void testCompletePermissionChangeBelowThreshold(String scenario) throws SQLException {
			var process = permissionChangeProcess(COUNCIL_VAULT_ID);
			store(process, scenario.contains("forged") ? RecoveryApprovalVerifierTest.sign(process, "user2", user1Key) : null);
			var before = storedState(COUNCIL_VAULT_ID);
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user1", "jwe.jwe.jwe.vault1.new1", "user2", "jwe.jwe.jwe.vault1.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(403);

			assertThat(storedState(COUNCIL_VAULT_ID), is(before));
			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
			Mockito.verify(eventLogger, Mockito.never()).logEmergencyAccessRecoveryCompleted(any(), any(), any());
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 409 and changes nothing, if an access token is meant for a user without access under the new permissions")
		@DBRollbackAfter
		void testCompletePermissionChangeWithTokenForNonMember() throws SQLException {
			var process = RecoveryApprovalVerifierTest.process(PERMISSION_CHANGE_PROCESS_ID, COUNCIL_VAULT_ID, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, 2, "user1", "user2"); // user2 becomes the sole member
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var before = storedState(COUNCIL_VAULT_ID);
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user1", "jwe.jwe.jwe.vault1.new1", "user2", "jwe.jwe.jwe.vault1.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(409);

			assertThat(storedState(COUNCIL_VAULT_ID), is(before));
			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 400 for UVF metadata given for a Vault Format 8 vault")
		@DBRollbackAfter
		void testCompletePermissionChangeWithUnexpectedUvfMetadata() throws Exception {
			var process = permissionChangeProcess(COUNCIL_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user2", "jwe.jwe.jwe.vault1.new2"),
					"uvfMetadata", Map.of("previousUvfMetadataFileDigest", digest(UVF_METADATA_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(400);

			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 204 for a UVF vault, also replacing vault.uvf and all access tokens")
		@DBRollbackAfter
		void testCompletePermissionChangeOfUvfVault() throws Exception {
			storeUvfVault();
			var process = permissionChangeProcess(UVF_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user2", "jwe.jwe.jwe.vaultD.new2"),
					"uvfMetadata", Map.of("previousUvfMetadataFileDigest", digest(UVF_METADATA_FILE), "uvfMetadataFile", "{\"protected\":\"new\"}"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(204);

			// user1 still has access via group1, but the token for the previous key material is gone:
			assertThat(storedState(UVF_VAULT_ID), is(Map.of(
					"member user2", "OWNER", "member group1", "MEMBER",
					"token user2", "jwe.jwe.jwe.vaultD.new2",
					"required key shares", "0", "vault.uvf", "{\"protected\":\"new\"}")));
			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(false));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 409 and changes nothing, if vault.uvf has been changed in the meantime")
		@DBRollbackAfter
		void testCompletePermissionChangeOfUvfVaultStale() throws Exception {
			storeUvfVault();
			var process = permissionChangeProcess(UVF_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var before = storedState(UVF_VAULT_ID);
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user2", "jwe.jwe.jwe.vaultD.new2"),
					"uvfMetadata", Map.of("previousUvfMetadataFileDigest", digest("{\"protected\":\"outdated\"}"), "uvfMetadataFile", "{\"protected\":\"new\"}"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(409);

			assertThat(storedState(UVF_VAULT_ID), is(before));
			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
			Mockito.verify(eventLogger, Mockito.never()).logEmergencyAccessRecoveryCompleted(any(), any(), any());
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-permission-change returns 400 for a UVF vault without UVF metadata")
		@DBRollbackAfter
		void testCompletePermissionChangeOfUvfVaultWithoutUvfMetadata() throws SQLException {
			storeUvfVault();
			var process = permissionChangeProcess(UVF_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "accessTokens", Map.of("user2", "jwe.jwe.jwe.vaultD.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-permission-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(400);

			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-council-change returns 400 for a process changing permissions")
		@DBRollbackAfter
		void testCompleteWrongType() throws SQLException {
			var process = permissionChangeProcess(COUNCIL_VAULT_ID);
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "emergencyKeyShares", Map.of("user1", "jwe.jwe.jwe.emergency.new1"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-council-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(400);

			assertThat(processExists(PERMISSION_CHANGE_PROCESS_ID), is(true));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-council-change returns 204, storing the key shares and applying the approved number of required key shares")
		@DBRollbackAfter
		void testCompleteCouncilChange() throws SQLException {
			var process = councilChangeProcess();
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "emergencyKeyShares", Map.of("user1", "jwe.jwe.jwe.emergency.new1", "user2", "jwe.jwe.jwe.emergency.new2"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-council-change", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(204);

			assertThat(storedState(COUNCIL_VAULT_ID), is(Map.of(
					"member user1", "OWNER", "member user2", "MEMBER",
					"token user1", "jwe.jwe.jwe.vault1.user1", "token user2", "jwe.jwe.jwe.vault1.user2",
					"key share user1", "jwe.jwe.jwe.emergency.new1", "key share user2", "jwe.jwe.jwe.emergency.new2", "required key shares", "3", "vault.uvf", "null")));
			assertThat(processExists(STARTED_RECOVERY_PROCESS_ID), is(false));
			Mockito.verify(eventLogger).logEmergencyAccessSetup(Mockito.eq(COUNCIL_VAULT_ID), Mockito.eq("user1"), Mockito.contains("\"requiredEmergencyKeyShares\": 3"), any());
			Mockito.verify(eventLogger).logEmergencyAccessRecoveryCompleted(Mockito.eq(STARTED_RECOVERY_PROCESS_ID), Mockito.eq("user1"), any());
		}

		@ParameterizedTest(name = "key shares for {0}")
		@DisplayName("POST /emergency-access/{processId}/complete-council-change returns 409 and changes nothing, if the key shares are not meant for exactly the approved council")
		@ValueSource(strings = {"user1", "user1,user2,user999"})
		@DBRollbackAfter
		void testCompleteCouncilChangeForOtherCouncil(String councilMemberIds) throws SQLException {
			var process = councilChangeProcess();
			store(process, RecoveryApprovalVerifierTest.sign(process, "user2", user2Key));
			var before = storedState(COUNCIL_VAULT_ID);
			var keyShares = Arrays.stream(councilMemberIds.split(",")).collect(Collectors.toMap(id -> id, id -> "jwe.jwe.jwe.emergency.new"));
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "emergencyKeyShares", keyShares);

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-council-change", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(409);

			assertThat(storedState(COUNCIL_VAULT_ID), is(before));
			assertThat(processExists(STARTED_RECOVERY_PROCESS_ID), is(true));
		}

		@Test
		@DisplayName("POST /emergency-access/{processId}/complete-council-change returns 404 for an unknown process")
		void testCompleteUnknownProcess() {
			var process = councilChangeProcess();
			var body = Map.of("signedProcessInfo", RecoveryApprovalVerifierTest.sign(process, "user1", user1Key), "emergencyKeyShares", Map.of("user1", "jwe.jwe.jwe.emergency.new1"));

			given().contentType(ContentType.JSON).body(body)
					.when().post("/emergency-access/{processId}/complete-council-change", PERMISSION_CHANGE_PROCESS_ID)
					.then().statusCode(404);
		}

	}
}
