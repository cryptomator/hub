package org.cryptomator.hub.entities;

import io.quarkus.hibernate.orm.panache.PanacheQuery;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Column;
import jakarta.persistence.DiscriminatorValue;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.NamedQuery;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
import java.util.stream.Stream;

@Entity
@Table(name = "user_details")
@DiscriminatorValue("USER")
@NamedQuery(name = "User.getEffectiveGroupUsers", query = """
				SELECT DISTINCT u
				FROM User u
				INNER JOIN EffectiveGroupMembership egm ON u.id = egm.id.memberId
				WHERE egm.id.groupId IN :groupIds AND u.enabled
		""")
@NamedQuery(name = "User.getEffectiveGroupUsersByGroup", query = """
				SELECT egm.id.groupId, u
				FROM User u
				INNER JOIN EffectiveGroupMembership egm ON u.id = egm.id.memberId
				WHERE egm.id.groupId IN :groupIds AND u.enabled
		""",
		resultClass = User.EffectiveGroupUser.class
)
@NamedQuery(name = "User.countEffectiveGroupUsers", query = """
				SELECT count( DISTINCT u)
				FROM User u
				INNER JOIN EffectiveGroupMembership egm	ON u.id = egm.id.memberId
				WHERE egm.id.groupId = :groupId AND u.enabled
		""")
public class User extends Authority {

	@Column(name = "email")
	private @Nullable String email;

	@Column(name = "firstname")
	private @Nullable String firstName;

	@Column(name = "lastname")
	private @Nullable String lastName;

	@Column(name = "language")
	private @Nullable String language;

	@Column(name = "enabled", nullable = false)
	private boolean enabled = true;

	@Column(name = "onboarding_completed", nullable = false)
	private boolean onboardingCompleted;

	@Column(name = "encryption_publickey")
	private @Nullable PublicJwk encryptionPublicKey;

	@Column(name = "signing_publickey")
	private @Nullable PublicJwk signingPublicKey;

	@Column(name = "privatekeys")
	private @Nullable String privateKeys;

	@Column(name = "setupcode")
	private @Nullable String setupCode;

	@OneToOne(mappedBy = "user", fetch = FetchType.LAZY)
	public UserMetrics metrics;

	@OneToMany(mappedBy = "user", fetch = FetchType.LAZY)
	private Set<AccessToken> accessTokens = new HashSet<>();

	@OneToMany(mappedBy = "owner", orphanRemoval = true, fetch = FetchType.LAZY)
	private Set<Device> devices = new HashSet<>();

	@ManyToMany(mappedBy = "members", cascade = {})
	private Set<Group> directGroupMemberships = new HashSet<>();

	@Immutable
	@OneToMany(mappedBy = "authority", fetch = FetchType.LAZY)
	private Set<EffectiveVaultAccess> accessibleVaults = new HashSet<>();

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	@OneToMany(mappedBy = "owner", orphanRemoval = true, fetch = FetchType.LAZY)
	private Set<LegacyDevice> legacyDevices = new HashSet<>();

	public @Nullable String getEmail() {
		return email;
	}

	public void setEmail(@Nullable String email) {
		this.email = email;
	}

	public @Nullable String getFirstName() {
		return firstName;
	}

	public void setFirstName(@Nullable String firstName) {
		this.firstName = firstName;
	}

	public @Nullable String getLastName() {
		return lastName;
	}

	public void setLastName(@Nullable String lastName) {
		this.lastName = lastName;
	}

	public @Nullable String getLanguage() {
		return language;
	}

	public void setLanguage(@Nullable String language) {
		this.language = language;
	}

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isOnboardingCompleted() {
		return onboardingCompleted;
	}

	public void setOnboardingCompleted(boolean onboardingCompleted) {
		this.onboardingCompleted = onboardingCompleted;
	}

	public @Nullable PublicJwk getEncryptionPublicKey() {
		return encryptionPublicKey;
	}

	public void setEncryptionPublicKey(@Nullable PublicJwk encryptionPublicKey) {
		this.encryptionPublicKey = encryptionPublicKey;
	}

	public @Nullable PublicJwk getSigningPublicKey() {
		return signingPublicKey;
	}

	public void setSigningPublicKey(@Nullable PublicJwk signingPublicKey) {
		this.signingPublicKey = signingPublicKey;
	}

	public @Nullable String getPrivateKeys() {
		return privateKeys;
	}

	public void setPrivateKeys(@Nullable String privateKeys) {
		this.privateKeys = privateKeys;
	}

	public @Nullable String getSetupCode() {
		return setupCode;
	}

	public void setSetupCode(@Nullable String setupCode) {
		this.setupCode = setupCode;
	}

	public Set<AccessToken> getAccessTokens() {
		return accessTokens;
	}

	public void setAccessTokens(Set<AccessToken> accessTokens) {
		this.accessTokens = accessTokens;
	}

	public Set<Device> getDevices() {
		return devices;
	}

	public void setDevices(Set<Device> devices) {
		this.devices = devices;
	}

	public UserMetrics getMetrics() {
		return metrics;
	}

	public Set<Group> getDirectGroupMemberships() {
		return directGroupMemberships;
	}

	public Set<EffectiveVaultAccess> getAccessibleVaults() {
		return accessibleVaults;
	}

	/**
	 * @deprecated to be removed in <a href="https://github.com/cryptomator/hub/issues/333">#333</a>
	 */
	@Deprecated(since = "1.3.0", forRemoval = true)
	@SuppressWarnings("removal")
	public Set<LegacyDevice> getLegacyDevices() {
		return legacyDevices;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (o == null || getClass() != o.getClass()) return false;
		User that = (User) o;
		return super.equals(that) //
				&& Objects.equals(email, that.email);
	}

	@Override
	public int hashCode() {
		return Objects.hash(super.hashCode(), email);
	}

	/**
	 * Result row of {@code User.getEffectiveGroupUsersByGroup}: a group and one of its effective users.
	 */
	@RegisterForReflection
	public record EffectiveGroupUser(String groupId, User user) {
	}

	@ApplicationScoped
	public static class Repository implements PanacheRepositoryBase<User, String> {

		public PanacheQuery<User> findAllWithMetrics() {
			return find("""
					FROM User u
					LEFT JOIN FETCH u.metrics m
					""");
		}

		public User findByIdWithEagerDetails(String id) {
			// 1. fetch user with groups, devices, legacy devices:
			// we can do this in a single query since we don't expect a large number of groups/devices per user,
			// e.g. 1 user x 5 groups x 5 devices = 25 rows, which is acceptable
			var user = find("""
					FROM User u
					LEFT JOIN FETCH u.directGroupMemberships dgm
					LEFT JOIN FETCH u.devices d
					LEFT JOIN FETCH u.legacyDevices ld
					WHERE u.id = :id
					""", Map.of("id", id)).singleResultOptional().orElse(null);
			if (user == null) {
				return null;
			}
			// 2. fetch accessible vaults separately to avoid cartesian product explosion:
			// we replace the persistent set with our own set (allowed because it's marked as @Immutable)
			user.accessibleVaults = getEntityManager().createQuery("""
							SELECT DISTINCT eva
							FROM EffectiveVaultAccess eva
							INNER JOIN FETCH eva.vault v
							WHERE eva.authority.id = :userId
							""", EffectiveVaultAccess.class)
					.setParameter("userId", id)
					.getResultStream().collect(Collectors.toSet());
			return user;
		}

		public Stream<User> streamByIds(Collection<String> ids) {
			return ids.stream()
					.gather(Gatherers.windowFixed(200))
					.flatMap(batch -> find("id IN :ids", Map.of("ids", batch)).stream());
		}

		public long deleteByIds(Collection<String> ids) {
			return Batch.of(200).run(ids, 0L, (batch, result) -> result + delete("id IN :ids", Map.of("ids", batch)));
		}

		public long countEffectiveGroupUsers(String groupdId) {
			return count("#User.countEffectiveGroupUsers", Map.of("groupId", groupdId));
		}

		public Stream<User> getEffectiveGroupUsers(String groupdId) {
			return getEffectiveGroupUsers(List.of(groupdId)).stream();
		}

		public Set<User> getEffectiveGroupUsers(Collection<String> groupIds) {
			return Batch.of(200).run(groupIds, new HashSet<>(), (batch, result) -> {
				var partial = find("#User.getEffectiveGroupUsers", Map.of("groupIds", batch)).project(User.class);
				result.addAll(partial.list());
				return result;
			});
		}

		/**
		 * Resolves the enabled, effective (i.e. including nested groups) users of the given groups.
		 *
		 * @param groupIds IDs of groups
		 * @return group id mapped to its effective users; groups without (enabled) users are absent
		 */
		public Map<String, Set<User>> getEffectiveGroupUsersByGroup(Collection<String> groupIds) {
			return Batch.of(200).run(groupIds, new HashMap<>(), (batch, result) -> {
				getEntityManager().createNamedQuery("User.getEffectiveGroupUsersByGroup", EffectiveGroupUser.class)
						.setParameter("groupIds", batch)
						.getResultStream()
						.forEach(row -> result.computeIfAbsent(row.groupId(), _ -> new HashSet<>()).add(row.user()));
				return result;
			});
		}

	}
}
