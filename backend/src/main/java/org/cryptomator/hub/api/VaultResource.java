package org.cryptomator.hub.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.persistence.NoResultException;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.cryptomator.hub.entities.AccessToken;
import org.cryptomator.hub.entities.Authority;
import org.cryptomator.hub.entities.Device;
import org.cryptomator.hub.entities.EffectiveVaultAccess;
import org.cryptomator.hub.entities.Group;
import org.cryptomator.hub.entities.LegacyAccessToken;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.entities.Vault;
import org.cryptomator.hub.entities.VaultAccess;
import org.cryptomator.hub.entities.VaultAccess.Role;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.entities.events.VaultKeyRetrievedEvent;
import org.cryptomator.hub.events.VaultMembersJoined;
import org.cryptomator.hub.events.VaultMembersJoinedBroadcaster;
import org.cryptomator.hub.filters.ActiveLicense;
import org.cryptomator.hub.filters.VaultRole;
import org.cryptomator.hub.keycloak.RealmRole;
import org.cryptomator.hub.license.LicenseHolder;
import org.cryptomator.hub.metrics.VaultUnlockMetrics;
import org.cryptomator.hub.validation.NoHtmlOrScriptChars;
import org.cryptomator.hub.validation.OnlyBase64Chars;
import org.cryptomator.hub.validation.ValidId;
import org.cryptomator.hub.validation.ValidJWE;
import org.cryptomator.hub.validation.ValidJWS;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.ParameterIn;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Path("/vaults")
public class VaultResource {

	private static final Logger LOG = Logger.getLogger(VaultResource.class);

	private final EventLogger eventLogger;
	private final AccessToken.Repository accessTokenRepo;
	private final Device.Repository deviceRepo;
	private final Group.Repository groupRepo;
	private final User.Repository userRepo;
	private final Authority.Repository authorityRepo;
	private final EffectiveVaultAccess.Repository effectiveVaultAccessRepo;
	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	private final LegacyAccessToken.Repository legacyAccessTokenRepo;
	private final Vault.Repository vaultRepo;
	private final VaultAccess.Repository vaultAccessRepo;
	private final JsonWebToken jwt;
	private final LicenseHolder license;
	private final VaultUnlockMetrics vaultUnlockMetrics;
	private final HttpServerRequest request; // @RequestScoped bean, injected as a client proxy resolving against the current request
	private final VaultMembersJoinedBroadcaster vaultMembersJoinedBroadcaster;
	private final Event<VaultMembersJoined> vaultMembersJoinedEvent;

	@Inject
	@SuppressWarnings("removal")
	VaultResource(EventLogger eventLogger, AccessToken.Repository accessTokenRepo, Device.Repository deviceRepo, Group.Repository groupRepo, User.Repository userRepo, Authority.Repository authorityRepo, EffectiveVaultAccess.Repository effectiveVaultAccessRepo, LegacyAccessToken.Repository legacyAccessTokenRepo, Vault.Repository vaultRepo, VaultAccess.Repository vaultAccessRepo, JsonWebToken jwt, LicenseHolder license, VaultUnlockMetrics vaultUnlockMetrics, HttpServerRequest request, VaultMembersJoinedBroadcaster vaultMembersJoinedBroadcaster, Event<VaultMembersJoined> vaultMembersJoinedEvent) {
		this.eventLogger = eventLogger;
		this.accessTokenRepo = accessTokenRepo;
		this.deviceRepo = deviceRepo;
		this.groupRepo = groupRepo;
		this.userRepo = userRepo;
		this.authorityRepo = authorityRepo;
		this.effectiveVaultAccessRepo = effectiveVaultAccessRepo;
		this.legacyAccessTokenRepo = legacyAccessTokenRepo;
		this.vaultRepo = vaultRepo;
		this.vaultAccessRepo = vaultAccessRepo;
		this.jwt = jwt;
		this.license = license;
		this.vaultUnlockMetrics = vaultUnlockMetrics;
		this.request = request;
		this.vaultMembersJoinedBroadcaster = vaultMembersJoinedBroadcaster;
		this.vaultMembersJoinedEvent = vaultMembersJoinedEvent;
	}

	@GET
	@Path("/accessible")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "list all accessible vaults", description = "list all vaults that have been shared with the currently logged in user or a group in wich this user is")
	public List<VaultDto> getAccessible(@Nullable @QueryParam("role") Role role) {
		var currentUserId = jwt.getSubject();
		final Stream<Vault> resultStream;
		if (role == null) {
			resultStream = vaultRepo.findAccessibleByUser(currentUserId);
		} else {
			resultStream = vaultRepo.findAccessibleByUser(currentUserId, role);
		}
		return resultStream.map(VaultDto::fromEntity).toList();
	}

	@GET
	@Path("/recoverable")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "list all recoverable vaults", description = "list all vaults that can be recovered by the currently logged in user")
	public List<VaultDto> getRecoverable() {
		var currentUserId = jwt.getSubject();
		final Stream<Vault> resultStream = vaultRepo.findRecoverable(currentUserId);
		return resultStream.map(VaultDto::fromEntity).toList();
	}

	@GET
	@Path("/some")
	@RolesAllowed("admin")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "list all vaults corresponding to the given ids", description = "list for each id in the list its corresponding vault. Ignores all id's where a vault does not exist, ")
	@APIResponse(responseCode = "200")
	public List<VaultDto> getSomeVaults(@QueryParam("ids") List<UUID> vaultIds) {
		return vaultRepo.findAllInList(vaultIds).map(VaultDto::fromEntity).toList();
	}

	@GET
	@Path("/all")
	@RolesAllowed("admin")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "list all vaults", description = "list all vaults in the system")
	public List<VaultDto> getAllVaults() {
		return vaultRepo.findAll().stream().map(VaultDto::fromEntity).toList();
	}

	@GET
	@Path("/users-requiring-access-grant")
	@RolesAllowed("user")
	@RunOnVirtualThread
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "list pending access grants the caller could perform, grouped by vault",
			description = """
					Long-polling endpoint for the automatic access grant flow. Returns members without an access token on
					vaults the caller holds a token for (i.e. can decrypt and therefore re-share) and has access to. Vault owners
					are excluded, because automatic grants don't carry the recovery key owners need. The Web-of-Trust decision and
					the vault's encrypted trust threshold / enabled flag are evaluated client-side — the server cannot
					see them, and the recursive WoT view would be too costly to join here. Returns immediately if such
					pending grants exist; otherwise blocks up to `wait` seconds and returns the next snapshot (or an empty
					map on timeout). The client avoids re-evaluating candidates it has already ruled out (and backs off when
					only such candidates remain). Best effort — events on other backend instances will not wake this call.""")
	@APIResponse(responseCode = "200")
	public Map<UUID, Set<String>> getUsersRequiringAccessGrant(@QueryParam("wait") @DefaultValue("25") @Min(0) int wait) throws InterruptedException {
		var callerId = jwt.getSubject();
		try (var ticket = vaultMembersJoinedBroadcaster.subscribe()) {
			var initial = queryPendingAccessGrants(callerId);
			if (!initial.isEmpty()) {
				return initial;
			}
			ticket.awaitChange(Duration.ofSeconds(wait));
			return queryPendingAccessGrants(callerId);
		}
	}

	private Map<UUID, Set<String>> queryPendingAccessGrants(String currentUserId) {
		return QuarkusTransaction.requiringNew().call(() -> effectiveVaultAccessRepo.findMembersWithoutAccessTokens(currentUserId));
	}

	@GET
	@Path("/{vaultId}/members")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "list vault members", description = "list all users or groups that this vault has been shared with directly (not inherited via group membership)")
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	public List<MemberDto> getDirectMembers(@PathParam("vaultId") UUID vaultId) {
		return vaultAccessRepo.forVault(vaultId).filter(access -> !(access.getAuthority() instanceof User u) || u.isEnabled()).map(access -> switch (access.getAuthority()) {
			case User u -> MemberDto.fromEntity(u, access.getRole());
			case Group g -> MemberDto.fromEntity(g, access.getRole());
			default -> throw new IllegalStateException();
		}).toList();
	}

	@PUT
	@Path("/{vaultId}/members")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "set vault members", description = "replaces all direct vault members with the given ones")
	@APIResponse(responseCode = "204", description = "members updated")
	@APIResponse(responseCode = "400", description = "invalid members in request body")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	@APIResponse(responseCode = "404", description = "vault not found")
	public Response setDirectMembers(@PathParam("vaultId") UUID vaultId, @NotEmpty Map<String, @NotNull Role> memberRoles) {
		var vault = vaultRepo.findById(vaultId);
		if (vault == null) {
			throw new NotFoundException("Vault not found.");
		}
		var newVaultAccess = authorityRepo.findAllInList(memberRoles.keySet()).map(authority -> {
			assert memberRoles.containsKey(authority.getId());
			return VaultAccess.create(vault, authority, memberRoles.get(authority.getId()));
		}).toList();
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
				.peek(va -> va.setRole(memberRoles.get(va.getId().authorityId())))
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
		return Response.noContent().build();
	}


	@PUT
	@Path("/{vaultId}/users/{userId}")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "adds a user to this vault or updates her role")
	@Parameter(name = "role", in = ParameterIn.QUERY, description = "the role to grant to this user (defaults to MEMBER)")
	@APIResponse(responseCode = "200", description = "user's role updated")
	@APIResponse(responseCode = "201", description = "user added")
	@APIResponse(responseCode = "402", description = "license is expired or licensed seats would be exceeded after the operation")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	@APIResponse(responseCode = "404", description = "user not found")
	@ActiveLicense
	public Response addUser(@PathParam("vaultId") UUID vaultId, @PathParam("userId") @ValidId String userId, @QueryParam("role") @DefaultValue("MEMBER") VaultAccess.Role role) {
		var vault = vaultRepo.findById(vaultId); // should always be found, since @VaultRole filter would have triggered
		var user = userRepo.findByIdOptional(userId).orElseThrow(NotFoundException::new);
		var usedSeats = effectiveVaultAccessRepo.countSeatOccupyingUsers();
		if (usedSeats < license.getEntitlements().seats() // free seats available
				|| effectiveVaultAccessRepo.isUserOccupyingSeat(userId)) { // or user already sitting
			return addAuthority(vault, user, role);
		} else {
			throw new PaymentRequiredException("License seats exceeded. Cannot add more users.");
		}
	}

	@PUT
	@Path("/{vaultId}/groups/{groupId}")
	@RolesAllowed("user")
	@VaultRole(VaultAccess.Role.OWNER) // may throw 403
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "adds a group to this vault or updates its role")
	@Parameter(name = "role", in = ParameterIn.QUERY, description = "the role to grant to this group (defaults to MEMBER)")
	@APIResponse(responseCode = "200", description = "group's role updated")
	@APIResponse(responseCode = "201", description = "group added")
	@APIResponse(responseCode = "402", description = "license is expired or licensed seats would be exceeded after the operation")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	@APIResponse(responseCode = "404", description = "group not found")
	@ActiveLicense
	public Response addGroup(@PathParam("vaultId") UUID vaultId, @PathParam("groupId") @ValidId String groupId, @QueryParam("role") @DefaultValue("MEMBER") VaultAccess.Role role) {
		var vault = vaultRepo.findById(vaultId); // should always be found, since @VaultRole filter would have triggered
		var group = groupRepo.findByIdOptional(groupId).orElseThrow(NotFoundException::new);

		//usersInGroup - usersInGroupAndPartOfAtLeastOneVault + usersOfAtLeastOneVault
		if (userRepo.countEffectiveGroupUsers(groupId) - effectiveVaultAccessRepo.countSeatOccupyingUsersOfGroup(groupId) + effectiveVaultAccessRepo.countSeatOccupyingUsers() > license.getEntitlements().seats()) {
			throw new PaymentRequiredException("Adding this group would exceed available license seats.");
		}

		return addAuthority(vault, group, role);
	}

	private Response addAuthority(Vault vault, Authority authority, VaultAccess.Role role) {
		var id = new VaultAccess.Id(vault.getId(), authority.getId());
		var existingAccess = vaultAccessRepo.findByIdOptional(id);
		if (existingAccess.isPresent()) {
			var access = existingAccess.get();
			access.setRole(role);
			vaultAccessRepo.persist(access);
			eventLogger.logVaultMemberUpdated(jwt.getSubject(), vault.getId(), authority.getId(), role);
			return Response.ok().build();
		} else {
			var access = new VaultAccess();
			access.setVault(vault);
			access.setAuthority(authority);
			access.setRole(role);
			vaultAccessRepo.persist(access);
			eventLogger.logVaultMemberAdded(jwt.getSubject(), vault.getId(), authority.getId(), role);
			vaultMembersJoinedEvent.fire(new VaultMembersJoined());
			return Response.created(URI.create(".")).build();
		}
	}

	@DELETE
	@Path("/{vaultId}/authority/{authorityId}")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "remove a user or group from this vault", description = "revokes the given authority's access rights from this vault. If the given authority is no member, the request is a no-op.")
	@APIResponse(responseCode = "204", description = "authority removed")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	public Response removeAuthority(@PathParam("vaultId") UUID vaultId, @PathParam("authorityId") @ValidId String authorityId) {
		if (vaultAccessRepo.deleteById(new VaultAccess.Id(vaultId, authorityId))) {
			eventLogger.logVaultMemberRemoved(jwt.getSubject(), vaultId, authorityId);
			return Response.status(Response.Status.NO_CONTENT).build();
		} else {
			throw new NotFoundException();
		}
	}

	@GET
	@Path("/{vaultId}/users-requiring-access-grant")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "list members requiring access tokens", description = "lists all members, that have permissions but lack an access token")
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	public List<MemberDto> getUsersRequiringAccessGrant(@PathParam("vaultId") UUID vaultId) {
		return effectiveVaultAccessRepo.findUsersWithoutAccessTokensForVault(vaultId).entrySet().stream()
				.map(entry -> MemberDto.fromEntity(entry.getKey(), entry.getValue()))
				.toList();
	}

	@POST
	@Path("/{vaultId}/effective-users/preview")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "preview effective users", description = "lists all enabled users with a key pair that would have permissions (directly or via groups) if the direct vault members were replaced with the given ones (same request body as PUT /{vaultId}/members), regardless of whether they already hold an access token; nothing is persisted")
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "400", description = "invalid members in request body")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	@APIResponse(responseCode = "404", description = "vault not found")
	public List<MemberDto> previewEffectiveUsers(@PathParam("vaultId") UUID vaultId, @NotEmpty Map<String, @NotNull Role> memberRoles) {
		if (vaultRepo.findById(vaultId) == null) {
			throw new NotFoundException("Vault not found.");
		}

		// resolve direct and group members to their highest prospective role (mirrors EffectiveVaultAccess.findUsersWithoutAccessTokens):
		var prospectiveRoles = new HashMap<User, VaultAccess.Role>();
		BiConsumer<User, VaultAccess.Role> addRole = (user, role) -> prospectiveRoles.merge(user, role, BinaryOperator.maxBy(Comparator.naturalOrder()));
		userRepo.streamByIds(memberRoles.keySet()).forEach(user -> addRole.accept(user, memberRoles.get(user.getId())));
		userRepo.getEffectiveGroupUsersByGroup(memberRoles.keySet()).forEach((groupId, users) -> users.forEach(user -> addRole.accept(user, memberRoles.get(groupId))));

		return prospectiveRoles.entrySet().stream()
				.filter(entry -> entry.getKey().isEnabled() && entry.getKey().getEcdhPublicKey() != null)
				.sorted(Comparator.comparing(entry -> entry.getKey().getName()))
				.map(entry -> MemberDto.fromEntity(entry.getKey(), entry.getValue()))
				.toList();
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@GET
	@Path("/{vaultId}/keys/{deviceId}")
	@RolesAllowed("user")
	@Transactional
	@Produces(MediaType.TEXT_PLAIN)
	@Operation(summary = "get the device-specific masterkey of a non-archived vault", deprecated = true)
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "402", description = "number of effective vault users exceeds available license seats")
	@APIResponse(responseCode = "403", description = "not authorized to access this vault")
	@APIResponse(responseCode = "410", description = "Vault is archived")
	@ActiveLicense
	public Response legacyUnlock(@PathParam("vaultId") UUID vaultId, @PathParam("deviceId") @ValidId String deviceId) {
		var vault = vaultRepo.findByIdOptional(vaultId).orElseThrow(NotFoundException::new);
		if (vault.isArchived()) {
			throw new GoneException("Vault is archived.");
		}

		var accessTokenSeats = effectiveVaultAccessRepo.countSeatOccupyingUsersWithAccessToken();
		if (accessTokenSeats > license.getEntitlements().seats()) {
			throw new PaymentRequiredException("Number of effective vault users exceeds available license seats");
		}
		var ipAddress = request.remoteAddress().hostAddress();
		try {
			var access = legacyAccessTokenRepo.unlock(vaultId, deviceId, jwt.getSubject());
			eventLogger.logVaultKeyRetrieved(Instant.now(), jwt.getSubject(), vaultId, VaultKeyRetrievedEvent.Result.SUCCESS, ipAddress, deviceId);
			var response = Response.ok(access.getJwe());
			var iosLicense = license.getEntitlements().iosLicense();
			var androidLicense = license.getEntitlements().androidLicense();
			if (iosLicense != null) {
				response = response.header("Hub-Subscription-State", "ACTIVE"); // license expiration is not checked here, because it is checked in the ActiveLicense filter
				response = response.header("Hub-iOS-License", iosLicense);
			}
			if (androidLicense != null) {
				response = response.header("Hub-Android-License", androidLicense);
			}
			return response.build();
		} catch (NoResultException _) {
			eventLogger.logVaultKeyRetrieved(Instant.now(), jwt.getSubject(), vaultId, VaultKeyRetrievedEvent.Result.UNAUTHORIZED, ipAddress, null); // device ownership is unverified, so don't attribute the attempt to it
			return Response.status(Response.Status.FORBIDDEN.getStatusCode(), "Access to this device not granted").build();
		}
	}

	@GET
	@Path("/{vaultId}/access-token")
	@RolesAllowed("user")
	@VaultRole({VaultAccess.Role.MEMBER, VaultAccess.Role.OWNER}) // may throw 403
	@Transactional
	@Operation(summary = "get the user-specific vault key", description = "retrieves a jwe containing the vault key, encrypted for the current user")
	@APIResponse(responseCode = "200", content = {@Content(mediaType = MediaType.TEXT_PLAIN, schema = @Schema(implementation = String.class))})
	@APIResponse(responseCode = "402", description = "license expired or number of effective vault users that have a token exceeds available license seats")
	@APIResponse(responseCode = "403", description = "not a vault member")
	@APIResponse(responseCode = "404", description = "unknown vault")
	@APIResponse(responseCode = "410", description = "Vault is archived. Only returned if evenIfArchived query param is false or not set, otherwise the archived flag is ignored")
	@APIResponse(responseCode = "449", description = "User account not yet initialized. Retry after setting up user")
	@ActiveLicense // may throw 402
	public Response unlock(@PathParam("vaultId") UUID vaultId, @QueryParam("evenIfArchived") @DefaultValue("false") boolean ignoreArchived) {
		vaultUnlockMetrics.recordUnlock();
		var vault = vaultRepo.findById(vaultId); // should always be found, since @VaultRole filter would have triggered
		if (vault.isArchived() && !ignoreArchived) {
			vaultUnlockMetrics.recordFailure();
			throw new GoneException("Vault is archived.");
		}

		var accessTokenSeats = effectiveVaultAccessRepo.countSeatOccupyingUsersWithAccessToken();
		if (accessTokenSeats > license.getEntitlements().seats()) {
			vaultUnlockMetrics.recordFailure();
			throw new PaymentRequiredException("Number of effective vault users exceeds available license seats");
		}

		var user = userRepo.findById(jwt.getSubject());
		if (user.getEcdhPublicKey() == null) {
			vaultUnlockMetrics.recordFailure();
			throw new ActionRequiredException("User account not initialized.");
		}

		var ipAddress = request.remoteAddress().hostAddress();
		var deviceId = request.getHeader("Hub-Device-ID");
		if (deviceId != null) {
			//for backwards compatibility, we can only validate the deviceId if the header is set
			try {
				deviceRepo.findByIdAndUser(deviceId, user.getId());
			} catch (NoResultException _) {
				LOG.info("Device with id %s does not exists for user %s. Ignoring device id.".formatted(deviceId, user.getId()));
				deviceId = null;
			}
		}

		var access = accessTokenRepo.unlock(vaultId, jwt.getSubject());
		if (access != null) {
			var timestamp = Instant.now();
			eventLogger.logVaultKeyRetrieved(timestamp, jwt.getSubject(), vaultId, VaultKeyRetrievedEvent.Result.SUCCESS, ipAddress, deviceId);
			if (deviceId != null) {
				deviceRepo.updateLastAccess(deviceId, timestamp, ipAddress);
			}
			vaultUnlockMetrics.recordSuccess();
			var response = Response.ok(access.getVaultKey(), MediaType.TEXT_PLAIN_TYPE);
			var iosLicense = license.getEntitlements().iosLicense();
			var androidLicense = license.getEntitlements().androidLicense();
			if (iosLicense != null) {
				response = response.header("Hub-Subscription-State", "ACTIVE"); // license expiration is not checked here, because it is checked in the ActiveLicense filter
				response = response.header("Hub-iOS-License", iosLicense);
			}
			if (androidLicense != null) {
				response = response.header("Hub-Android-License", androidLicense);
			}
			return response.build();
		} else {
			eventLogger.logVaultKeyRetrieved(Instant.now(), jwt.getSubject(), vaultId, VaultKeyRetrievedEvent.Result.UNAUTHORIZED, ipAddress, deviceId);
			vaultUnlockMetrics.recordFailure();
			return Response.status(Response.Status.FORBIDDEN.getStatusCode(), "Access to this device not granted").build();
		}
	}

	@GET
	@Path("/{vaultId}/uvf/vault.uvf")
	@RolesAllowed("user")
	@Transactional
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "get the vault.uvf file")
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "404", description = "unknown vault")
	public String getUvfMetadata(@PathParam("vaultId") UUID vaultId) {
		return vaultRepo.findByIdOptional(vaultId).map(Vault::getUvfMetadataFile).orElseThrow(NotFoundException::new);
	}

	@PUT
	@Path("/{vaultId}/uvf")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "replaces the vault.uvf file and all access tokens",
			description = "Replaces the vault.uvf file of a UVF vault, e.g. after recovering it with new key material, and atomically replaces all access tokens of the vault with the given ones. "
					+ "Fails, if the stored file is not the one the client based its change on, i.e. if the SHA-256 digest (base64url, no padding) of the stored file differs from the given one.")
	@APIResponse(responseCode = "204", description = "vault.uvf file and access tokens replaced")
	@APIResponse(responseCode = "400", description = "not a UVF vault")
	@APIResponse(responseCode = "402", description = "number of users granted access exceeds available license seats")
	@APIResponse(responseCode = "403", description = "not a vault owner or emergency access council member")
	@APIResponse(responseCode = "404", description = "vault or at least one user not found")
	@APIResponse(responseCode = "409", description = "the stored vault.uvf file is not the one the change is based on")
	public Response replaceUvfMetadata(@PathParam("vaultId") UUID vaultId, @Valid @NotNull UvfMetadataReplacementDto dto) {
		var vault = vaultRepo.findByIdOptional(vaultId).orElseThrow(NotFoundException::new);
		if (vault.getFormat() != Vault.Format.UVF || vault.getUvfMetadataFile() == null) {
			throw new BadRequestException("Not a UVF vault.");
		}
		if (!MessageDigest.isEqual(sha256(vault.getUvfMetadataFile()), decodeDigest(dto.previousUvfMetadataFileDigest))) {
			throw new ClientErrorException("vault.uvf has been changed in the meantime.", Response.Status.CONFLICT);
		}
		vault.setUvfMetadataFile(dto.uvfMetadataFile);
		vaultRepo.persist(vault);
		accessTokenRepo.deleteByVault(vaultId); // tokens for the previous key material are useless and must not be mistaken for a grant
		grantAccessTokens(vaultId, dto.accessTokens, false);
		return Response.noContent().build();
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
	 * Replacement of a vault's {@code vault.uvf} file together with the access tokens for its new key material.
	 *
	 * @param previousUvfMetadataFileDigest SHA-256 digest (base64url, no padding) of the {@code vault.uvf} file the replacement is based on
	 * @param uvfMetadataFile               the new {@code vault.uvf} file
	 * @param accessTokens                  the new access tokens by user ID, replacing all existing ones
	 */
	@RegisterForReflection // part of the REST API (de)serialized by Jackson; explicit, as the native image is not covered by tests
	public record UvfMetadataReplacementDto(@JsonProperty("previousUvfMetadataFileDigest") @NotBlank String previousUvfMetadataFileDigest,
											@JsonProperty("uvfMetadataFile") @NotBlank String uvfMetadataFile,
											@JsonProperty("accessTokens") @NotEmpty Map<@ValidId String, @ValidJWE String> accessTokens) {
	}

	@POST
	@Path("/{vaultId}/access-tokens")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForEmergencyAccess = true) // may throw 403
	@Transactional
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "adds user-specific vault keys", description = "Stores one or more user-vaultkey-tuples, as defined in the request body ({user1: token1, user2: token2, ...}).")
	@APIResponse(responseCode = "200", description = "all keys stored")
	@APIResponse(responseCode = "402", description = "number of users granted access exceeds available license seats")
	@APIResponse(responseCode = "403", description = "not a vault owner or emergency access council member")
	@APIResponse(responseCode = "404", description = "at least one user has not been found")
	public Response grantAccess(@PathParam("vaultId") UUID vaultId, @NotEmpty Map<@ValidId String, @ValidJWE String> tokens) {
		grantAccessTokens(vaultId, tokens, false);
		return Response.ok().build();
	}

	@POST
	@Path("/{vaultId}/access-tokens/auto")
	@RolesAllowed("user")
	@VaultRole({VaultAccess.Role.MEMBER, VaultAccess.Role.OWNER}) // may throw 403
	@Transactional
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "adds user-specific vault keys via the automatic access grant flow", description = "Stores one or more user-vaultkey-tuples, as defined in the request body ({user1: token1, user2: token2, ...}). Vault owners can't be granted access this way.")
	@APIResponse(responseCode = "200", description = "all keys stored")
	@APIResponse(responseCode = "400", description = "at least one target user is not awaiting an automatic access grant for this vault")
	@APIResponse(responseCode = "402", description = "number of users granted access exceeds available license seats")
	@APIResponse(responseCode = "403", description = "not a vault member")
	@APIResponse(responseCode = "404", description = "at least one user has not been found")
	public Response autoGrantAccess(@PathParam("vaultId") UUID vaultId, @NotEmpty Map<@ValidId String, @ValidJWE String> tokens) {
		// Only users who are genuinely pending (effective access, but no token yet) may be granted via this member-callable
		// endpoint; this prevents it from being used to grant access to arbitrary users (adding members stays owner-gated).
		// Owners are excluded, because automatic grants don't carry the recovery key owners need.
		var pendingMemberIds = effectiveVaultAccessRepo.findUsersWithoutAccessTokensForVault(vaultId).entrySet().stream()
				.filter(entry -> entry.getValue() != VaultAccess.Role.OWNER)
				.map(entry -> entry.getKey().getId())
				.collect(Collectors.toSet());
		if (!pendingMemberIds.containsAll(tokens.keySet())) {
			var notWaiting = tokens.keySet().stream()
					.filter(Predicate.not(pendingMemberIds::contains))
					.collect(Collectors.joining(", "));
			throw new BadRequestException("User(s) not awaiting an automatic access grant for this vault: " + notWaiting);
		}

		grantAccessTokens(vaultId, tokens, true);
		return Response.ok().build();
	}

	/**
	 * Persists access tokens for the given users, recording each grant in the audit log.
	 *
	 * @param vaultId   the vault to grant access to
	 * @param tokens    map from user id to the per-user-encrypted vault key
	 * @param automatic whether the grant is performed by the automatic access grant flow (recorded in the audit log)
	 * @throws PaymentRequiredException if the grant would exceed the available license seats
	 */
	private void grantAccessTokens(UUID vaultId, Map<String, String> tokens, boolean automatic) {
		long occupiedSeats = effectiveVaultAccessRepo.countSeatOccupyingUsers();
		long usersWithoutSeat = tokens.size() - effectiveVaultAccessRepo.countSeatsOccupiedByUsers(tokens.keySet().stream().toList());
		if (occupiedSeats + usersWithoutSeat > license.getEntitlements().seats()) {
			throw new PaymentRequiredException("Number of effective vault users greater than or equal to the available license seats");
		}

		var vault = vaultRepo.findById(vaultId); // should always be found, since @VaultRole filter would have triggered
		for (var entry : tokens.entrySet()) {
			var userId = entry.getKey();
			var token = accessTokenRepo.findById(new AccessToken.AccessId(userId, vaultId));
			if (token == null) {
				token = new AccessToken();
				token.setVault(vault);
				token.setUser(userRepo.findByIdOptional(userId).orElseThrow(NotFoundException::new));
			}
			token.setVaultKey(entry.getValue());
			accessTokenRepo.persist(token);
			eventLogger.logVaultAccessGranted(jwt.getSubject(), vaultId, userId, automatic);
		}
	}

	@GET
	@Path("/{vaultId}")
	@RolesAllowed("user")
	@VaultRole(value = {VaultAccess.Role.MEMBER, VaultAccess.Role.OWNER}, bypassForRealmRole = { RealmRole.ADMIN }, onMissingVault = @VaultRole.OnMissingVault(VaultRole.OnMissingVault.Action.NOT_FOUND))
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "gets a vault")
	@APIResponse(responseCode = "200")
	@APIResponse(responseCode = "403", description = "requesting user is neither a vault member nor has the admin role")
	public VaultDto get(@PathParam("vaultId") UUID vaultId) {
		Vault vault = vaultRepo.findByIdOptional(vaultId).orElseThrow(NotFoundException::new);
		return VaultDto.fromEntity(vault);
	}

	@PUT
	@Path("/{vaultId}/archived")
	@RolesAllowed("user")
	@VaultRole(value = VaultAccess.Role.OWNER, bypassForRealmRole = { RealmRole.ADMIN }, onMissingVault = @VaultRole.OnMissingVault(VaultRole.OnMissingVault.Action.NOT_FOUND))
	@Consumes(MediaType.TEXT_PLAIN)
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "sets the archived flag of a vault")
	@APIResponse(responseCode = "200", description = "archived flag updated")
	@APIResponse(responseCode = "402", description = "number of licensed seats would be exceeded after unarchiving")
	@APIResponse(responseCode = "403", description = "requesting user is neither a vault owner nor has the admin role")
	@APIResponse(responseCode = "404", description = "vault not found")
	public VaultDto setArchived(@PathParam("vaultId") UUID vaultId, @NotNull Boolean archived) {
		Vault vault = vaultRepo.findByIdOptional(vaultId).orElseThrow(NotFoundException::new);
		if (vault.isArchived() && !archived) {
			// resolve group members and simulate new seat count:
			var authorityIds = vaultAccessRepo.forVault(vaultId)
					.map(va -> va.getId().authorityId())
					.collect(Collectors.toSet());
			var effectiveUsers = new HashSet<User>();
			effectiveUsers.addAll(userRepo.getEffectiveGroupUsers(authorityIds));
			effectiveUsers.addAll(userRepo.streamByIds(authorityIds).toList());
			var projectedSeatUsers = new HashSet<>(effectiveVaultAccessRepo.usersSeatedOnOtherVaults(vaultId).toList());
			projectedSeatUsers.addAll(effectiveUsers.stream().map(User::getId).toList());
			if (projectedSeatUsers.size() > license.getEntitlements().seats()) {
				throw new PaymentRequiredException("Number of effective vault users exceeds available license seats");
			}
		}
		vault.setArchived(archived);
		vaultRepo.persistAndFlush(vault);
		eventLogger.logVaultUpdated(jwt.getSubject(), vault.getId(), vault.getName(), vault.getDescription(), vault.isArchived());
		return VaultDto.fromEntity(vault);
	}

	@PUT
	@Path("/{vaultId}")
	@RolesAllowed("user") // general authentication. VaultRole filter will check for specific access rights
	@VaultRole(value = VaultAccess.Role.OWNER, onMissingVault = @VaultRole.OnMissingVault(value = VaultRole.OnMissingVault.Action.REQUIRE_REALM_ROLE, realmRole = RealmRole.CREATE_VAULTS), bypassForEmergencyAccess = true)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "creates or updates a vault",
			description = "Creates or updates a vault with the given vault id. The id and creationTime in the vaultDto are always ignored. The archived field is always ignored (use the dedicated endpoint). On creation, the current server time is used. The format and the UVF metadata file are fixed on creation. On update, only the name, description and emergency key shares are considered.")
	@APIResponse(responseCode = "200", description = "existing vault updated")
	@APIResponse(responseCode = "201", description = "new vault created")
	@APIResponse(responseCode = "400", description = "the given format contradicts the presence of a UVF metadata file")
	@APIResponse(responseCode = "402", description = "number of licensed seats is exceeded")
	public Response createOrUpdate(@PathParam("vaultId") UUID vaultId, @Valid @NotNull VaultDto vaultDto) {
		User currentUser = userRepo.findById(jwt.getSubject());
		Optional<Vault> existingVault = vaultRepo.findByIdOptional(vaultId);
		final Vault vault;
		if (existingVault.isPresent()) {
			// load existing vault:
			vault = existingVault.get();
		} else {
			//if license is exceeded block vault creation, independent if the user is already sitting
			var usedSeats = effectiveVaultAccessRepo.countSeatOccupyingUsers();
			if (usedSeats > license.getEntitlements().seats()) {
				throw new PaymentRequiredException("Number of effective vault users exceeds available license seats");
			}
			// create new vault:
			vault = new Vault();
			vault.setId(vaultId);
			vault.setCreationTime(Instant.now().truncatedTo(ChronoUnit.MILLIS));
			// format and metadata file are fixed on creation:
			vault.setFormat(requireConsistentFormat(vaultDto));
			vault.setUvfMetadataFile(vaultDto.uvfMetadataFile);
		}
		// set regardless of whether vault is new or existing:
		vault.setName(vaultDto.name);
		vault.setDescription(vaultDto.description);
		var oldEmergencyKeyShares = vault.getEmergencyKeyShares().values();
		vault.setRequiredEmergencyKeyShares(vaultDto.requiredEmergencyKeyShares);
		vault.setEmergencyKeyShares(vaultDto.emergencyKeyShares);

		vaultRepo.persistAndFlush(vault); // trigger PersistenceException before we continue with

		// does this request update emergency key shares?
		if (!oldEmergencyKeyShares.containsAll(vaultDto.emergencyKeyShares.values())) {
			var emergencyAccessCouncilMembers = String.join("\", \"", vaultDto.emergencyKeyShares.keySet());
			var settings = """
					{ "requiredEmergencyKeyShares": %d, "emergencyCouncilMemberIds": ["%s"] }
					""".formatted(vaultDto.requiredEmergencyKeyShares, emergencyAccessCouncilMembers);
			eventLogger.logEmergencyAccessSetup(vault.getId(), currentUser.getId(), settings, request.remoteAddress().hostAddress());
		}

		if (existingVault.isEmpty()) {
			eventLogger.logVaultCreated(currentUser.getId(), vault.getId(), vault.getName(), vault.getDescription());
			var access = new VaultAccess();
			access.setVault(vault);
			access.setAuthority(currentUser);
			access.setRole(VaultAccess.Role.OWNER);
			vaultAccessRepo.persist(access);
			eventLogger.logVaultMemberAdded(currentUser.getId(), vaultId, currentUser.getId(), VaultAccess.Role.OWNER);
			vaultMembersJoinedEvent.fire(new VaultMembersJoined());
			return Response.created(URI.create(".")).contentLocation(URI.create(".")).entity(VaultDto.fromEntity(vault)).type(MediaType.APPLICATION_JSON).build();
		} else {
			eventLogger.logVaultUpdated(currentUser.getId(), vault.getId(), vault.getName(), vault.getDescription(), vault.isArchived());
			return Response.ok(VaultDto.fromEntity(vault), MediaType.APPLICATION_JSON).build();
		}
	}

	@DELETE
	@Path("/{vaultId}")
	@RolesAllowed("user")
	@VaultRole(VaultAccess.Role.OWNER) // may throw 403
	@Transactional
	@Operation(summary = "deletes a vault", description = "deletes the vault with the given id, including all memberships, access tokens and emergency access data")
	@APIResponse(responseCode = "204", description = "vault deleted")
	@APIResponse(responseCode = "403", description = "not a vault owner")
	public Response delete(@PathParam("vaultId") UUID vaultId) {
		var vault = vaultRepo.findById(vaultId); // should always be found, since @VaultRole filter would have triggered
		vaultRepo.delete(vault);
		return Response.noContent().build();
	}

	@POST
	@Path("/{vaultId}/claim-ownership")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_FORM_URLENCODED)
	@Transactional
	@Operation(summary = "claims ownership of a vault",
			description = "Assigns the OWNER role to the currently logged in user, who proofs this claim by sending a JWT signed with a private key held by users knowing the Vault Admin Password")
	@APIResponse(responseCode = "200", description = "ownership claimed successfully")
	@APIResponse(responseCode = "400", description = "incorrect proof")
	@APIResponse(responseCode = "404", description = "no such vault")
	@APIResponse(responseCode = "409", description = "owned by another user")
	public Response claimOwnership(@PathParam("vaultId") UUID vaultId, @FormParam("proof") @Valid @ValidJWS String proof) {
		User currentUser = userRepo.findById(jwt.getSubject());
		Vault vault = vaultRepo.findByIdOptional(vaultId).orElseThrow(NotFoundException::new);

		// if vault.authenticationPublicKey no longer exists, this vault has already been claimed by a different user
		var authPubKey = vault.getAuthenticationPublicKeyOptional().orElseThrow(() -> new ClientErrorException(Response.Status.CONFLICT));

		try {
			var verifier = JWT.require(Algorithm.ECDSA384(authPubKey))
					.acceptLeeway(30)
					.withClaimPresence("nbf")
					.withClaimPresence("exp")
					.withSubject(currentUser.getId())
					.withClaim("vaultId", vaultId.toString().toLowerCase())
					.build();
			verifier.verify(proof);
		} catch (JWTVerificationException e) {
			throw new BadRequestException("Invalid proof of ownership", e);
		}

		Optional<VaultAccess> existingAccess = vaultAccessRepo.findByIdOptional(new VaultAccess.Id(vaultId, currentUser.getId()));
		if (existingAccess.isPresent()) {
			var access = existingAccess.get();
			access.setRole(VaultAccess.Role.OWNER);
			vaultAccessRepo.persist(access);
			eventLogger.logVaultMemberUpdated(currentUser.getId(), vaultId, currentUser.getId(), VaultAccess.Role.OWNER);
		} else {
			var access = new VaultAccess();
			access.setVault(vault);
			access.setAuthority(currentUser);
			access.setRole(VaultAccess.Role.OWNER);
			vaultAccessRepo.persist(access);
			eventLogger.logVaultMemberAdded(currentUser.getId(), vaultId, currentUser.getId(), VaultAccess.Role.OWNER);
		}

		vault.setSalt(null);
		vault.setIterations(null);
		vault.setMasterkey(null);
		vault.setAuthenticationPrivateKey(null);
		vault.setAuthenticationPublicKey(null);
		vaultRepo.persist(vault);

		eventLogger.logVaultOwnershipClaimed(currentUser.getId(), vaultId);
		return Response.ok(VaultDto.fromEntity(vault), MediaType.APPLICATION_JSON).build();
	}

	// The format of a new vault is what the presence of a UVF metadata file implies. Clients may state it, but not contradict it.
	private static Vault.Format requireConsistentFormat(VaultDto vaultDto) {
		var impliedFormat = vaultDto.uvfMetadataFile == null ? Vault.Format.VAULT_FORMAT_8 : Vault.Format.UVF;
		if (vaultDto.format != null && vaultDto.format != impliedFormat) {
			throw new BadRequestException("Vault format %s contradicts the %s of a UVF metadata file.".formatted(vaultDto.format, vaultDto.uvfMetadataFile == null ? "absence" : "presence"));
		}
		return impliedFormat;
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record VaultDto(@JsonProperty("id") @NotNull UUID id,
						   @JsonProperty("name") @NoHtmlOrScriptChars @NotBlank String name,
						   @JsonProperty("creationTime") Instant creationTime,
						   @JsonProperty("description") @NoHtmlOrScriptChars @Nullable String description,
						   @JsonProperty("archived") boolean archived,
						   @JsonProperty("requiredEmergencyKeyShares") @Min(0) int requiredEmergencyKeyShares,
						   @JsonProperty("emergencyKeyShares") @NotNull Map<String, String> emergencyKeyShares,
						   @JsonProperty("format") Vault.@Nullable Format format, // always present in responses; in requests only considered when creating a vault, where it may be omitted
						   @JsonProperty("uvfMetadataFile") @Nullable String uvfMetadataFile,
						   // Legacy properties ("Vault Admin Password"):
						   @JsonProperty("masterkey") @OnlyBase64Chars @Nullable String masterkey, @JsonProperty("iterations") @Nullable Integer iterations, @JsonProperty("salt") @OnlyBase64Chars @Nullable String salt,
						   @JsonProperty("authPublicKey") @OnlyBase64Chars @Nullable String authPublicKey, @JsonProperty("authPrivateKey") @OnlyBase64Chars @Nullable String authPrivateKey
	) {

		public static VaultDto fromEntity(Vault entity) {
			return new VaultDto(entity.getId(), entity.getName(), entity.getCreationTime().truncatedTo(ChronoUnit.MILLIS), entity.getDescription(), entity.isArchived(), entity.getRequiredEmergencyKeyShares(), entity.getEmergencyKeyShares(),
					entity.getFormat(),
					// uvf:
					entity.getUvfMetadataFile(),
					// legacy properties:
					entity.getMasterkey(), entity.getIterations(), entity.getSalt(), entity.getAuthenticationPublicKey(), entity.getAuthenticationPrivateKey());
		}

	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record VaultDtoWithRole(
			@JsonProperty("id") UUID id,
			@JsonProperty("name") String name,
			@JsonProperty("description") @Nullable String description,
			@JsonProperty("archived") boolean archived,
			@JsonProperty("creationTime") Instant creationTime,
			@JsonProperty("role") VaultAccess.Role role
	) {
		public static VaultDtoWithRole from(Vault vault, VaultAccess.Role role) {
			return new VaultDtoWithRole(
					vault.getId(),
					vault.getName(),
					vault.getDescription(),
					vault.isArchived(),
					vault.getCreationTime().truncatedTo(ChronoUnit.MILLIS),
					role
			);
		}
	}
}
