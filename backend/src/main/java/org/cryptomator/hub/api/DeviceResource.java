package org.cryptomator.hub.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jspecify.annotations.Nullable;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.persistence.NoResultException;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.cryptomator.hub.entities.Device;
import org.cryptomator.hub.entities.LegacyAccessToken;
import org.cryptomator.hub.entities.LegacyDevice;
import org.cryptomator.hub.entities.PublicJwk;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.entities.events.EventLogger;
import org.cryptomator.hub.entities.events.VaultKeyRetrievedEvent;
import org.cryptomator.hub.validation.NoHtmlOrScriptChars;
import org.cryptomator.hub.validation.ValidId;
import org.cryptomator.hub.validation.ValidJWE;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.hibernate.exception.ConstraintViolationException;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.NoCache;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

@Path("/devices")
public class DeviceResource {

	private static final Logger LOG = Logger.getLogger(DeviceResource.class);

	private final EventLogger eventLogger;
	private final User.Repository userRepo;
	private final Device.Repository deviceRepo;
	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	private final LegacyAccessToken.Repository legacyAccessTokenRepo;
	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	private final LegacyDevice.Repository legacyDeviceRepo;
	private final JsonWebToken jwt;

	@Inject
	@SuppressWarnings("removal")
	DeviceResource(EventLogger eventLogger, User.Repository userRepo, Device.Repository deviceRepo, LegacyAccessToken.Repository legacyAccessTokenRepo, LegacyDevice.Repository legacyDeviceRepo, JsonWebToken jwt) {
		this.eventLogger = eventLogger;
		this.userRepo = userRepo;
		this.deviceRepo = deviceRepo;
		this.legacyAccessTokenRepo = legacyAccessTokenRepo;
		this.legacyDeviceRepo = legacyDeviceRepo;
		this.jwt = jwt;
	}

	@GET
	@Path("/")
	@RolesAllowed("admin")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "lists all devices matching the given ids", description = "lists for each id in the list its corresponding device. Ignores all id's where a device cannot be found")
	@APIResponse(responseCode = "200")
	public List<DeviceDto> getSome(@QueryParam("ids") List<String> deviceIds) {
		return deviceRepo.findAllInList(deviceIds).map(DeviceDto::fromEntity).toList();
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@GET
	@Path("/legacy-devices")
	@RolesAllowed("admin")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "lists all legacy devices matching the given ids", description = "lists for each id in the list its corresponding legacy device. Ignores all id's where a device cannot be found")
	@APIResponse(responseCode = "200")
	public List<DeviceDto> getSomeLegacy(@QueryParam("ids") List<String> deviceIds) {
		return legacyDeviceRepo.findAllInList(deviceIds).map(DeviceDto::fromEntity).toList();
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@GET
	@Path("/has-legacy-devices")
	@RolesAllowed("admin")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "checks if any user has legacy devices")
	@APIResponse(responseCode = "200")
	public boolean hasAnyLegacyDevices() {
		return legacyDeviceRepo.existsAny();
	}

	@PUT
	@Path("/{deviceId}")
	@RolesAllowed("user")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "creates or updates a device", description = "the device will be owned by the currently logged-in user")
	@APIResponse(responseCode = "201", description = "Device created or updated")
	@APIResponse(responseCode = "409", description = "Device ID belongs to another user, or device key already exists")
	public Response createOrUpdate(@Valid @NotNull DeviceDto dto, @PathParam("deviceId") @ValidId String deviceId) {
		Device device;
		try {
			device = deviceRepo.findByIdAndUser(deviceId, jwt.getSubject());
		} catch (NoResultException _) {
			device = new Device();
			device.setId(deviceId);
			device.setOwner(userRepo.findById(jwt.getSubject()));
			device.setCreationTime(Instant.now().truncatedTo(ChronoUnit.MILLIS));
			device.setType(dto.type != null ? dto.type : Device.Type.DESKTOP); // default to desktop for backwards compatibilit);

			var legacyDevice = legacyDeviceRepo.findById(deviceId);
			if (legacyDevice != null) {
				if (!legacyDevice.getOwner().getId().equals(jwt.getSubject())) {
					throw new ClientErrorException("Device ID is already in use by another user", Response.Status.CONFLICT);
				}
				legacyDeviceRepo.delete(legacyDevice);
				LOG.info("Deleted Legacy Device during re-registration of Device " + deviceId);
			}
		}
		UsersResource.requireAlg(dto.publicKey, PublicJwk.ECDH_ES_A256KW);
		device.setName(dto.name);
		device.setPublickey(dto.publicKey);
		device.setUserPrivateKeys(dto.userPrivateKeys);

		try {
			deviceRepo.persistAndFlush(device);
			eventLogger.logDeviceRegistered(jwt.getSubject(), deviceId, device.getName(), device.getType());
			return Response.created(URI.create(".")).build();
		} catch (ConstraintViolationException e) {
			throw new ClientErrorException(Response.Status.CONFLICT, e);
		}
	}

	@GET
	@Path("/{deviceId}")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@NoCache
	@Transactional
	@Operation(summary = "get the device", description = "the device must be owned by the currently logged-in user")
	@APIResponse(responseCode = "200", description = "Device found")
	@APIResponse(responseCode = "404", description = "Device not found or owned by a different user")
	public DeviceDto get(@PathParam("deviceId") @ValidId String deviceId) {
		try {
			Device device = deviceRepo.findByIdAndUser(deviceId, jwt.getSubject());
			return DeviceDto.fromEntity(device);
		} catch (NoResultException e) {
			throw new NotFoundException(e);
		}
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	@GET
	@Path("/{deviceId}/legacy-access-tokens")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@NoCache
	@Transactional
	@Operation(summary = "list legacy access tokens", description = "get all legacy access tokens for this device ({vault1: token1, vault1: token2, ...}). The device must be owned by the currently logged-in user")
	@APIResponse(responseCode = "200")
	public Map<UUID, String> getLegacyAccessTokens(@PathParam("deviceId") @ValidId String deviceId) {
		return legacyAccessTokenRepo.getByDeviceAndOwner(deviceId, jwt.getSubject())
				.collect(Collectors.toMap(token -> token.getId().vaultId(), LegacyAccessToken::getJwe));
	}

	@DELETE
	@Path("/{deviceId}")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "removes a device", description = "the device will be only be removed if the current user is the owner")
	@APIResponse(responseCode = "204", description = "device removed")
	@APIResponse(responseCode = "404", description = "device not found with current user")
	public Response remove(@PathParam("deviceId") @ValidId String deviceId) {
		return remove(deviceId, false);
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@DELETE
	@Path("/{deviceId}/legacy-device")
	@RolesAllowed("user")
	@Produces(MediaType.APPLICATION_JSON)
	@Transactional
	@Operation(summary = "removes a legacy device", description = "the legacy device will be only be removed if the current user is the owner")
	@APIResponse(responseCode = "204", description = "legacy device removed")
	@APIResponse(responseCode = "404", description = "legacy device not found with current user")
	public Response removeLegacyDevice(@PathParam("deviceId") @ValidId String deviceId) {
		return remove(deviceId, true);
	}

	@SuppressWarnings("removal")
	private Response remove(String deviceId, boolean legacyDevice) {
		User currentUser = userRepo.findById(jwt.getSubject());
		boolean removed = legacyDevice
				? remove(deviceId, currentUser, legacyDeviceRepo::findByIdOptional, legacyDeviceRepo::delete, LegacyDevice::getOwner)
				: remove(deviceId, currentUser, deviceRepo::findByIdOptional, deviceRepo::delete, Device::getOwner);
		if (removed) {
			eventLogger.logDeviceRemoved(jwt.getSubject(), deviceId);
			return Response.status(Response.Status.NO_CONTENT).build();
		} else {
			return Response.status(Response.Status.NOT_FOUND).build();
		}
	}

	private <T> boolean remove(String deviceId, User currentUser, Function<String, Optional<T>> findById, Consumer<T> delete, Function<T, User> getOwner) {
		Optional<T> maybeDevice = findById.apply(deviceId);
		if (maybeDevice.isPresent() && currentUser.equals(getOwner.apply(maybeDevice.get()))) {
			delete.accept(maybeDevice.get());
			return true;
		}
		return false;
	}

	/**
	 * Reads the public key of a device, which released apps still send as base64-encoded SubjectPublicKeyInfo instead of a JWK.
	 *
	 * @deprecated to be removed in Hub 3.0.0, from when on a device's key is only accepted as JWK
	 */
	@Deprecated(since = "2.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	@RegisterForReflection // instantiated by Jackson; explicit, as the native image is not covered by tests
	static class DeviceKeyDeserializer extends JsonDeserializer<PublicJwk> {

		@Override
		public PublicJwk deserialize(JsonParser parser, DeserializationContext ctx) throws IOException {
			if (!parser.hasToken(JsonToken.VALUE_STRING)) {
				return ctx.readValue(parser, PublicJwk.class);
			}
			var spki = parser.getText();
			try {
				return PublicJwk.fromSpki(spki, PublicJwk.ECDH_ES_A256KW);
			} catch (IllegalArgumentException _) {
				throw ctx.weirdStringException(spki, PublicJwk.class, "not a P-384 public key");
			}
		}

	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record DeviceDto(@JsonProperty("id") @ValidId String id,
							@JsonProperty("name") @NoHtmlOrScriptChars @NotBlank String name,
							@JsonProperty("type") Device.Type type,
							@JsonProperty("publicKey") @JsonDeserialize(using = DeviceKeyDeserializer.class) @NotNull PublicJwk publicKey,
							@JsonProperty("userPrivateKey") @NotNull @ValidJWE String userPrivateKeys, // singular name for history reasons (don't break client compatibility)
							@JsonProperty("owner") @ValidId String ownerId,
							@JsonProperty("creationTime") Instant creationTime,
							@JsonProperty("lastIpAddress") @Nullable String lastIpAddress,
							@JsonProperty("lastAccessTime") @Nullable Instant lastAccessTime,
							@JsonProperty("legacyDevice") boolean legacyDevice) {

		public static DeviceDto fromEntity(Device entity) {
			return new DeviceDto(entity.getId(), entity.getName(), entity.getType(), entity.getPublickey(), entity.getUserPrivateKeys(), entity.getOwner().getId(), entity.getCreationTime().truncatedTo(ChronoUnit.MILLIS), entity.getLastIpAddress(), entity.getLastAccessTime(), false);
		}

		/**
		 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
		 */
		@Deprecated(since = "1.3.0", forRemoval = true)
		@SuppressWarnings("removal")
		public static DeviceDto fromEntity(LegacyDevice entity) {
			return new DeviceDto(entity.getId(), entity.getName(), entity.getType(), null /* publicKey: legacy devices are listed without their key, which is not stored as JWK */, null /* userPrivateKeys: intentionally null — legacy devices have none; the @NotNull only guards deserialization */, entity.getOwner().getId(), entity.getCreationTime().truncatedTo(ChronoUnit.MILLIS), null, null, true);
		}

		/**
		 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
		 */
		@Deprecated(since = "1.3.0", forRemoval = true)
		@SuppressWarnings("removal")
		public static DeviceDto fromEntity(LegacyDevice d,@Nullable VaultKeyRetrievedEvent event) {
			var lastIpAddress = (event != null) ? event.getIpAddress() : null;
			var lastAccessTime = (event != null) ? event.getTimestamp() : null;
			return new DeviceResource.DeviceDto(d.getId(), d.getName(), d.getType(), null /* publicKey: legacy devices are listed without their key, which is not stored as JWK */, null /* userPrivateKeys: intentionally null — legacy devices have none; the @NotNull only guards deserialization */, d.getOwner().getId(), d.getCreationTime().truncatedTo(ChronoUnit.MILLIS), lastIpAddress, lastAccessTime, true);
		}

	}

	public record LegacyAccessTokenDto(@JsonProperty("vaultId") UUID vaultId, @JsonProperty("token") String token) {
	}
}
