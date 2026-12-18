package org.cryptomator.hub.crypto;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;

public class ECPublicKeysTest {

	@Nested
	@DisplayName("createP384()")
	public class CreateP384 {

		private ECPublicKey original;

		@BeforeEach
		public void setup() throws GeneralSecurityException {
			KeyPairGenerator keyGen = KeyPairGenerator.getInstance("EC");
			keyGen.initialize(new ECGenParameterSpec("secp384r1"));
			this.original = (ECPublicKey) keyGen.generateKeyPair().getPublic();
		}

		@Test
		@DisplayName("with a point on the curve")
		public void testValid() {
			ECPublicKey publicKey = ECPublicKeys.createP384(original.getW());

			Assertions.assertArrayEquals(original.getEncoded(), publicKey.getEncoded());
		}

		@Test
		@DisplayName("with a point not on the curve")
		public void testNotOnCurve() {
			ECPoint notOnCurve = new ECPoint(original.getW().getAffineX(), original.getW().getAffineY().xor(BigInteger.ONE));

			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.createP384(notOnCurve));
		}

		@Test
		@DisplayName("with the point at infinity")
		public void testInfiniteW() {
			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.createP384(ECPoint.POINT_INFINITY));
		}

	}

	// taken from cryptolib's ECKeyPairTest
	@Nested
	@DisplayName("verify()")
	public class Verify {

		private ECParameterSpec curveParams = Mockito.mock(ECParameterSpec.class);
		private EllipticCurve curve = Mockito.mock(EllipticCurve.class);
		private ECFieldFp field = Mockito.mock(ECFieldFp.class);
		private ECPublicKey publicKey = Mockito.mock(ECPublicKey.class);

		@BeforeEach
		public void setup() {
			Mockito.doReturn(curve).when(curveParams).getCurve();
			Mockito.doReturn(field).when(curve).getField();
			Mockito.doReturn(BigInteger.ZERO).when(curve).getA();
			Mockito.doReturn(BigInteger.ZERO).when(curve).getB();
			Mockito.doReturn(1).when(curveParams).getCofactor();
			Mockito.doReturn(new ECPoint(BigInteger.ONE, BigInteger.ONE)).when(publicKey).getW();
			Mockito.doReturn(BigInteger.valueOf(2)).when(field).getP();
		}

		@Test
		public void testValid() {
			Assertions.assertSame(publicKey, ECPublicKeys.verify(publicKey, curveParams));
		}

		@Test
		public void testUnsupportedCofactor() {
			Mockito.doReturn(2).when(curveParams).getCofactor();
			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.verify(publicKey, curveParams));
		}

		@Test
		public void testInfiniteW() {
			Mockito.doReturn(ECPoint.POINT_INFINITY).when(publicKey).getW();
			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.verify(publicKey, curveParams));
		}

		@ParameterizedTest
		@CsvSource(value = {
				"-1, 0",
				"0, -1",
				"2, 0",
				"0, 2",
		})
		public void testInvalidPoint(int x, int y) {
			Mockito.doReturn(new ECPoint(BigInteger.valueOf(x), BigInteger.valueOf(y))).when(publicKey).getW();
			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.verify(publicKey, curveParams));
		}

		@ParameterizedTest
		@CsvSource(value = {
				"1, 0",
				"0, 1",
		})
		public void testInvalidCurveCoefficients(int a, int b) {
			Mockito.doReturn(BigInteger.valueOf(a)).when(curve).getA();
			Mockito.doReturn(BigInteger.valueOf(b)).when(curve).getB();
			Assertions.assertThrows(IllegalArgumentException.class, () -> ECPublicKeys.verify(publicKey, curveParams));
		}

	}

}
