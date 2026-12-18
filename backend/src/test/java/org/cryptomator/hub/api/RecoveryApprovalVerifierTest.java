package org.cryptomator.hub.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.ForbiddenException;
import org.cryptomator.hub.entities.EmergencyRecoveryProcess;
import org.cryptomator.hub.entities.PublicJwk;
import org.cryptomator.hub.entities.RecoveredEmergencyKeyShares;
import org.cryptomator.hub.entities.User;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

class RecoveryApprovalVerifierTest {

	private static final UUID PROCESS_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000200000042");
	private static final UUID VAULT_ID = UUID.fromString("7E57C0DE-0000-4000-8000-000100001111");
	private static final String DETAILS = """
			{"newOwnerIds": ["user2"], "newMemberIds": ["group1", "user1"]}
			""";

	private static KeyPair user1Key;
	private static KeyPair user2Key;
	private static KeyPair user3Key;

	private final User.Repository userRepo = Mockito.mock(User.Repository.class);
	private final RecoveryApprovalVerifier verifier = new RecoveryApprovalVerifier(userRepo, new ObjectMapper());
	private EmergencyRecoveryProcess process;

	@BeforeAll
	static void generateKeys() throws GeneralSecurityException {
		user1Key = generateKeyPair();
		user2Key = generateKeyPair();
		user3Key = generateKeyPair();
	}

	@BeforeEach
	void setup() {
		process = process(PROCESS_ID, VAULT_ID, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, 2, "user1", "user2", "user3");
		registerUser("user1", encodePublicKey(user1Key));
		registerUser("user2", encodePublicKey(user2Key));
		registerUser("user3", encodePublicKey(user3Key));
	}

	private void registerUser(String id, @Nullable PublicJwk signingKey) {
		var user = new User();
		user.setId(id);
		user.setSigningPublicKey(signingKey);
		Mockito.doReturn(user).when(userRepo).findById(id);
	}

	static KeyPair generateKeyPair() throws GeneralSecurityException {
		var generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp384r1"));
		return generator.generateKeyPair();
	}

	// as stored for users: a JWK bound to ES384
	static PublicJwk encodePublicKey(KeyPair keyPair) {
		var point = ((ECPublicKey) keyPair.getPublic()).getW();
		return new PublicJwk("EC", "ES384", "P-384", encodeCoordinate(point.getAffineX()), encodeCoordinate(point.getAffineY()));
	}

	private static String encodeCoordinate(BigInteger coordinate) {
		var bytes = coordinate.toByteArray(); // two's complement: may be shorter than 48 bytes or carry a leading zero byte
		var len = Math.min(bytes.length, 48);
		var padded = new byte[48];
		System.arraycopy(bytes, bytes.length - len, padded, 48 - len, len);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(padded);
	}

	// a process whose members did not approve yet
	static EmergencyRecoveryProcess process(UUID id, UUID vaultId, EmergencyRecoveryProcess.Type type, @Nullable String details, int requiredKeyShares, String... memberIds) {
		var process = new EmergencyRecoveryProcess();
		process.setId(id);
		process.setVaultId(vaultId);
		process.setType(type);
		process.setDetails(details);
		process.setRequiredKeyShares(requiredKeyShares);
		process.setProcessPublicKey("processPublicKey");
		var keyShares = new HashMap<String, RecoveredEmergencyKeyShares>();
		for (var memberId : memberIds) {
			var keyShare = new RecoveredEmergencyKeyShares();
			keyShare.setId(new RecoveredEmergencyKeyShares.Id(memberId, id));
			keyShares.put(memberId, keyShare);
		}
		process.setRecoveredKeyShares(keyShares);
		return process;
	}

	/**
	 * Signs the info of a recovery process the way the frontend does.
	 *
	 * @param process  the process to approve
	 * @param signerId the approving council member
	 * @param key      the key to sign with
	 * @return the signed process info
	 */
	static String sign(EmergencyRecoveryProcess process, String signerId, KeyPair key) {
		return sign(key, signerId, process.getId().toString(), process.getType().name(), process.getDetails(), process.getVaultId().toString(), process.getProcessPublicKey(), process.getRequiredKeyShares());
	}

	private static String sign(KeyPair key, String iss, String sub, String type, @Nullable String details, String vaultId, String processPublicKey, int requiredKeyShares) {
		var payload = """
				{"iss": "%s", "sub": "%s", "iat": 1764547200, "type": "%s", "details": %s, "vaultId": "%s", "processPublicKey": "%s", "requiredKeyShares": %d}
				""".formatted(iss, sub, type, details, vaultId, processPublicKey, requiredKeyShares);
		return JWT.create().withHeader(Map.of("typ", "JWT", "b64", true)).withPayload(payload).sign(Algorithm.ECDSA384((ECPublicKey) key.getPublic(), (ECPrivateKey) key.getPrivate()));
	}

	private void approve(String memberId, String signedProcessInfo) {
		process.getRecoveredKeyShares().get(memberId).setSignedProcessInfo(signedProcessInfo);
	}

	@Nested
	@DisplayName("isValidApproval()")
	class IsValidApproval {

		@Test
		@DisplayName("accepts a process info signed by the given user")
		void testValid() {
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertTrue(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("accepts a process info signed by the frontend")
		void testSignedByFrontend() {
			// created with JWT.build() of the frontend, using a key generated with the Web Crypto API:
			var signedProcessInfo = "eyJhbGciOiJFUzM4NCIsInR5cCI6IkpXVCIsImI2NCI6dHJ1ZX0."
					+ "eyJpc3MiOiJ1c2VyMSIsInN1YiI6IjdlNTdjMGRlLTAwMDAtNDAwMC04MDAwLTAwMDIwMDAwMDA0MiIsImlhdCI6MTc2NDU0NzIwMCwidHlwZSI6IkNIQU5HRV9QRVJNSVNTSU9OUyIsImRldGFpbHMiOnsibmV3T3duZXJJZHMiOlsidXNlcjIiXSwibmV3TWVtYmVySWRzIjpbImdyb3VwMSIsInVzZXIxIl19LCJ2YXVsdElkIjoiN2U1N2MwZGUtMDAwMC00MDAwLTgwMDAtMDAwMTAwMDAxMTExIiwicHJvY2Vzc1B1YmxpY0tleSI6InByb2Nlc3NQdWJsaWNLZXkiLCJyZXF1aXJlZEtleVNoYXJlcyI6Mn0."
					+ "rrowhURhemjT34AiTK8DcdKz_OOUI-G7kj90yDM8D5TxA-15tgNEi1fR4-z4aHfwhfFWYfXdaNw4huBMIFExmNcWGQUE41d7Fz2WpieuEq-1VtdKBMD2q3hD8W5n_fTj";
			registerUser("user1", new PublicJwk("EC", "ES384", "P-384", "a4uf_zFlzmJ7eYU6GtBYqrH_aL3hpRvmmLSxhZ9JLvWmwbpVoSGIeHY7Zc-_m3jd", "EI3T4qYu-lY_-if8tkA6qmx3t7ZV8EdHZscP5oLwFVr6EvyMCM_3M1uXm5PYntjg"));

			Assertions.assertTrue(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("accepts a process info without details for a process without details")
		void testNoDetails() {
			process.setDetails(null);
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertTrue(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects a missing process info")
		void testMissing() {
			Assertions.assertFalse(verifier.isValidApproval(process, "user1", null));
		}

		@Test
		@DisplayName("rejects a process info signed with another user's key")
		void testWrongKey() {
			var signedProcessInfo = sign(process, "user1", user2Key);

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects another user's process info")
		void testWrongIssuer() {
			var signedProcessInfo = sign(process, "user2", user2Key);

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects a process info with a tampered payload")
		void testTampered() {
			var parts = sign(process, "user1", user1Key).split("\\.");
			var tamperedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(new String(Base64.getUrlDecoder().decode(parts[1])).replace("user2", "user3").getBytes());

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", parts[0] + "." + tamperedPayload + "." + parts[2]));
		}

		@ParameterizedTest(name = "{0}")
		@DisplayName("rejects a process info of a different process")
		@CsvSource(delimiter = '|', nullValues = "null", value = {
				"other process ID      | 7E57C0DE-0000-4000-8000-000200000043 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 2",
				"other type            | 7E57C0DE-0000-4000-8000-000200000042 | COUNCIL_CHANGE     | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 2",
				"other owners          | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user3\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 2",
				"other member order    | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"user1\", \"group1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 2",
				"no details            | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | null                                                                 | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 2",
				"other vault           | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100002222 | processPublicKey | 2",
				"other process key     | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | otherPublicKey   | 2",
				"other required shares | 7E57C0DE-0000-4000-8000-000200000042 | CHANGE_PERMISSIONS | {\"newOwnerIds\": [\"user2\"], \"newMemberIds\": [\"group1\", \"user1\"]} | 7E57C0DE-0000-4000-8000-000100001111 | processPublicKey | 1",
		})
		void testOtherProcess(String scenario, String processId, String type, @Nullable String details, String vaultId, String processPublicKey, int requiredKeyShares) {
			var signedProcessInfo = sign(user1Key, "user1", processId, type, details, vaultId, processPublicKey, requiredKeyShares);

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("accepts a process info stating the same details in a different notation")
		void testEquivalentDetails() {
			var signedProcessInfo = sign(user1Key, "user1", PROCESS_ID.toString().toLowerCase(), "CHANGE_PERMISSIONS", "{\"newMemberIds\":[\"group1\",\"user1\"],\"newOwnerIds\":[\"user2\"]}", VAULT_ID.toString().toLowerCase(), "processPublicKey", 2);

			Assertions.assertTrue(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects a process info of an unknown user")
		void testUnknownUser() {
			var signedProcessInfo = sign(process, "user4", user1Key);

			Assertions.assertFalse(verifier.isValidApproval(process, "user4", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects a process info of a user without signing key")
		void testUserWithoutKey() {
			var signedProcessInfo = sign(process, "user1", user1Key);
			registerUser("user1", null);

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects a process info of a user whose signing key is bound to another algorithm")
		void testUserWithOtherAlg() {
			var signedProcessInfo = sign(process, "user1", user1Key);
			var key = encodePublicKey(user1Key);
			registerUser("user1", new PublicJwk(key.kty(), PublicJwk.ECDH_ES_A256KW, key.crv(), key.x(), key.y()));

			Assertions.assertFalse(verifier.isValidApproval(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("rejects malformed input")
		void testMalformed() {
			Assertions.assertFalse(verifier.isValidApproval(process, "user1", "not.a.jwt"));
		}

	}

	@Nested
	@DisplayName("requireApprovalThreshold()")
	class RequireApprovalThreshold {

		@Test
		@DisplayName("passes if the current user and enough further members approved")
		void testThresholdMet() {
			approve("user2", sign(process, "user2", user2Key));
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertDoesNotThrow(() -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("fails if only the current user approved")
		void testThresholdNotMet() {
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("counts the current user only once, even if an approval is already stored")
		void testCurrentUserCountedOnce() {
			var signedProcessInfo = sign(process, "user1", user1Key);
			approve("user1", signedProcessInfo);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("does not count invalid approvals of further members")
		void testInvalidFurtherApproval() {
			approve("user2", sign(process, "user2", user1Key)); // forged by user1
			approve("user3", sign(process, "user1", user1Key)); // user1's approval copied to user3
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("fails if the current user's approval is invalid, even if enough further members approved")
		void testInvalidOwnApproval() {
			approve("user2", sign(process, "user2", user2Key));
			approve("user3", sign(process, "user3", user3Key));
			var copiedProcessInfo = sign(process, "user2", user2Key);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", copiedProcessInfo));
		}

		@Test
		@DisplayName("fails if the current user is not a member of the process")
		void testNotAMember() {
			process = process(PROCESS_ID, VAULT_ID, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, 2, "user2", "user3");
			approve("user2", sign(process, "user2", user2Key));
			approve("user3", sign(process, "user3", user3Key));
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

		@Test
		@DisplayName("requires as many approvals as the process states")
		void testHigherThreshold() {
			process = process(PROCESS_ID, VAULT_ID, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, DETAILS, 3, "user1", "user2", "user3");
			approve("user2", sign(process, "user2", user2Key));
			var signedProcessInfo = sign(process, "user1", user1Key);

			Assertions.assertThrows(ForbiddenException.class, () -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));

			approve("user3", sign(process, "user3", user3Key));
			Assertions.assertDoesNotThrow(() -> verifier.requireApprovalThreshold(process, "user1", signedProcessInfo));
		}

	}

}
