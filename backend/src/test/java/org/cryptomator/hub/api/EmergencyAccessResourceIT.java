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
import org.mockito.Mockito;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.sql.SQLException;
import java.util.UUID;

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
					UPDATE "user_details" SET "ecdsa_publickey" = '%s' WHERE "id" = 'user1';
					UPDATE "user_details" SET "ecdsa_publickey" = '%s' WHERE "id" = 'user2';
					""".formatted(RecoveryApprovalVerifierTest.encodePublicKey(user1Key), RecoveryApprovalVerifierTest.encodePublicKey(user2Key)));
		}
	}

	@AfterEach
	void resetUserKeys() throws SQLException { // as defined in V9999__Test_Data.sql
		try (var c = dataSource.getConnection(); var s = c.createStatement()) {
			s.execute("""
					UPDATE "user_details" SET "ecdsa_publickey" = 'ecdsa_public1' WHERE "id" = 'user1';
					UPDATE "user_details" SET "ecdsa_publickey" = NULL WHERE "id" = 'user2';
					""");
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
		@DisplayName("DELETE /emergency-access/{processId}/complete returns 403")
		void testCompleteIsForbidden() {
			given().when().delete("/emergency-access/{processId}/complete", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(403);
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

		@Test
		@DisplayName("DELETE /emergency-access/{processId}/complete returns 204")
		@DBRollbackAfter
		void testComplete() {
			given().when().delete("/emergency-access/{processId}/complete", STARTED_RECOVERY_PROCESS_ID)
					.then().statusCode(204);
		}

	}
}
