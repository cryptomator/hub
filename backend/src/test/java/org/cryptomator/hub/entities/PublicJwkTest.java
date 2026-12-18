package org.cryptomator.hub.entities;

import org.cryptomator.hub.api.TestKeys;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigInteger;
import java.util.Base64;

@DisplayName("Public JWK")
class PublicJwkTest {

	private static final String X = "pB_Ux2sEYfOSox4pC_fTvLBTxrppvBj2oJ9MHvDr-4PSuqS0ZlBueoWJzbTx3Gzi";
	private static final String Y = "AApr8QdgPf9eOca6FiQD-bOXG_Uf7uKFQjOVLjpv0OMOTSearu1JJpqqV2CzZXdJ";

	@Test
	@DisplayName("a key is serialized compactly, with its members in lexicographic order")
	void testToJson() {
		var jwk = new PublicJwk("EC", "ES384", "P-384", X, Y);

		Assertions.assertEquals("""
				{"alg":"ES384","crv":"P-384","kty":"EC","x":"%s","y":"%s"}""".formatted(X, Y), jwk.toJson());
	}

	@Test
	@DisplayName("a key is parsed regardless of the order of its members")
	void testParse() {
		var jwk = PublicJwk.parse("""
				{"kty": "EC", "crv": "P-384", "x": "%s", "y": "%s", "alg": "ECDH-ES+A256KW"}
				""".formatted(X, Y));

		Assertions.assertEquals(new PublicJwk("EC", "ECDH-ES+A256KW", "P-384", X, Y), jwk);
	}

	@Test
	@DisplayName("keys of both algorithms survive a round trip")
	void testRoundTrip() {
		Assertions.assertAll(
				() -> Assertions.assertEquals(TestKeys.ecdh(1), PublicJwk.parse(TestKeys.ecdh(1).toJson())),
				() -> Assertions.assertEquals(TestKeys.es384(2), PublicJwk.parse(TestKeys.es384(2).toJson()))
		);
	}

	@Test
	@DisplayName("a key is converted to a JCA key with the same coordinates")
	void testToEcPublicKey() {
		var key = new PublicJwk("EC", "ES384", "P-384", X, Y).toEcPublicKey();

		Assertions.assertEquals(new BigInteger(1, Base64.getUrlDecoder().decode(X)), key.getW().getAffineX());
		Assertions.assertEquals(new BigInteger(1, Base64.getUrlDecoder().decode(Y)), key.getW().getAffineY());
		Assertions.assertEquals(384, key.getParams().getCurve().getField().getFieldSize());
	}

	@Test
	@DisplayName("a SubjectPublicKeyInfo is converted to a JWK with coordinates of full length")
	@SuppressWarnings("removal")
	void testFromSpki() {
		var jwk = PublicJwk.fromSpki(TestKeys.spki(6), "ECDH-ES+A256KW"); // y starts with a zero byte

		Assertions.assertEquals(TestKeys.ecdh(6), jwk);
	}

	@Test
	@DisplayName("a key is converted back to the SubjectPublicKeyInfo it stems from")
	@SuppressWarnings("removal")
	void testToSpki() {
		Assertions.assertEquals(TestKeys.spki(6), TestKeys.es384(6).toSpki());
	}

	@ParameterizedTest(name = "{0}")
	@DisplayName("a SubjectPublicKeyInfo that is not a P-384 public key is rejected")
	@CsvSource(delimiter = '|', textBlock = """
			not base64             | {"kty":"EC"}
			not a key              | bm90IGEga2V5
			P-256 key              | MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEgnT4FRLRTryx2z3q9KYYEcYPktdSAJhqOGyqVejSCub1VODlCafL4C+7uphxlVzp5kfSK6cVg+yH9CGeTN1QKA==
			point not on the curve | MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEmqWB7aNKQyE7pIj6WLKsdZpB9Y5KfnG0HycjZS+HR5xh15/B1ILcOFhqYUmrOJEnStzgiN/duUcgB3IAyGFAU9Aehe7jK8+rlqdciopjIHwLtp9Epz+UnYcG6H23uuou
			""")
	@SuppressWarnings("removal")
	void testFromInvalidSpki(String description, String spki) {
		Assertions.assertThrows(IllegalArgumentException.class, () -> PublicJwk.fromSpki(spki, "ES384"));
	}

	// x and y are the coordinates of a point on P-384
	@ParameterizedTest(name = "{0}")
	@DisplayName("a JWK that is not a supported public key is rejected")
	@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
			not JSON                           | MHYwEAYHKoZIzj0CAQYFK4EEACID
			not an object                      | "EC"
			no key type                        | {"alg":"ES384","crv":"P-384","x":"{x}","y":"{y}"}
			unsupported key type               | {"alg":"ES384","crv":"P-384","kty":"OKP","x":"{x}","y":"{y}"}
			no algorithm                       | {"crv":"P-384","kty":"EC","x":"{x}","y":"{y}"}
			unsupported algorithm              | {"alg":"ES256","crv":"P-384","kty":"EC","x":"{x}","y":"{y}"}
			other curve                        | {"alg":"ES384","crv":"P-256","kty":"EC","x":"{x}","y":"{y}"}
			missing coordinate                 | {"alg":"ES384","crv":"P-384","kty":"EC","x":"{x}"}
			short coordinate                   | {"alg":"ES384","crv":"P-384","kty":"EC","x":"{x}","y":"AAAA"}
			point not on the curve             | {"alg":"ES384","crv":"P-384","kty":"EC","x":"{y}","y":"{x}"}
			padded coordinate                  | {"alg":"ES384","crv":"P-384","kty":"EC","x":"{x}==","y":"{y}"}
			coordinate in base64               | {"alg":"ES384","crv":"P-384","kty":"EC","x":"pB/Ux2sEYfOSox4pC/fTvLBTxrppvBj2oJ9MHvDr+4PSuqS0ZlBueoWJzbTx3Gzi","y":"{y}"}
			private key                        | {"alg":"ES384","crv":"P-384","d":"AAAA","kty":"EC","x":"{x}","y":"{y}"}
			""")
	void testInvalid(String description, String template) {
		var json = template.replace("{x}", X).replace("{y}", Y);

		Assertions.assertThrows(IllegalArgumentException.class, () -> PublicJwk.parse(json));
	}

}
