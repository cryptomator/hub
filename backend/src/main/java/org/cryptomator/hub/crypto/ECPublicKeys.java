package org.cryptomator.hub.crypto;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.InvalidParameterSpecException;

/**
 * Creates public keys on elliptic curves, making sure they are valid points on their curve.
 *
 * @implNote The public key part of cryptolib's {@code ECKeyPair} and {@code P384KeyPair}, with Guava's {@code Preconditions} replaced by plain checks.
 */
public final class ECPublicKeys {

	private static final String EC_ALG = "EC";
	private static final String P384_CURVE_NAME = "secp384r1";
	private static final String INVALID_KEY_ERROR = "Invalid EC Key";

	private ECPublicKeys() {
	}

	/**
	 * Creates a public key on the curve P-384 from the given point.
	 *
	 * @param w the affine coordinates of the public point
	 * @return created public key
	 * @throws IllegalArgumentException If the point is not a valid public key on the curve
	 */
	public static ECPublicKey createP384(ECPoint w) {
		try {
			ECParameterSpec curveParams = getP384CurveParams();
			KeyFactory factory = KeyFactory.getInstance(EC_ALG);
			PublicKey publicKey = factory.generatePublic(new ECPublicKeySpec(w, curveParams));
			return verify((ECPublicKey) publicKey, curveParams);
		} catch (InvalidKeySpecException e) {
			throw new IllegalArgumentException(INVALID_KEY_ERROR, e);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(EC_ALG + " not supported");
		}
	}

	// validations taken from https://neilmadden.blog/2017/05/17/so-how-do-you-validate-nist-ecdh-public-keys/
	static ECPublicKey verify(ECPublicKey publicKey, ECParameterSpec curveParams) {
		checkArgument(curveParams.getCofactor() == 1, "Verifying points on curves with cofactor not supported"); // see "Step 4" in linked post
		EllipticCurve curve = curveParams.getCurve();

		// Step 1: Verify public key is not point at infinity.
		checkArgument(!ECPoint.POINT_INFINITY.equals(publicKey.getW()), INVALID_KEY_ERROR);

		final BigInteger x = publicKey.getW().getAffineX();
		final BigInteger y = publicKey.getW().getAffineY();
		final BigInteger p = ((ECFieldFp) curve.getField()).getP();

		// Step 2: Verify x and y are in range [0,p-1]
		checkArgument(x.compareTo(BigInteger.ZERO) >= 0 && x.compareTo(p) < 0, INVALID_KEY_ERROR);
		checkArgument(y.compareTo(BigInteger.ZERO) >= 0 && y.compareTo(p) < 0, INVALID_KEY_ERROR);

		// Step 3: Verify that y^2 == x^3 + ax + b (mod p)
		final BigInteger a = curve.getA();
		final BigInteger b = curve.getB();
		final BigInteger ySquared = y.modPow(BigInteger.valueOf(2), p);
		final BigInteger xCubedPlusAXPlusB = x.modPow(BigInteger.valueOf(3), p).add(a.multiply(x)).add(b).mod(p);
		checkArgument(ySquared.equals(xCubedPlusAXPlusB), INVALID_KEY_ERROR);

		return publicKey;
	}

	private static void checkArgument(boolean expression, String errorMessage) {
		if (!expression) {
			throw new IllegalArgumentException(errorMessage);
		}
	}

	private static ECParameterSpec getP384CurveParams() {
		try {
			AlgorithmParameters parameters = AlgorithmParameters.getInstance(EC_ALG);
			parameters.init(new ECGenParameterSpec(P384_CURVE_NAME));
			return parameters.getParameterSpec(ECParameterSpec.class);
		} catch (NoSuchAlgorithmException | InvalidParameterSpecException e) {
			throw new IllegalStateException(P384_CURVE_NAME + " curve not supported");
		}
	}

}
