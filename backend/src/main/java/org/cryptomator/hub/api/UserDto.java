package org.cryptomator.hub.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.NotNull;
import org.cryptomator.hub.entities.PublicJwk;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.validation.ValidJWE;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

public final class UserDto extends AuthorityDto {

	private final String email;
	private final @Nullable String firstName;
	private final @Nullable String lastName;
	private final @Nullable String language;
	private final boolean enabled;
	private final @Nullable Boolean onboardingCompleted;
	private final Set<DeviceResource.DeviceDto> devices;
	private final @Nullable PublicJwk encryptionPublicKey;
	private final @Nullable PublicJwk signingPublicKey;
	private final @Nullable String privateKeys;
	private final @Nullable String setupCode;

	@JsonCreator
	public UserDto(
			@JsonProperty("id") @NotNull String id,
			@JsonProperty("name") @NotNull String name,
			@JsonProperty("pictureUrl") @Nullable String pictureUrl,
			@JsonProperty("email") @NotNull String email,
			@JsonProperty("firstName") @Nullable String firstName,
			@JsonProperty("lastName") @Nullable String lastName,
			@JsonProperty("language") @Nullable String language,
			@JsonProperty("enabled") boolean enabled,
			@JsonProperty("onboardingCompleted") @Nullable Boolean onboardingCompleted,
			@JsonProperty("devices") Set<DeviceResource.DeviceDto> devices,
			@Nullable @JsonProperty("encryptionPublicKey") PublicJwk encryptionPublicKey,
			@Nullable @JsonProperty("signingPublicKey") PublicJwk signingPublicKey,
			// Accept either "privateKeys" or the legacy "privateKey" on input
			@Nullable @JsonProperty("privateKeys") @ValidJWE String privateKeys,
			@Nullable @JsonProperty("privateKey") @ValidJWE String privateKey,
			@Nullable @JsonProperty("setupCode") @ValidJWE String setupCode) {
		super(id, Type.USER, name, pictureUrl);
		this.email = email;
		this.firstName = firstName;
		this.lastName = lastName;
		this.language = language;
		this.enabled = enabled;
		this.onboardingCompleted = onboardingCompleted;
		this.devices = devices;
		this.encryptionPublicKey = encryptionPublicKey;
		this.signingPublicKey = signingPublicKey;
		this.privateKeys = privateKeys != null ? privateKeys : privateKey;
		this.setupCode = setupCode;
	}

	public UserDto(
			String id,
			String name,
			@Nullable String pictureUrl,
			String email,
			@Nullable String firstName,
			@Nullable String lastName,
			@Nullable String language,
			boolean enabled,
			@Nullable Boolean onboardingCompleted,
			Set<DeviceResource.DeviceDto> devices,
			@Nullable PublicJwk encryptionPublicKey,
			@Nullable PublicJwk signingPublicKey,
			@Nullable String privateKeys,
			@Nullable String setupCode) {
		this(id, name, pictureUrl, email, firstName, lastName, language, enabled, onboardingCompleted, devices, encryptionPublicKey, signingPublicKey, privateKeys, privateKeys, setupCode);
	}

	@JsonProperty("email")
	public String getEmail() {
		return email;
	}

	@JsonProperty("firstName")
	public @Nullable String getFirstName() {
		return firstName;
	}

	@JsonProperty("lastName")
	public @Nullable String getLastName() {
		return lastName;
	}

	@JsonProperty("language")
	public @Nullable String getLanguage() {
		return language;
	}

	@JsonProperty("enabled")
	public boolean isEnabled() {
		return enabled;
	}

	@JsonProperty("onboardingCompleted")
	public @Nullable Boolean getOnboardingCompleted() {
		return onboardingCompleted;
	}

	@JsonProperty("devices")
	public Set<DeviceResource.DeviceDto> getDevices() {
		return devices;
	}

	@JsonProperty("encryptionPublicKey")
	public @Nullable PublicJwk getEncryptionPublicKey() {
		return encryptionPublicKey;
	}

	@JsonProperty("signingPublicKey")
	public @Nullable PublicJwk getSigningPublicKey() {
		return signingPublicKey;
	}

	/**
	 * Gets the encryption key in the format used before keys were exchanged as JWKs. Released apps read it when registering a device.
	 *
	 * @return the encryption key as base64-encoded SubjectPublicKeyInfo
	 * @deprecated to be removed in Hub 3.0.0, use {@link #getEncryptionPublicKey()}
	 */
	@Deprecated(forRemoval = true)
	@SuppressWarnings("removal")
	@JsonProperty(value = "publicKey", access = JsonProperty.Access.READ_ONLY)
	public @Nullable String getPublicKey() {
		return encryptionPublicKey == null ? null : encryptionPublicKey.toSpki();
	}

	@JsonProperty("privateKeys")
	public @Nullable String getPrivateKeys() {
		return privateKeys;
	}

	/**
	 * Same as {@link #privateKeys}, kept for compatibility purposes
	 *
	 * @deprecated to be removed in Hub 2.0.0, tracked in <a href="https://github.com/cryptomator/hub/issues/316">#316</a>
	 */
	@Deprecated(forRemoval = true)
	@JsonProperty("privateKey")
	public @Nullable String getPrivateKey() {
		return privateKeys;
	}

	@JsonProperty("setupCode")
	public @Nullable String getSetupCode() {
		return setupCode;
	}

	public static UserDto fromEntity(User user, Set<DeviceResource.DeviceDto> devices) {
		return new UserDto(
				user.getId(),
				user.getName(),
				user.getPictureUrl(),
				user.getEmail(),
				user.getFirstName(),
				user.getLastName(),
				user.getLanguage(),
				user.isEnabled(),
				user.isOnboardingCompleted(),
				devices,
				user.getEncryptionPublicKey(),
				user.getSigningPublicKey(),
				user.getPrivateKeys(),
				user.getSetupCode());
	}

	public static UserDto justPublicInfo(User user) {
		return justPublicInfo(user, null);
	}

	public static UserDto detailedInfo(User user) {
		return justPublicInfo(user, user.isOnboardingCompleted());
	}

	private static UserDto justPublicInfo(User user, @Nullable Boolean onboardingCompleted) {
		return new UserDto(
				user.getId(),
				user.getName(),
				user.getPictureUrl(),
				user.getEmail(),
				user.getFirstName(),
				user.getLastName(),
				user.getLanguage(),
				user.isEnabled(),
				onboardingCompleted,
				Set.of(),
				user.getEncryptionPublicKey(),
				user.getSigningPublicKey(),
				null,
				null);
	}

	public WithCounts withCounts(long groupsCount, long vaultsCount, long devicesCount) {
		return new WithCounts(
				this,
				devicesCount,
				groupsCount,
				vaultsCount);
	}

	public WithDetails withDetails(List<GroupDto> groups, List<VaultResource.VaultDtoWithRole> accessibleVaults, Set<DeviceResource.DeviceDto> devices, Set<DeviceResource.DeviceDto> legacyDevices, Set<String> realmRoles) {
		return new WithDetails(
				this,
				groups,
				accessibleVaults,
				devices,
				legacyDevices,
				realmRoles);
	}

	public record WithCounts(
			@JsonUnwrapped UserDto user,
			@JsonProperty("devicesCount") long devicesCount,
			@JsonProperty("groupsCount") long groupsCount,
			@JsonProperty("accessibleVaultCount") long accessibleVaultCount
	) {
	}

	public record WithDetails(
			@JsonUnwrapped UserDto user,
			@JsonProperty("groups") List<GroupDto> groups,
			@JsonProperty("accessibleVaults") List<VaultResource.VaultDtoWithRole> accessibleVaults,
			@JsonProperty("devices") Set<DeviceResource.DeviceDto> devices,
			@JsonProperty("legacyDevices") Set<DeviceResource.DeviceDto> legacyDevices,
			@JsonProperty("realmRoles") Set<String> realmRoles
	) {
	}
}
