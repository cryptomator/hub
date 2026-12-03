package org.cryptomator.hub.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import org.cryptomator.hub.entities.EmergencyRecoveryProcess;
import org.cryptomator.hub.entities.User;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.ECPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Verifies the approvals of an emergency access recovery process, i.e. the process infos signed by the members of the emergency access council.
 */
@ApplicationScoped
public class RecoveryApprovalVerifier {

	private final User.Repository userRepo;
	private final ObjectMapper objectMapper;

	@Inject
	RecoveryApprovalVerifier(User.Repository userRepo, ObjectMapper objectMapper) {
		this.userRepo = userRepo;
		this.objectMapper = objectMapper;
	}

	/**
	 * Checks whether a signed process info is a valid approval of the given recovery process by the given user.
	 *
	 * @param process           the recovery process
	 * @param signerId          ID of the user who is supposed to have signed the process info
	 * @param signedProcessInfo ES384-signed JWT issued by the signer, stating the ID (subject), type, details, vault, public key and required key shares of the approved process
	 * @return {@code true} if the signature is valid for the signer's ECDSA key and the signed process info matches the given process
	 */
	public boolean isValidApproval(EmergencyRecoveryProcess process, String signerId, @Nullable String signedProcessInfo) {
		if (signedProcessInfo == null) {
			return false;
		}
		var signerKey = Optional.ofNullable(userRepo.findById(signerId)).map(User::getEcdsaPublicKey).flatMap(RecoveryApprovalVerifier::decodePublicKey);
		if (signerKey.isEmpty()) {
			return false;
		}
		try {
			// issuance time is informational only: approvals don't expire and client clocks may be off
			var jwt = JWT.require(Algorithm.ECDSA384(signerKey.get(), null)).ignoreIssuedAt().build().verify(signedProcessInfo);
			// the payload and the stored details are parsed by the same mapper, so equal JSON yields equal nodes:
			var payload = objectMapper.readTree(Base64.getUrlDecoder().decode(jwt.getPayload()));
			var approvedDetails = payload.hasNonNull("details") ? payload.get("details") : NullNode.getInstance();
			var details = process.getDetails() == null ? NullNode.getInstance() : objectMapper.readTree(process.getDetails());
			return signerId.equals(payload.path("iss").textValue())
					&& isUuid(payload.path("sub"), process.getId())
					&& objectMapper.valueToTree(process.getType()).equals(payload.get("type"))
					&& details.equals(approvedDetails)
					&& isUuid(payload.path("vaultId"), process.getVaultId())
					&& process.getProcessPublicKey().equals(payload.path("processPublicKey").textValue())
					&& payload.path("requiredKeyShares").isInt() && payload.path("requiredKeyShares").intValue() == process.getRequiredKeyShares();
		} catch (JWTVerificationException | IOException | IllegalArgumentException _) {
			return false;
		}
	}

	/**
	 * Ensures that a recovery process has been approved by as many of its members as it requires, including the current user.
	 *
	 * @param process               the recovery process
	 * @param userId                ID of the current user, who is about to complete the process
	 * @param userSignedProcessInfo the current user's approval, see {@link #isValidApproval(EmergencyRecoveryProcess, String, String)}; counted instead of an approval stored for this user
	 * @throws ForbiddenException if the current user is not a member of the process, did not validly approve it, or too few members validly approved it
	 */
	public void requireApprovalThreshold(EmergencyRecoveryProcess process, String userId, String userSignedProcessInfo) {
		var keyShares = process.getRecoveredKeyShares();
		if (!keyShares.containsKey(userId) || !isValidApproval(process, userId, userSignedProcessInfo)) {
			throw new ForbiddenException("Recovery process not approved by the current user");
		}
		// key shares are stored per member, so each member is counted at most once:
		var furtherApprovals = keyShares.entrySet().stream()
				.filter(entry -> !entry.getKey().equals(userId))
				.filter(entry -> isValidApproval(process, entry.getKey(), entry.getValue().getSignedProcessInfo()))
				.count();
		if (1 + furtherApprovals < process.getRequiredKeyShares()) {
			throw new ForbiddenException("Recovery process not approved by the required number of council members");
		}
	}

	private static boolean isUuid(JsonNode node, UUID expected) {
		return node.isTextual() && expected.equals(UUID.fromString(node.textValue())); // may throw IllegalArgumentException
	}

	// public keys are stored as base64-encoded SubjectPublicKeyInfo
	private static Optional<ECPublicKey> decodePublicKey(String encodedPublicKey) {
		try {
			var keySpec = new X509EncodedKeySpec(Base64.getDecoder().decode(encodedPublicKey));
			return KeyFactory.getInstance("EC").generatePublic(keySpec) instanceof ECPublicKey key ? Optional.of(key) : Optional.empty();
		} catch (InvalidKeySpecException | IllegalArgumentException _) {
			return Optional.empty();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("EC is guaranteed to be supported", e);
		}
	}

}
