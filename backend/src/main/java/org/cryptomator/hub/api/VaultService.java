package org.cryptomator.hub.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.cryptomator.hub.entities.AccessToken;
import org.cryptomator.hub.entities.Authority;
import org.cryptomator.hub.entities.EffectiveVaultAccess;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.entities.Vault;
import org.cryptomator.hub.entities.VaultAccess;
import org.cryptomator.hub.entities.VaultAccess.Role;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.events.VaultMembersJoined;
import org.cryptomator.hub.license.LicenseHolder;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Changes to a vault's members, access tokens, metadata file and emergency key shares, shared by the endpoints of {@link VaultResource} and {@link EmergencyAccessResource}.
 * <p>
 * Does not check whether the current user is allowed to make these changes, this is up to the calling endpoint. All methods take part in the caller's transaction.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.MANDATORY)
public class VaultService {

	private final EventLogger eventLogger;
	private final AccessToken.Repository accessTokenRepo;
	private final User.Repository userRepo;
	private final Authority.Repository authorityRepo;
	private final EffectiveVaultAccess.Repository effectiveVaultAccessRepo;
	private final Vault.Repository vaultRepo;
	private final VaultAccess.Repository vaultAccessRepo;
	private final JsonWebToken jwt;
	private final LicenseHolder license;
	private final HttpServerRequest request; // @RequestScoped bean, injected as a client proxy resolving against the current request
	private final Event<VaultMembersJoined> vaultMembersJoinedEvent;

	@Inject
	VaultService(EventLogger eventLogger, AccessToken.Repository accessTokenRepo, User.Repository userRepo, Authority.Repository authorityRepo, EffectiveVaultAccess.Repository effectiveVaultAccessRepo, Vault.Repository vaultRepo, VaultAccess.Repository vaultAccessRepo, JsonWebToken jwt, LicenseHolder license, HttpServerRequest request, Event<VaultMembersJoined> vaultMembersJoinedEvent) {
		this.eventLogger = eventLogger;
		this.accessTokenRepo = accessTokenRepo;
		this.userRepo = userRepo;
		this.authorityRepo = authorityRepo;
		this.effectiveVaultAccessRepo = effectiveVaultAccessRepo;
		this.vaultRepo = vaultRepo;
		this.vaultAccessRepo = vaultAccessRepo;
		this.jwt = jwt;
		this.license = license;
		this.request = request;
		this.vaultMembersJoinedEvent = vaultMembersJoinedEvent;
	}

	/**
	 * Replaces all direct members of a vault, recording each change in the audit log.
	 *
	 * @param vault       the vault
	 * @param memberRoles the new direct members (users and groups) by ID, mapped to their role; unknown IDs are ignored
	 * @throws BadRequestException      if none of the given members exists
	 * @throws PaymentRequiredException if the new members would exceed the available license seats
	 */
	public void replaceMembers(Vault vault, Map<String, Role> memberRoles) {
		var vaultId = vault.getId();
		var newVaultAccess = authorityRepo.findAllInList(memberRoles.keySet())
				.map(authority -> VaultAccess.create(vault, authority, memberRoles.get(authority.getId())))
				.toList();
		if (newVaultAccess.isEmpty()) {
			throw new BadRequestException("No (valid) members given.");
		}
		var oldVaultAccess = vaultAccessRepo.forVault(vaultId).toList();

		// determine diff:
		Set<VaultAccess.Id> newIds = newVaultAccess.stream().map(VaultAccess::getId).collect(Collectors.toSet());
		Set<VaultAccess.Id> oldIds = oldVaultAccess.stream().map(VaultAccess::getId).collect(Collectors.toSet());
		Predicate<VaultAccess> isNew = va -> newIds.contains(va.getId());
		Predicate<VaultAccess> isOld = va -> oldIds.contains(va.getId());
		Predicate<VaultAccess> hasChangedRole = va -> memberRoles.get(va.getId().authorityId()) != va.getRole();
		var addedMembers = newVaultAccess.stream()
				.filter(isOld.negate()).toList();
		var removedMembers = oldVaultAccess.stream()
				.filter(isNew.negate()).toList();
		var updatedMembers = oldVaultAccess.stream()
				.filter(isNew)
				.filter(hasChangedRole)
				.toList();

		// resolve group members and simulate new seat count:
		var effectiveUsers = new HashSet<User>();
		effectiveUsers.addAll(userRepo.getEffectiveGroupUsers(memberRoles.keySet()));
		effectiveUsers.addAll(userRepo.streamByIds(memberRoles.keySet()).toList());
		var newSeatOccupyingUsers = new HashSet<>(effectiveVaultAccessRepo.usersSeatedOnOtherVaults(vaultId).toList()); // initialize with users already having access to other vaults
		newSeatOccupyingUsers.addAll(effectiveUsers.stream().map(User::getId).toList()); // add all users that will have access to this vault after the operation (avoid double counting by using a set)
		if (newSeatOccupyingUsers.size() > license.getEntitlements().seats()) {
			throw new PaymentRequiredException("License seats exceeded. Cannot add more users.");
		}

		updatedMembers.forEach(va -> va.setRole(memberRoles.get(va.getId().authorityId())));

		// Audit Log
		addedMembers.forEach(va -> eventLogger.logVaultMemberAdded(jwt.getSubject(), vaultId, va.getId().authorityId(), va.getRole()));
		removedMembers.forEach(va -> eventLogger.logVaultMemberRemoved(jwt.getSubject(), vaultId, va.getId().authorityId()));
		updatedMembers.forEach(va -> eventLogger.logVaultMemberUpdated(jwt.getSubject(), vaultId, va.getId().authorityId(), va.getRole()));

		// replace all:
		vaultAccessRepo.delete(vaultId, removedMembers.stream().map(VaultAccess::getId).map(VaultAccess.Id::authorityId).toList());
		vaultAccessRepo.persist(addedMembers);
		vaultAccessRepo.persist(updatedMembers);

		if (!addedMembers.isEmpty()) {
			vaultMembersJoinedEvent.fire(new VaultMembersJoined());
		}
	}

	/**
	 * Replaces the {@code vault.uvf} file of a UVF vault and deletes all access tokens of the vault, as they belong to the previous key material.
	 *
	 * @param vault                         the vault
	 * @param previousUvfMetadataFileDigest SHA-256 digest (base64url, no padding) of the {@code vault.uvf} file the replacement is based on
	 * @param uvfMetadataFile               the new {@code vault.uvf} file
	 * @throws BadRequestException  if the vault is not a UVF vault or the digest is malformed
	 * @throws ClientErrorException with status 409, if the stored file is not the one the replacement is based on
	 */
	public void replaceUvfMetadata(Vault vault, String previousUvfMetadataFileDigest, String uvfMetadataFile) {
		var storedUvfMetadataFile = vault.getUvfMetadataFile();
		if (vault.getFormat() != Vault.Format.UVF || storedUvfMetadataFile == null) {
			throw new BadRequestException("Not a UVF vault.");
		}
		if (!MessageDigest.isEqual(sha256(storedUvfMetadataFile), decodeDigest(previousUvfMetadataFileDigest))) {
			throw new ClientErrorException("vault.uvf has been changed in the meantime.", Response.Status.CONFLICT);
		}
		vault.setUvfMetadataFile(uvfMetadataFile);
		vaultRepo.persist(vault);
		accessTokenRepo.deleteByVault(vault.getId()); // tokens for the previous key material are useless and must not be mistaken for a grant
	}

	private static byte[] sha256(String data) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is guaranteed to be supported", e);
		}
	}

	private static byte[] decodeDigest(String base64url) {
		try {
			return Base64.getUrlDecoder().decode(base64url);
		} catch (IllegalArgumentException e) {
			throw new BadRequestException("Malformed digest.", e);
		}
	}

	/**
	 * Persists access tokens for the given users, recording each grant in the audit log.
	 *
	 * @param vault     the vault to grant access to
	 * @param tokens    map from user id to the per-user-encrypted vault key
	 * @param automatic whether the grant is performed by the automatic access grant flow (recorded in the audit log)
	 * @throws PaymentRequiredException if the grant would exceed the available license seats
	 * @throws NotFoundException        if at least one user does not exist
	 */
	public void grantAccessTokens(Vault vault, Map<String, String> tokens, boolean automatic) {
		long occupiedSeats = effectiveVaultAccessRepo.countSeatOccupyingUsers();
		long usersWithoutSeat = tokens.size() - effectiveVaultAccessRepo.countSeatsOccupiedByUsers(tokens.keySet().stream().toList());
		if (occupiedSeats + usersWithoutSeat > license.getEntitlements().seats()) {
			throw new PaymentRequiredException("Number of effective vault users greater than or equal to the available license seats");
		}

		for (var entry : tokens.entrySet()) {
			var userId = entry.getKey();
			var token = accessTokenRepo.findById(new AccessToken.AccessId(userId, vault.getId()));
			if (token == null) {
				token = new AccessToken();
				token.setVault(vault);
				token.setUser(userRepo.findByIdOptional(userId).orElseThrow(NotFoundException::new));
			}
			token.setVaultKey(entry.getValue());
			accessTokenRepo.persist(token);
			eventLogger.logVaultAccessGranted(jwt.getSubject(), vault.getId(), userId, automatic);
		}
	}

	/**
	 * Replaces the emergency access council of a vault, i.e. its emergency key shares and the number of shares required for recovery, and flushes the vault.
	 * The change is recorded in the audit log, if any key share is new.
	 *
	 * @param vault                      the vault, which may not be persisted yet
	 * @param requiredEmergencyKeyShares the number of key shares required to recover the vault
	 * @param emergencyKeyShares         the new key shares by council member ID
	 */
	public void replaceEmergencyKeyShares(Vault vault, int requiredEmergencyKeyShares, Map<String, String> emergencyKeyShares) {
		var oldEmergencyKeyShares = vault.getEmergencyKeyShares().values();
		vault.setRequiredEmergencyKeyShares(requiredEmergencyKeyShares);
		vault.setEmergencyKeyShares(emergencyKeyShares);

		vaultRepo.persistAndFlush(vault); // trigger PersistenceException before we continue with

		// does this request update emergency key shares?
		if (!oldEmergencyKeyShares.containsAll(emergencyKeyShares.values())) {
			var emergencyAccessCouncilMembers = String.join("\", \"", emergencyKeyShares.keySet());
			var settings = """
					{ "requiredEmergencyKeyShares": %d, "emergencyCouncilMemberIds": ["%s"] }
					""".formatted(requiredEmergencyKeyShares, emergencyAccessCouncilMembers);
			eventLogger.logEmergencyAccessSetup(vault.getId(), jwt.getSubject(), settings, request.remoteAddress().hostAddress());
		}
	}

}
