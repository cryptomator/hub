package org.cryptomator.hub.entities;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import org.cryptomator.hub.crypto.ECPublicKeys;
import org.hibernate.annotations.Immutable;
import org.jspecify.annotations.Nullable;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECPoint;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * A public key as JSON Web Key (<a href="https://www.rfc-editor.org/rfc/rfc7517">RFC 7517</a>), bound to the algorithm named in its {@code alg} parameter.
 * <p>
 * An instance is always a well-formed key of a supported kind: a P-384 key ({@code kty: "EC"}) for {@value #ECDH_ES_A256KW} or {@value #ES384}.
 * This is the form in which keys are stored as well as exchanged with clients.
 *
 * @param kty the key type, which is {@code EC}
 * @param alg the JOSE algorithm the key is bound to
 * @param crv the curve, which is {@code P-384}
 * @param x   the x coordinate (base64url)
 * @param y   the y coordinate (base64url)
 * @throws IllegalArgumentException if the parameters do not make up a supported public key
 */
@RegisterForReflection // part of the REST API (de)serialized by Jackson; explicit, as the native image is not covered by tests
@JsonPropertyOrder(alphabetic = true) // keys are compared by their JSON representation, e.g. by the unique constraint on device keys
public record PublicJwk(@JsonProperty("kty") String kty,
						@JsonProperty("alg") String alg,
						@JsonProperty("crv") String crv,
						@JsonProperty("x") String x,
						@JsonProperty("y") String y) {

	/**
	 * The JWE key management algorithm that encryption keys are bound to.
	 */
	public static final String ECDH_ES_A256KW = "ECDH-ES+A256KW";

	/**
	 * The JWS algorithm that signing keys are bound to.
	 */
	public static final String ES384 = "ES384";

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final int P384_COORDINATE_LEN = 48;

	public PublicJwk {
		if (!"EC".equals(kty) || !"P-384".equals(crv)) {
			throw new IllegalArgumentException("Not a P-384 key");
		}
		if (!ECDH_ES_A256KW.equals(alg) && !ES384.equals(alg)) {
			throw new IllegalArgumentException("Unsupported algorithm");
		}
		ECPublicKeys.createP384(decodePoint(x, y));
	}

	/**
	 * Parses a JWK.
	 *
	 * @param json the JWK as JSON
	 * @return the key
	 * @throws IllegalArgumentException if the input is not a supported public key
	 */
	public static PublicJwk parse(String json) {
		try {
			return MAPPER.readValue(json, PublicJwk.class);
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("Not a supported public JWK", e);
		}
	}

	/**
	 * Converts a key from the format used before keys were exchanged as JWKs, which released apps still send.
	 *
	 * @param spki a P-384 public key as base64-encoded SubjectPublicKeyInfo
	 * @param alg  the JOSE algorithm the key is bound to
	 * @return the key
	 * @throws IllegalArgumentException if the input is not a P-384 public key
	 * @deprecated to be removed in Hub 3.0.0, together with the support for apps sending their keys in this format
	 */
	@Deprecated(since = "2.3.0", forRemoval = true)
	public static PublicJwk fromSpki(String spki, String alg) {
		try {
			var der = Base64.getDecoder().decode(spki);
			if (!(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der)) instanceof ECPublicKey key)) {
				throw new IllegalArgumentException("Not an EC key");
			}
			// a key on another curve does not survive the validation of the point:
			return new PublicJwk("EC", alg, "P-384", encodeCoordinate(key.getW().getAffineX()), encodeCoordinate(key.getW().getAffineY()));
		} catch (GeneralSecurityException e) {
			throw new IllegalArgumentException("Not a public key", e);
		}
	}

	/**
	 * Converts this key to the format used before keys were exchanged as JWKs, which released apps still expect.
	 *
	 * @return the key as base64-encoded SubjectPublicKeyInfo
	 * @deprecated to be removed in Hub 3.0.0, together with the support for apps expecting keys in this format
	 */
	@Deprecated(since = "2.3.0", forRemoval = true)
	public String toSpki() {
		return Base64.getEncoder().encodeToString(toEcPublicKey().getEncoded());
	}

	/**
	 * Serializes this key, such that equal keys yield equal results.
	 *
	 * @return the JWK as compact JSON with its members in lexicographic order
	 */
	public String toJson() {
		try {
			return MAPPER.writeValueAsString(this);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("Keys are guaranteed to be serializable", e);
		}
	}

	/**
	 * Converts this key to the form needed to verify signatures with it.
	 *
	 * @return the P-384 key
	 */
	public ECPublicKey toEcPublicKey() {
		return ECPublicKeys.createP384(decodePoint(x, y));
	}

	// the point with the given coordinates, which must be of full length (RFC 7518, Section 6.2.1.2)
	private static ECPoint decodePoint(@Nullable String x, @Nullable String y) {
		var xBytes = decode(x);
		var yBytes = decode(y);
		if (xBytes.length != P384_COORDINATE_LEN || yBytes.length != P384_COORDINATE_LEN) {
			throw new IllegalArgumentException("Coordinate of unexpected length");
		}
		return new ECPoint(new BigInteger(1, xBytes), new BigInteger(1, yBytes));
	}

	// big-endian, unsigned, of full length (RFC 7518, Section 6.2.1.2)
	private static String encodeCoordinate(BigInteger value) {
		if (value.signum() < 0 || value.bitLength() > P384_COORDINATE_LEN * Byte.SIZE) {
			throw new IllegalArgumentException("Coordinate out of range");
		}
		var bytes = value.toByteArray(); // two's complement: may be shorter or carry a leading zero byte
		var len = Math.min(bytes.length, P384_COORDINATE_LEN);
		var result = new byte[P384_COORDINATE_LEN];
		System.arraycopy(bytes, bytes.length - len, result, P384_COORDINATE_LEN - len, len);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(result);
	}

	// only the canonical encoding (no padding, no stray bits) is accepted, as it is part of the JSON representation that keys are compared by
	private static byte[] decode(@Nullable String base64url) {
		if (base64url == null) {
			throw new IllegalArgumentException("Missing key material");
		}
		var bytes = Base64.getUrlDecoder().decode(base64url);
		if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(base64url)) {
			throw new IllegalArgumentException("Key material is not in canonical base64url encoding");
		}
		return bytes;
	}

	@Immutable // spares Hibernate from copying keys by converting them back and forth
	@Converter(autoApply = true)
	public static class JpaConverter implements AttributeConverter<PublicJwk, String> {

		@Override
		public @Nullable String convertToDatabaseColumn(@Nullable PublicJwk jwk) {
			return jwk == null ? null : jwk.toJson();
		}

		@Override
		public @Nullable PublicJwk convertToEntityAttribute(@Nullable String json) {
			return json == null ? null : parse(json);
		}

	}

}
