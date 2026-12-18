package org.cryptomator.hub.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.cryptomator.hub.entities.Group;
import org.cryptomator.hub.entities.PublicJwk;
import org.cryptomator.hub.entities.User;
import org.cryptomator.hub.entities.VaultAccess;
import org.jspecify.annotations.Nullable;

public final class MemberDto extends AuthorityDto {

	@JsonProperty("encryptionPublicKey")
	public final @Nullable PublicJwk encryptionPublicKey;
	@JsonProperty("signingPublicKey")
	public final @Nullable PublicJwk signingPublicKey;
	@JsonProperty("vaultRole")
	public final VaultAccess.Role role;
	@JsonProperty("memberSize")
	public final @Nullable Integer memberSize;

	MemberDto(@JsonProperty("id") String id, @JsonProperty("type") Type type, @JsonProperty("name") String name, @JsonProperty("pictureUrl") @Nullable String pictureUrl, @JsonProperty("encryptionPublicKey") @Nullable PublicJwk encryptionPublicKey, @JsonProperty("signingPublicKey") @Nullable PublicJwk signingPublicKey, @JsonProperty("vaultRole") VaultAccess.Role role, @JsonProperty("memberSize") @Nullable Integer memberSize) {
		super(id, type, name, pictureUrl);
		this.encryptionPublicKey = encryptionPublicKey;
		this.signingPublicKey = signingPublicKey;
		this.role = role;
		this.memberSize = memberSize;
	}

	public static MemberDto fromEntity(User user, VaultAccess.Role role) {
		return new MemberDto(user.getId(), Type.USER, user.getName(), user.getPictureUrl(), user.getEncryptionPublicKey(), user.getSigningPublicKey(), role, null);
	}

	public static MemberDto fromEntity(Group group, VaultAccess.Role role) {
		return new MemberDto(group.getId(), Type.GROUP, group.getName(), group.getPictureUrl(), null, null, role, group.getMemberSize());
	}

}