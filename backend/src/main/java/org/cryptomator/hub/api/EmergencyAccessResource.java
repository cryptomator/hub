package org.cryptomator.hub.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.http.HttpServerRequest;
import org.jspecify.annotations.Nullable;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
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
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.cryptomator.hub.entities.EffectiveVaultAccess;
import org.cryptomator.hub.entities.EmergencyRecoveryProcess;
import org.cryptomator.hub.entities.RecoveredEmergencyKeyShares;
import org.cryptomator.hub.entities.Vault;
import org.cryptomator.hub.entities.VaultAccess;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.filters.VaultRole;
import org.cryptomator.hub.util.RawJson;
import org.cryptomator.hub.validation.ValidId;
import org.cryptomator.hub.validation.ValidJWE;
import org.cryptomator.hub.validation.ValidJWS;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Path("/emergency-access")
public class EmergencyAccessResource {

	private final EmergencyRecoveryProcess.Repository recoverProcessRepo;
	private final RecoveredEmergencyKeyShares.Repository recoveredKeySharesRepo;
	private final JsonWebToken jwt;
	private final Vault.Repository vaultRepo;
	private final EventLogger eventLogger;
	private final HttpServerRequest request; // @RequestScoped bean, injected as a client proxy resolving against the current request
	private final RecoveryApprovalVerifier approvalVerifier;
	private final EffectiveVaultAccess.Repository effectiveVaultAccessRepo;
	private final VaultService vaultService;
	private final ObjectMapper objectMapper;

	@Inject
	EmergencyAccessResource(EmergencyRecoveryProcess.Repository recoverProcessRepo, RecoveredEmergencyKeyShares.Repository recoveredKeySharesRepo, JsonWebToken jwt, Vault.Repository vaultRepo, EventLogger eventLogger, HttpServerRequest request, RecoveryApprovalVerifier approvalVerifier, EffectiveVaultAccess.Repository effectiveVaultAccessRepo, VaultService vaultService, ObjectMapper objectMapper) {
		this.approvalVerifier = approvalVerifier;
		this.effectiveVaultAccessRepo = effectiveVaultAccessRepo;
		this.vaultService = vaultService;
		this.objectMapper = objectMapper;
		this.recoverProcessRepo = recoverProcessRepo;
		this.recoveredKeySharesRepo = recoveredKeySharesRepo;
		this.jwt = jwt;
		this.vaultRepo = vaultRepo;
		this.eventLogger = eventLogger;
		this.request = request;
	}

	@PUT
	@Path("/{processId}")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "starts a new recovery process")
	@APIResponse(responseCode = "204", description = "process created")
	@APIResponse(responseCode = "400", description = "invalid request, e.g. missing required fields")
	@APIResponse(responseCode = "403", description = "current user is not a member of the vault's emergency access council")
	@Transactional
	public Response startRecovery(@PathParam("processId") UUID processId, @Valid RecoveryProcessDto dto) {
		var currentUser = jwt.getSubject();
		var vault = vaultRepo.findByIdOptional(dto.vaultId).orElseThrow(NotFoundException::new);
		if (!vault.getEmergencyKeyShares().containsKey(currentUser)) {
			// only current members of the vault's emergency access council may start a recovery process
			throw new ForbiddenException("User is not a member of the vault's emergency access council");
		}
		if (!dto.recoveredKeyShares.containsKey(currentUser)) {
			// the council member who starts the process must, by definition, be part of the process
			throw new BadRequestException("User is not a member of the recovery process");
		}
		if (dto.requiredKeyShares != vault.getRequiredEmergencyKeyShares()) {
			throw new BadRequestException("Required key shares do not match the vault's emergency access settings");
		}
		for (var keyShare : dto.recoveredKeyShares.entrySet()) {
			// each unrecovered key share must be a verbatim copy of the share stored for the vault, lest a malicious
			// process starter tricks approving council members into decrypting a ciphertext of the starter's choosing:
			var canonicalKeyShare = vault.getEmergencyKeyShares().get(keyShare.getKey());
			if (canonicalKeyShare == null || !canonicalKeyShare.equals(keyShare.getValue().unrecoveredKeyShare())) {
				throw new BadRequestException("Key share does not match the vault's emergency key share for member " + keyShare.getKey());
			}
		}

		var process = new EmergencyRecoveryProcess();
		process.setId(processId);
		process.setVaultId(dto.vaultId);
		process.setType(dto.type);
		process.setDetails(dto.details);
		process.setRequiredKeyShares(dto.requiredKeyShares);
		process.setProcessPublicKey(dto.processPublicKey);
		var keyShares = dto.recoveredKeyShares.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> {
			var memberId = e.getKey();
			var keyShareDto = e.getValue();
			var keyShareEntity = new RecoveredEmergencyKeyShares();
			keyShareEntity.setId(new RecoveredEmergencyKeyShares.Id(memberId, processId));
			keyShareEntity.setProcessPrivateKey(keyShareDto.processPrivateKey);
			keyShareEntity.setUnrecoveredKeyShare(keyShareDto.unrecoveredKeyShare);
			keyShareEntity.setRecoveredKeyShare(keyShareDto.recoveredKeyShare);
			keyShareEntity.setSignedProcessInfo(keyShareDto.signedProcessInfo);
			return keyShareEntity;
		}));
		process.setRecoveredKeyShares(keyShares);
		for (var keyShare : dto.recoveredKeyShares.entrySet()) {
			var memberId = keyShare.getKey();
			var recoveredKeyShare = keyShare.getValue().recoveredKeyShare();
			var signedProcessInfo = keyShare.getValue().signedProcessInfo();
			if (recoveredKeyShare == null && signedProcessInfo == null) {
				continue; // not approved yet
			}
			// only the starter can have approved the new process, and an approval consists of a recovered key share and a matching signature:
			if (!memberId.equals(currentUser) || recoveredKeyShare == null || !approvalVerifier.isValidApproval(process, memberId, signedProcessInfo)) {
				throw new BadRequestException("Invalid approval of the recovery process by member " + memberId);
			}
		}
		recoverProcessRepo.persist(process);

		// audit logging
		eventLogger.logEmergencyAccessRecoveryStarted(dto.vaultId, processId, currentUser, dto.type.name(), dto.details);
		var myKeyShare = keyShares.get(currentUser);
		assert myKeyShare != null; // as verified above, the user must be part of the process
		if (myKeyShare.getRecoveredKeyShare() != null) { // usually, this member also adds their key share immediately
			eventLogger.logEmergencyAccessRecoveryApproved(processId, currentUser, request.remoteAddress().hostAddress());
		}
		return Response.status(Response.Status.NO_CONTENT).build();
	}

	@POST
	@Path("/{processId}/recovered-key-shares")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "adds recovered key share")
	@APIResponse(responseCode = "204", description = "key share added")
	@APIResponse(responseCode = "400", description = "invalid request, e.g. missing required fields or a signed process info that does not match the process or the user's key")
	@APIResponse(responseCode = "404", description = "process not found or current user is not a member of it")
	@Transactional
	public Response addRecoveredKeyShare(@PathParam("processId") UUID processId, @Valid @NotNull RecoveredKeyShareDto dto) {
		var id = new RecoveredEmergencyKeyShares.Id(jwt.getSubject(), processId);

		var myKeyShare = recoveredKeySharesRepo.findById(id);
		if (myKeyShare == null) {
			throw new NotFoundException("Recovery process not found or user not part of emergency access council");
		}
		var process = recoverProcessRepo.findByIdOptional(processId).orElseThrow(NotFoundException::new);
		if (dto.recoveredKeyShare == null || !approvalVerifier.isValidApproval(process, jwt.getSubject(), dto.signedProcessInfo)) {
			throw new BadRequestException("Invalid approval of the recovery process");
		}

		myKeyShare.setRecoveredKeyShare(dto.recoveredKeyShare);
		myKeyShare.setSignedProcessInfo(dto.signedProcessInfo);
		recoveredKeySharesRepo.persist(myKeyShare);

		// audit logging
		eventLogger.logEmergencyAccessRecoveryApproved(processId, jwt.getSubject(), request.remoteAddress().hostAddress());

		return Response.status(Response.Status.NO_CONTENT).build();
	}

	@POST
	@Path("/{processId}/complete-permission-change")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "completes a recovery process changing the permissions of a vault",
			description = "Atomically replaces the direct members of the vault with the ones stated in the approved process, stores the given access tokens and deletes the process. "
					+ "For a UVF vault, the vault.uvf file is replaced as well and all previous access tokens are deleted, as the recovered vault has new key material.")
	@APIResponse(responseCode = "204", description = "process completed")
	@APIResponse(responseCode = "400", description = "invalid request, not a process of this type, or the presence of UVF metadata contradicts the vault format")
	@APIResponse(responseCode = "402", description = "number of licensed seats would be exceeded")
	@APIResponse(responseCode = "403", description = "current user is not a member of the process, or the process is not approved by the required number of its members (including the current user)")
	@APIResponse(responseCode = "404", description = "process or at least one user not found")
	@APIResponse(responseCode = "409", description = "the request is based on an outdated state: the stored vault.uvf file is not the one the new one is based on, or an access token is meant for a user who has no access under the new permissions. Nothing has been changed.")
	@Transactional
	public Response completePermissionChange(@PathParam("processId") UUID processId, @Valid @NotNull PermissionChangeCompletionDto dto) {
		var process = requireApprovedProcess(processId, EmergencyRecoveryProcess.Type.CHANGE_PERMISSIONS, dto.signedProcessInfo);
		var vault = vaultRepo.findByIdOptional(process.getVaultId()).orElseThrow(NotFoundException::new);
		var isUvf = vault.getFormat() == Vault.Format.UVF;
		if (isUvf != (dto.uvfMetadata != null)) {
			throw new BadRequestException("UVF metadata is required for UVF vaults and must be omitted for other vaults.");
		} else if (isUvf && dto.accessTokens.isEmpty()) {
			throw new BadRequestException("Access tokens are required, as replacing the UVF metadata invalidates all existing ones.");
		}

		// only the approved change is applied, the client has no say in the new members:
		var details = parseDetails(process, PermissionChangeDetails.class);
		var memberRoles = new HashMap<String, VaultAccess.Role>();
		Objects.requireNonNullElse(details.newMemberIds, List.<String>of()).forEach(id -> memberRoles.put(id, VaultAccess.Role.MEMBER));
		Objects.requireNonNullElse(details.newOwnerIds, List.<String>of()).forEach(id -> memberRoles.put(id, VaultAccess.Role.OWNER));
		vaultService.replaceMembers(vault, memberRoles);
		if (dto.uvfMetadata != null) {
			vaultService.replaceUvfMetadata(vault, dto.uvfMetadata.previousUvfMetadataFileDigest, dto.uvfMetadata.uvfMetadataFile);
		}

		recoverProcessRepo.flush(); // effective access is determined by a view, which only knows what has been written to the database
		var recipientIds = dto.accessTokens.keySet();
		if (!effectiveVaultAccessRepo.findAuthorityIdsWithAccess(vault.getId(), recipientIds).containsAll(recipientIds)) {
			throw new ClientErrorException("Access tokens must only be granted to users having access under the new permissions.", Response.Status.CONFLICT);
		}
		vaultService.grantAccessTokens(vault, dto.accessTokens, false);

		completeProcess(process);
		return Response.noContent().build();
	}

	@POST
	@Path("/{processId}/complete-council-change")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_JSON)
	@Operation(summary = "completes a recovery process changing the emergency access council of a vault",
			description = "Atomically replaces the emergency key shares of the vault with the given ones, sets the number of required key shares as stated in the approved process and deletes the process.")
	@APIResponse(responseCode = "204", description = "process completed")
	@APIResponse(responseCode = "400", description = "invalid request or not a process of this type")
	@APIResponse(responseCode = "403", description = "current user is not a member of the process, or the process is not approved by the required number of its members (including the current user)")
	@APIResponse(responseCode = "404", description = "process not found")
	@APIResponse(responseCode = "409", description = "the given key shares are not meant for exactly the council members stated in the approved process. Nothing has been changed.")
	@Transactional
	public Response completeCouncilChange(@PathParam("processId") UUID processId, @Valid @NotNull CouncilChangeCompletionDto dto) {
		var process = requireApprovedProcess(processId, EmergencyRecoveryProcess.Type.COUNCIL_CHANGE, dto.signedProcessInfo);
		var vault = vaultRepo.findByIdOptional(process.getVaultId()).orElseThrow(NotFoundException::new);

		// only the approved change is applied, the client merely contributes the key shares:
		var details = parseDetails(process, CouncilChangeDetails.class);
		var newCouncilMemberIds = Set.copyOf(Objects.requireNonNullElse(details.newCouncilMemberIds, List.<String>of()));
		if (!newCouncilMemberIds.equals(dto.emergencyKeyShares.keySet())) {
			throw new ClientErrorException("Key shares must be given for exactly the council members stated in the approved process.", Response.Status.CONFLICT);
		}
		vaultService.replaceEmergencyKeyShares(vault, details.newRequiredKeyShares, dto.emergencyKeyShares);

		completeProcess(process);
		return Response.noContent().build();
	}

	/**
	 * Loads a recovery process that the current user may complete.
	 *
	 * @param processId         ID of the process
	 * @param type              the type the process must have
	 * @param signedProcessInfo the current user's approval of the process
	 * @return the process, approved by the required number of its members
	 * @throws NotFoundException   if there is no such process
	 * @throws ForbiddenException  if the current user is not a member of the process or the process lacks approvals
	 * @throws BadRequestException if the process is of a different type
	 */
	private EmergencyRecoveryProcess requireApprovedProcess(UUID processId, EmergencyRecoveryProcess.Type type, String signedProcessInfo) {
		var process = recoverProcessRepo.findByIdOptional(processId).orElseThrow(NotFoundException::new);
		approvalVerifier.requireApprovalThreshold(process, jwt.getSubject(), signedProcessInfo);
		if (process.getType() != type) {
			throw new BadRequestException("Recovery process is of type " + process.getType());
		}
		return process;
	}

	// The details have been stored as sent by the process's starter. If they turn out to be unusable, the process can only be aborted.
	private <T> T parseDetails(EmergencyRecoveryProcess process, Class<T> type) {
		try {
			var details = process.getDetails() == null ? null : objectMapper.readValue(process.getDetails(), type);
			if (details != null) {
				return details;
			}
		} catch (JsonProcessingException _) {
			// treated like missing details
		}
		throw new ClientErrorException("Recovery process has no valid details.", Response.Status.CONFLICT);
	}

	private void completeProcess(EmergencyRecoveryProcess process) {
		recoverProcessRepo.delete(process);
		eventLogger.logEmergencyAccessRecoveryCompleted(process.getId(), jwt.getSubject(), request.remoteAddress().hostAddress());
	}

	@DELETE
	@Path("/{processId}/abort")
	@RolesAllowed("user")
	@Operation(summary = "aborts an existing recovery process")
	@APIResponse(responseCode = "204")
	@APIResponse(responseCode = "404")
	@Transactional
	public Response abort(@PathParam("processId") UUID processId) {
		var currentUserId = jwt.getSubject();
		var process = recoverProcessRepo.findByIdOptional(processId).orElseThrow(NotFoundException::new);
		if (process.getRecoveredKeyShares().containsKey(currentUserId) || vaultRepo.findById(process.getVaultId()).getEmergencyKeyShares().containsKey(currentUserId)) {
			eventLogger.logEmergencyAccessRecoveryAborted(process.getVaultId(), processId, currentUserId, request.remoteAddress().hostAddress());
			recoverProcessRepo.delete(process);
			return Response.noContent().build();
		} else {
			throw new ForbiddenException();
		}
	}

	@GET
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "finds all recovery processes for vaults recoverable by the current user")
	@APIResponse(responseCode = "200")
	@Transactional
	public List<RecoveryProcessDto> findAllForRecoverableVaults() {
		var currentUser = jwt.getSubject();
		return recoverProcessRepo.findByCouncilMemberOrProcessMember(currentUser).map(RecoveryProcessDto::fromEntity).toList();
	}

	@GET
	@Path("/{vaultId}")
	@RolesAllowed("user")
	@VaultRole(value = {}, bypassForEmergencyAccess = true)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "finds an existing recovery process")
	@APIResponse(responseCode = "200")
	@Transactional
	public List<RecoveryProcessDto> findByVaultId(@PathParam("vaultId") UUID vaultId) {
		return recoverProcessRepo.findByVaultId(vaultId).map(RecoveryProcessDto::fromEntity).toList();
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record RecoveryProcessDto(
			@JsonProperty("id") @NotNull UUID id,
			@JsonProperty("vaultId") @NotNull UUID vaultId,
			@JsonProperty("type") @NotNull EmergencyRecoveryProcess.Type type,
			@JsonProperty("details") @RawJson @Nullable String details,
			@JsonProperty("requiredKeyShares") @Min(2) int requiredKeyShares,
			@JsonProperty("processPublicKey") @NotNull String processPublicKey,
			@JsonProperty("recoveredKeyShares") @NotEmpty Map<String, RecoveredKeyShareDto> recoveredKeyShares) {

		public static RecoveryProcessDto fromEntity(EmergencyRecoveryProcess entity) {
			var keyShareDtos = entity.getRecoveredKeyShares().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> RecoveredKeyShareDto.fromEntity(e.getValue())));
			return new RecoveryProcessDto(
					entity.getId(),
					entity.getVaultId(),
					entity.getType(),
					entity.getDetails(),
					entity.getRequiredKeyShares(),
					entity.getProcessPublicKey(),
					keyShareDtos
			);
		}
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record RecoveredKeyShareDto(@JsonProperty("processPrivateKey") @ValidJWE String processPrivateKey, @JsonProperty("unrecoveredKeyShare") @ValidJWE String unrecoveredKeyShare,
									   @JsonProperty("recoveredKeyShare") @ValidJWE @Nullable String recoveredKeyShare, @JsonProperty("signedProcessInfo") @ValidJWS @Nullable String signedProcessInfo) {

		public static RecoveredKeyShareDto fromEntity(RecoveredEmergencyKeyShares entity) {
			return new RecoveredKeyShareDto(entity.getProcessPrivateKey(), entity.getUnrecoveredKeyShare(), entity.getRecoveredKeyShare(), entity.getSignedProcessInfo());
		}
	}

	/**
	 * Completion of a {@link EmergencyRecoveryProcess.Type#CHANGE_PERMISSIONS CHANGE_PERMISSIONS} process.
	 *
	 * @param signedProcessInfo the completing user's approval of the process
	 * @param accessTokens      access tokens by user ID, for users having access under the new permissions
	 * @param uvfMetadata       the new {@code vault.uvf} file, if and only if the vault is a UVF vault
	 */
	@RegisterForReflection // part of the REST API (de)serialized by Jackson; explicit, as the native image is not covered by tests
	public record PermissionChangeCompletionDto(@JsonProperty("signedProcessInfo") @NotNull @ValidJWS String signedProcessInfo,
												@JsonProperty("accessTokens") @NotNull Map<@ValidId String, @ValidJWE String> accessTokens,
												@JsonProperty("uvfMetadata") @Valid @Nullable UvfMetadataDto uvfMetadata) {
	}

	/**
	 * A new {@code vault.uvf} file replacing the stored one.
	 *
	 * @param previousUvfMetadataFileDigest SHA-256 digest (base64url, no padding) of the {@code vault.uvf} file the new one is based on
	 * @param uvfMetadataFile               the new {@code vault.uvf} file
	 */
	@RegisterForReflection // part of the REST API (de)serialized by Jackson; explicit, as the native image is not covered by tests
	public record UvfMetadataDto(@JsonProperty("previousUvfMetadataFileDigest") @NotBlank String previousUvfMetadataFileDigest,
								 @JsonProperty("uvfMetadataFile") @NotBlank String uvfMetadataFile) {
	}

	/**
	 * Completion of a {@link EmergencyRecoveryProcess.Type#COUNCIL_CHANGE COUNCIL_CHANGE} process.
	 *
	 * @param signedProcessInfo  the completing user's approval of the process
	 * @param emergencyKeyShares the new emergency key shares by council member ID
	 */
	@RegisterForReflection // part of the REST API (de)serialized by Jackson; explicit, as the native image is not covered by tests
	public record CouncilChangeCompletionDto(@JsonProperty("signedProcessInfo") @NotNull @ValidJWS String signedProcessInfo,
											 @JsonProperty("emergencyKeyShares") @NotEmpty Map<@ValidId String, @ValidJWE String> emergencyKeyShares) {
	}

	// details of a CHANGE_PERMISSIONS process, as defined by the frontend
	@RegisterForReflection // deserialized by Jackson; explicit, as the native image is not covered by tests
	record PermissionChangeDetails(@JsonProperty("newOwnerIds") @Nullable List<String> newOwnerIds, @JsonProperty("newMemberIds") @Nullable List<String> newMemberIds) {
	}

	// details of a COUNCIL_CHANGE process, as defined by the frontend
	@RegisterForReflection // deserialized by Jackson; explicit, as the native image is not covered by tests
	record CouncilChangeDetails(@JsonProperty("newCouncilMemberIds") @Nullable List<String> newCouncilMemberIds, @JsonProperty("newRequiredKeyShares") int newRequiredKeyShares) {
	}

}