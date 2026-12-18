package org.cryptomator.hub.flyway;

import org.cryptomator.hub.crypto.ECPublicKeys;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.jboss.logging.Logger;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Converts the public keys of users and devices from base64-encoded SubjectPublicKeyInfo to JWKs (<a href="https://www.rfc-editor.org/rfc/rfc7517">RFC 7517</a>),
 * which name the algorithm the key is bound to in their {@code alg} parameter. The columns of user keys are renamed after their purpose ({@code encryption_publickey}, {@code signing_publickey}).
 * <p>
 * Values that are not a P-384 public key can not be converted and are removed: a user is left without the affected key, a device gets deleted.
 *
 * @implNote Apart from validating points with {@link ECPublicKeys}, this class is self-contained on purpose: like any migration, it must keep producing the same result, regardless of how the
 * application's code evolves.
 */
public class V34__Keys_As_JWK extends BaseJavaMigration {

	private static final Logger LOG = Logger.getLogger(V34__Keys_As_JWK.class);
	// the JOSE algorithms that the existing keys are used with: encryption keys and device keys for key agreement, signing keys for signatures
	private static final String ECDH_ES_A256KW = "ECDH-ES+A256KW";
	private static final String ES384 = "ES384";
	private static final int COORDINATE_LEN = 48;
	// DER encoding of a SubjectPublicKeyInfo for an uncompressed point on secp384r1, up to (and including) the point's leading 0x04
	private static final byte[] SPKI_PREFIX = HexFormat.of().parseHex("3076301006072a8648ce3d020106052b8104002203620004");

	@Override
	public void migrate(Context context) throws SQLException {
		var connection = context.getConnection();
		try (var stmt = connection.createStatement()) {
			// keys are named after their purpose, no longer after the algorithm they happen to be used with:
			stmt.execute("""
					ALTER TABLE "user_details" RENAME COLUMN "ecdh_publickey" TO "encryption_publickey";
					ALTER TABLE "user_details" RENAME COLUMN "ecdsa_publickey" TO "signing_publickey";
					""");
		}
		convert(connection, "user_details", "encryption_publickey", ECDH_ES_A256KW, """
				UPDATE "user_details" SET "encryption_publickey" = NULL WHERE "id" = ?
				""");
		convert(connection, "user_details", "signing_publickey", ES384, """
				UPDATE "user_details" SET "signing_publickey" = NULL WHERE "id" = ?
				""");
		convert(connection, "device", "publickey", ECDH_ES_A256KW, """
				DELETE FROM "device" WHERE "id" = ?
				""");
		try (var stmt = connection.createStatement()) {
			// from now on, the key columns hold nothing but JWKs bound to the algorithm they are used with:
			stmt.execute("""
					ALTER TABLE "user_details" ADD CONSTRAINT "check_encryption_publickey_alg" CHECK ("encryption_publickey" IS NULL OR ("encryption_publickey"::jsonb ->> 'alg') IS NOT DISTINCT FROM 'ECDH-ES+A256KW');
					ALTER TABLE "user_details" ADD CONSTRAINT "check_signing_publickey_alg" CHECK ("signing_publickey" IS NULL OR ("signing_publickey"::jsonb ->> 'alg') IS NOT DISTINCT FROM 'ES384');
					ALTER TABLE "device" ADD CONSTRAINT "check_publickey_alg" CHECK (("publickey"::jsonb ->> 'alg') IS NOT DISTINCT FROM 'ECDH-ES+A256KW');
					""");
		}
	}

	private record Row(String id, String key) {
	}

	// table and column names are constants of this class, never user input
	private static void convert(Connection connection, String table, String keyColumn, String alg, String removeSql) throws SQLException {
		var rows = new ArrayList<Row>();
		try (var stmt = connection.createStatement(); var rs = stmt.executeQuery("SELECT \"id\", \"%2$s\" FROM \"%1$s\" WHERE \"%2$s\" IS NOT NULL".formatted(table, keyColumn))) {
			while (rs.next()) {
				rows.add(new Row(rs.getString(1), rs.getString(2)));
			}
		}
		try (var update = connection.prepareStatement("UPDATE \"%1$s\" SET \"%2$s\" = ? WHERE \"id\" = ?".formatted(table, keyColumn)); var remove = connection.prepareStatement(removeSql)) {
			for (var row : rows) {
				var jwk = toJwk(row.key, alg);
				if (jwk.isPresent()) {
					if (!isCanonical(row.key)) {
						// Web of Trust signatures cover the SubjectPublicKeyInfo, which can only be rebuilt from a JWK in its canonical form
						LOG.warnf("\"%s\" of %s %s is not in canonical encoding. Signatures covering this encoding will no longer verify.", keyColumn, table, row.id);
					}
					update.setString(1, jwk.get());
					update.setString(2, row.id);
					update.addBatch();
				} else {
					LOG.warnf("Removing \"%s\" of %s %s, as it is not a P-384 public key.", keyColumn, table, row.id);
					remove.setString(1, row.id);
					remove.addBatch();
				}
			}
			update.executeBatch();
			remove.executeBatch();
		}
		LOG.infof("Converted %d values of \"%s\".\"%s\" to JWK.", rows.size(), table, keyColumn);
	}

	/**
	 * Converts a public key to a JWK.
	 *
	 * @param spki a base64-encoded SubjectPublicKeyInfo
	 * @param alg  the JOSE algorithm the key is bound to
	 * @return the JWK as compact JSON with its members in lexicographic order, or empty if the input is not a P-384 public key
	 */
	static Optional<String> toJwk(String spki, String alg) {
		try {
			var der = Base64.getDecoder().decode(spki);
			if (!(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der)) instanceof ECPublicKey key)) {
				return Optional.empty();
			}
			var w = ECPublicKeys.createP384(key.getW()).getW(); // fails unless the point is on P-384, which also rules out keys on other curves
			var x = toCoordinate(w.getAffineX());
			var y = toCoordinate(w.getAffineY());
			var encoder = Base64.getUrlEncoder().withoutPadding();
			return Optional.of("{\"alg\":\"%s\",\"crv\":\"P-384\",\"kty\":\"EC\",\"x\":\"%s\",\"y\":\"%s\"}".formatted(alg, encoder.encodeToString(x), encoder.encodeToString(y)));
		} catch (IllegalArgumentException | GeneralSecurityException _) {
			return Optional.empty();
		}
	}

	// big-endian, unsigned, fixed length (RFC 7518, Section 6.2.1.2)
	private static byte[] toCoordinate(BigInteger value) {
		if (value.signum() < 0 || value.bitLength() > COORDINATE_LEN * Byte.SIZE) {
			throw new IllegalArgumentException("Coordinate out of range");
		}
		var bytes = value.toByteArray(); // two's complement: may be shorter or carry a leading zero byte
		var len = Math.min(bytes.length, COORDINATE_LEN);
		var result = new byte[COORDINATE_LEN];
		System.arraycopy(bytes, bytes.length - len, result, COORDINATE_LEN - len, len);
		return result;
	}

	// whether a (valid) key is encoded exactly as it would be rebuilt from its coordinates
	private static boolean isCanonical(String spki) {
		var der = Base64.getDecoder().decode(spki);
		return der.length == SPKI_PREFIX.length + 2 * COORDINATE_LEN
				&& Arrays.equals(der, 0, SPKI_PREFIX.length, SPKI_PREFIX, 0, SPKI_PREFIX.length)
				&& Base64.getEncoder().encodeToString(der).equals(spki);
	}

}
