package org.cryptomator.hub.entities;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.NamedQuery;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.transaction.Transactional;
import org.hibernate.annotations.Immutable;
import org.jspecify.annotations.Nullable;

import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.ECPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
import java.util.stream.Stream;

@Entity
@Table(name = "vault")
@NamedQuery(name = "Vault.accessibleByUser",
		query = """
				SELECT DISTINCT v
				FROM Vault v
				INNER JOIN EffectiveVaultAccess a ON a.id.vaultId = v.id AND a.id.authorityId = :userId
				""")
@NamedQuery(name = "Vault.accessibleByUserAndRole",
		query = """
				SELECT DISTINCT v
				FROM Vault v
				INNER JOIN EffectiveVaultAccess a ON a.id.vaultId = v.id AND a.id.authorityId = :userId
				WHERE a.id.role = :role
				""")
@NamedQuery(name = "Vault.recoverableByUser",
		query = """
				SELECT DISTINCT v
				FROM Vault v
				WHERE KEY(v.emergencyKeyShares) = :councilMemberId
				UNION
				SELECT DISTINCT v
				FROM Vault v
				INNER JOIN EmergencyRecoveryProcess process ON v.id = process.vaultId
				WHERE KEY(process.recoveredKeyShares) = :councilMemberId
				""")
@NamedQuery(name = "Vault.allInList",
		query = """
				SELECT v
				FROM Vault v
				WHERE v.id IN :ids
				"""
)
public class Vault {

	@Id
	@Column(name = "id", nullable = false)
	private UUID id;

	@ManyToMany
	@Immutable
	@JoinTable(name = "vault_access",
			joinColumns = @JoinColumn(name = "vault_id", referencedColumnName = "id"),
			inverseJoinColumns = @JoinColumn(name = "authority_id", referencedColumnName = "id")
	)
	private Set<Authority> directMembers = new HashSet<>();

	@OneToMany(mappedBy = "vault", fetch = FetchType.LAZY)
	private Set<AccessToken> accessTokens = new HashSet<>();

	@Column(name = "name", nullable = false)
	private String name;

	@Column(name = "salt")
	private @Nullable String salt;

	@Column(name = "iterations")
	private @Nullable Integer iterations;

	@Column(name = "masterkey")
	private @Nullable String masterkey;

	@Column(name = "auth_pubkey")
	private @Nullable String authenticationPublicKey;

	@Column(name = "auth_prvkey")
	private @Nullable String authenticationPrivateKey;

	@Column(name = "creation_time", nullable = false)
	private Instant creationTime;

	@Column(name = "description")
	private @Nullable String description;

	@Column(name = "archived", nullable = false)
	private boolean archived;

	@Column(name = "required_emergency_key_shares", nullable = false)
	private int requiredEmergencyKeyShares;

	@ElementCollection(fetch = FetchType.EAGER)
	@CollectionTable(
			name = "emergency_key_shares",
			joinColumns = @JoinColumn(name = "vault_id")
	)
	@MapKeyColumn(name = "council_member_id")
	@Column(name = "emergency_key_share")
	private Map<String, String> emergencyKeyShares = new HashMap<>();

	@Column(name = "format", nullable = false)
	@Enumerated(EnumType.STRING)
	private Format format;

	@Column(name = "uvf_metadata_file")
	@Nullable
	private String uvfMetadataFile;

	public Optional<ECPublicKey> getAuthenticationPublicKeyOptional() {
		if (authenticationPublicKey == null) {
			return Optional.empty();
		}

		try {
			var publicKeySpec = new X509EncodedKeySpec(Base64.getDecoder().decode(authenticationPublicKey));
			var keyFactory = KeyFactory.getInstance("EC");
			var key = keyFactory.generatePublic(publicKeySpec);
			if (key instanceof ECPublicKey k) {
				return Optional.of(k);
			} else {
				return Optional.empty();
			}
		} catch (InvalidKeySpecException _) {
			return Optional.empty();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	public UUID getId() {
		return id;
	}

	public void setId(UUID id) {
		this.id = id;
	}

	public Set<Authority> getDirectMembers() {
		return directMembers;
	}

	public Set<AccessToken> getAccessTokens() {
		return accessTokens;
	}

	public void setAccessTokens(Set<AccessToken> accessTokens) {
		this.accessTokens = accessTokens;
	}

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public @Nullable String getSalt() {
		return salt;
	}

	public void setSalt(@Nullable String salt) {
		this.salt = salt;
	}

	public @Nullable Integer getIterations() {
		return iterations;
	}

	public void setIterations(@Nullable Integer iterations) {
		this.iterations = iterations;
	}

	public @Nullable String getMasterkey() {
		return masterkey;
	}

	public void setMasterkey(@Nullable String masterkey) {
		this.masterkey = masterkey;
	}

	public void setAuthenticationPublicKey(@Nullable String authenticationPublicKey) {
		this.authenticationPublicKey = authenticationPublicKey;
	}

	public @Nullable String getAuthenticationPrivateKey() {
		return authenticationPrivateKey;
	}

	public @Nullable String getAuthenticationPublicKey() {
		return authenticationPublicKey;
	}

	public void setAuthenticationPrivateKey(@Nullable String authenticationPrivateKey) {
		this.authenticationPrivateKey = authenticationPrivateKey;
	}

	public Instant getCreationTime() {
		return creationTime;
	}

	public void setCreationTime(Instant creationTime) {
		this.creationTime = creationTime;
	}

	public @Nullable String getDescription() {
		return description;
	}

	public void setDescription(@Nullable String description) {
		this.description = description;
	}

	public boolean isArchived() {
		return archived;
	}

	public void setArchived(boolean archived) {
		this.archived = archived;
	}

	public int getRequiredEmergencyKeyShares() {
		return requiredEmergencyKeyShares;
	}

	public void setRequiredEmergencyKeyShares(int requiredEmergencyKeyShares) {
		this.requiredEmergencyKeyShares = requiredEmergencyKeyShares;
	}

	public Map<String, String> getEmergencyKeyShares() {
		return Map.copyOf(emergencyKeyShares);
	}

	public void setEmergencyKeyShares(Map<String, String> emergencyKeyShares) {
		this.emergencyKeyShares.clear();
		this.emergencyKeyShares.putAll(emergencyKeyShares);
	}

	public @Nullable String getUvfMetadataFile() {
		return uvfMetadataFile;
	}

	public void setUvfMetadataFile(@Nullable String uvfMetadataFile) {
		this.uvfMetadataFile = uvfMetadataFile;
	}

	public Format getFormat() {
		return format;
	}

	public void setFormat(Format format) {
		this.format = format;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (o == null || getClass() != o.getClass()) return false;
		Vault vault = (Vault) o;
		return Objects.equals(id, vault.id);
	}

	@Override
	public int hashCode() {
		return Objects.hash(id);
	}

	@Override
	public String toString() {
		return "Vault{" +
				"id='" + id + '\'' +
				", members=" + directMembers.stream().map(Authority::getId).collect(Collectors.joining(", ")) +
				", accessToken=" + accessTokens.stream().map(a -> a.getId().toString()).collect(Collectors.joining(", ")) +
				", name='" + name + '\'' +
				", salt='" + salt + '\'' +
				", iterations='" + iterations + '\'' +
				", masterkey='" + masterkey + '\'' +
				", authenticationPublicKey='" + authenticationPublicKey + '\'' +
				", authenticationPrivateKey='" + authenticationPrivateKey + '\'' +
				", requiredEmergencyKeyShares='" + requiredEmergencyKeyShares + '\'' +
				", emergencyKeyShares=" + emergencyKeyShares.keySet().stream().collect(Collectors.joining(", ")) +
				", archived='" + archived + '\'' +
				", format='" + format + '\'' +
				", uvfMetadataFile='" + uvfMetadataFile + '\'' +
				'}';
	}

	/**
	 * The vault format, which determines how clients derive keys from the vault's metadata and what the Hub stores of it.
	 */
	@RegisterForReflection // part of the REST API (de)serialized by Jackson, which reads the constants' annotations reflectively; explicit, as the native image is not covered by tests
	public enum Format {
		/**
		 * Cryptomator Vault Format 8, whose metadata file ({@code vault.cryptomator}) is not stored by the Hub.
		 */
		@JsonProperty("VAULT_FORMAT_8")
		VAULT_FORMAT_8,

		/**
		 * Unified Vault Format, whose metadata file ({@code vault.uvf}) is stored by the Hub.
		 */
		@JsonProperty("UVF")
		UVF
	}

	@ApplicationScoped
	public static class Repository implements PanacheRepositoryBase<Vault, UUID> {

		public Stream<Vault> findAccessibleByUser(String userId) {
			return find("#Vault.accessibleByUser", Map.of("userId", userId)).stream();
		}

		public Stream<Vault> findRecoverable(String userId) {
			return find("#Vault.recoverableByUser", Map.of("councilMemberId", userId)).stream();
		}

		public Stream<Vault> findAccessibleByUser(String userId, VaultAccess.Role role) {
			return find("#Vault.accessibleByUserAndRole", Map.of("userId", userId, "role", role)).stream();
		}

		public Stream<Vault> findAllInList(List<UUID> ids) {
			return ids.stream()
					.gather(Gatherers.windowFixed(200))
					.flatMap(batch -> find("#Vault.allInList", Map.of("ids", batch)).stream());
		}

		@Transactional(Transactional.TxType.REQUIRED)
		public void deleteEmergencyKeySharesForUser(String userId) {
			var adjustedVaults = findRecoverable(userId).map(v -> {
				v.emergencyKeyShares.remove(userId);
				return v;
			});
			persist(adjustedVaults);
		}
	}
}
