import { concatBytes } from '@noble/hashes/utils.js';
import { ml_dsa65 } from '@noble/post-quantum/ml-dsa.js';
import { base64urlnopad, hex } from '@scure/base';
import { beforeAll, describe, expect, it } from 'vitest';
import { CompositeKeyPair, CompositeMlDsa, decodeEcdsaSigValue, encodeEcdsaSigValue } from '../../src/common/compositesig';
import { UTF8 } from '../../src/common/util';
import fixture from './compositesig.vectors.json';

type Bytes = Uint8Array<ArrayBuffer>;

const ML_DSA_SEED_LEN = 32;
const ML_DSA_PUBLIC_KEY_LEN = ml_dsa65.lengths.publicKey!;
const ML_DSA_SIGNATURE_LEN = ml_dsa65.lengths.signature!;
const P384_LEN = 48;

function flipBit(bytes: Uint8Array, index: number): Bytes {
  const result = bytes.slice() as Bytes;
  result[index] ^= 0x01;
  return result;
}

describe('CompositeMlDsa', () => {
  const scheme = CompositeMlDsa.forAlg('ML-DSA-65-ES384');

  it('has the key and signature sizes listed in RFC 10073, Appendix A', () => {
    expect(scheme.alg).toBe('ML-DSA-65-ES384');
    expect(scheme.publicKeyLen).toBe(2049);
    expect(scheme.privateKeyLen).toBe(96);
    expect(scheme.maxSignatureLen).toBe(3413);
  });

  // a key of a weaker combination must not be accepted, even though it is registered for JOSE as well
  it.each(['ML-DSA-65', 'ML-DSA-65-ES256', 'ML-DSA-44-ES256', 'ML-DSA-87-ES384', 'ML-DSA-65-Ed25519', 'ml-dsa-65-es384', 'ML-DSA-65-ES384 ', 'ES384', 'toString', '', undefined, 42])('forAlg() rejects unsupported algorithm %s', (alg) => {
    expect(CompositeMlDsa.isSupported(alg)).toBe(false);
    expect(() => CompositeMlDsa.forAlg(alg)).toThrow('Unsupported signature algorithm');
  });

  describe('test vector from draft-ietf-jose-pq-composite-sigs, Appendix A.1', () => {
    const vector = fixture.vector;
    const publicKey = base64urlnopad.decode(vector.jwk.pub) as Bytes;
    const privateKey = base64urlnopad.decode(vector.jwk.priv) as Bytes;
    const message = hex.decode(vector.raw_to_be_signed) as Bytes;
    const signature = hex.decode(vector.raw_composite_signature);

    it('is consistent', () => {
      const [encodedHeader, encodedPayload, encodedSignature] = vector.jws.split('.');

      expect(message).toEqual(UTF8.encode(encodedHeader + '.' + encodedPayload));
      expect(signature).toEqual(base64urlnopad.decode(encodedSignature));
      expect(publicKey).toEqual(hex.decode(vector.raw_composite_public_key));
      expect(privateKey.subarray(0, ML_DSA_SEED_LEN)).toEqual(hex.decode(vector.mldsa_seed));
    });

    it('messageRepresentative() computes M\'', async () => {
      expect(await scheme.messageRepresentative(message)).toEqual(hex.decode(vector.raw_message_representative));
    });

    it('verify() accepts the signature', async () => {
      const verifier = await scheme.verifier(publicKey);

      expect(await verifier.verify(message, signature)).toBe(true);
    });

    // ECDSA signatures are malleable: (r, n - s) is as valid as (r, s) and neither RFC 10073 nor the JOSE draft restrict s
    it('verify() accepts the signature with the low-S form of its ECDSA part', async () => {
      const lowS = concatBytes(signature.subarray(0, ML_DSA_SIGNATURE_LEN), hex.decode(vector.low_s_ecdsa_replacement_der_hex));
      const verifier = await scheme.verifier(publicKey);

      expect(lowS).not.toEqual(signature);
      expect(await verifier.verify(message, lowS)).toBe(true);
    });

    it('signer() accepts the private key, whose signatures verify', async () => {
      const signer = await scheme.signer(privateKey, publicKey);
      const verifier = await scheme.verifier(publicKey);

      expect(await verifier.verify(message, await signer.sign(message))).toBe(true);
    });
  });

  describe('with generated keys', () => {
    const message = UTF8.encode('hello world');
    let keyPair: CompositeKeyPair;
    let otherKeyPair: CompositeKeyPair;
    let signature: Bytes;

    beforeAll(async () => {
      keyPair = await scheme.generateKeyPair();
      otherKeyPair = await scheme.generateKeyPair();
      signature = await (await scheme.signer(keyPair.privateKey, keyPair.publicKey)).sign(message);
    });

    it('generateKeyPair() creates fresh keys for both components', () => {
      expect(keyPair.publicKey).toHaveLength(scheme.publicKeyLen);
      expect(keyPair.privateKey).toHaveLength(scheme.privateKeyLen);
      expect(keyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN)).not.toEqual(otherKeyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN));
      expect(keyPair.publicKey.subarray(ML_DSA_PUBLIC_KEY_LEN)).not.toEqual(otherKeyPair.publicKey.subarray(ML_DSA_PUBLIC_KEY_LEN));
      expect(keyPair.privateKey.subarray(0, ML_DSA_SEED_LEN)).not.toEqual(otherKeyPair.privateKey.subarray(0, ML_DSA_SEED_LEN));
      expect(keyPair.privateKey.subarray(ML_DSA_SEED_LEN)).not.toEqual(otherKeyPair.privateKey.subarray(ML_DSA_SEED_LEN));
    });

    it('verify() accepts a signature created with the corresponding private key', async () => {
      const verifier = await scheme.verifier(keyPair.publicKey);

      expect(signature.length).toBeGreaterThan(ML_DSA_SIGNATURE_LEN);
      expect(signature.length).toBeLessThanOrEqual(scheme.maxSignatureLen);
      expect(await verifier.verify(message, signature)).toBe(true);
    });

    it('sign() uses the composite label as ML-DSA context', async () => {
      const label = UTF8.encode('COMPSIG-MLDSA65-ECDSA-P384-SHA512');
      const representative = await scheme.messageRepresentative(message);
      const mldsaSignature = signature.subarray(0, ML_DSA_SIGNATURE_LEN);
      const mldsaPublicKey = keyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN);

      expect(ml_dsa65.verify(mldsaSignature, representative, mldsaPublicKey, { context: label })).toBe(true);
      expect(ml_dsa65.verify(mldsaSignature, representative, mldsaPublicKey)).toBe(false);
      expect(ml_dsa65.verify(mldsaSignature, message, mldsaPublicKey, { context: label })).toBe(false);
    });

    it('verify() rejects invalid signatures', async () => {
      const verifier = await scheme.verifier(keyPair.publicKey);
      const otherVerifier = await scheme.verifier(otherKeyPair.publicKey);

      expect(await verifier.verify(UTF8.encode('hello world!'), signature), 'other message').toBe(false);
      expect(await otherVerifier.verify(message, signature), 'other key').toBe(false);
      expect(await verifier.verify(message, flipBit(signature, 0)), 'tampered ML-DSA signature').toBe(false);
      expect(await verifier.verify(message, flipBit(signature, signature.length - 1)), 'tampered ECDSA signature').toBe(false);
      expect(await verifier.verify(message, signature.subarray(0, signature.length - 1)), 'truncated').toBe(false);
      expect(await verifier.verify(message, concatBytes(signature, Uint8Array.of(0x00))), 'trailing byte').toBe(false);
      expect(await verifier.verify(message, signature.subarray(0, ML_DSA_SIGNATURE_LEN)), 'ML-DSA signature only').toBe(false);
      expect(await verifier.verify(message, signature.subarray(ML_DSA_SIGNATURE_LEN)), 'ECDSA signature only').toBe(false);
      expect(await verifier.verify(message, new Uint8Array()), 'empty').toBe(false);
    });

    it('verify() rejects a signature, of which only one component is valid', async () => {
      const mixedPublicKey = concatBytes(keyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN), otherKeyPair.publicKey.subarray(ML_DSA_PUBLIC_KEY_LEN));
      const otherSignature = await (await scheme.signer(otherKeyPair.privateKey, otherKeyPair.publicKey)).sign(message);
      const verifier = await scheme.verifier(mixedPublicKey);

      expect(await verifier.verify(message, signature), 'valid ML-DSA, invalid ECDSA signature').toBe(false);
      expect(await verifier.verify(message, otherSignature), 'invalid ML-DSA, valid ECDSA signature').toBe(false);
      expect(await verifier.verify(message, concatBytes(signature.subarray(0, ML_DSA_SIGNATURE_LEN), otherSignature.subarray(ML_DSA_SIGNATURE_LEN))), 'both valid').toBe(true);
    });

    it('verify() rejects a valid ECDSA signature with unnecessary sign padding', async () => {
      const mldsaSignature = signature.subarray(0, ML_DSA_SIGNATURE_LEN);
      const rs = decodeEcdsaSigValue(signature.subarray(ML_DSA_SIGNATURE_LEN), P384_LEN)!;
      const r = rs.subarray(0, P384_LEN);
      const s = rs.subarray(P384_LEN);
      const padded = concatBytes(Uint8Array.of(0x30, 2 * (3 + P384_LEN), 0x02, P384_LEN + 1, 0x00), r, Uint8Array.of(0x02, P384_LEN + 1, 0x00), s);
      const paddingRequired = r[0] >= 0x80 && s[0] >= 0x80;
      const verifier = await scheme.verifier(keyPair.publicKey);

      expect(await verifier.verify(message, concatBytes(mldsaSignature, encodeEcdsaSigValue(rs)))).toBe(true);
      expect(await verifier.verify(message, concatBytes(mldsaSignature, padded))).toBe(paddingRequired);
    });

    it('signer() rejects a private key not belonging to the public key', async () => {
      const foreignMldsaKey = concatBytes(otherKeyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN), keyPair.publicKey.subarray(ML_DSA_PUBLIC_KEY_LEN));
      const foreignEcdsaKey = concatBytes(keyPair.publicKey.subarray(0, ML_DSA_PUBLIC_KEY_LEN), otherKeyPair.publicKey.subarray(ML_DSA_PUBLIC_KEY_LEN));

      await expect(scheme.signer(keyPair.privateKey, otherKeyPair.publicKey)).rejects.toThrow('Composite private key does not belong to the public key');
      await expect(scheme.signer(keyPair.privateKey, foreignMldsaKey)).rejects.toThrow('Composite private key does not belong to the public key');
      await expect(scheme.signer(keyPair.privateKey, foreignEcdsaKey)).rejects.toThrow('Composite private key does not belong to the public key');
    });

    it('signer() and verifier() reject keys of invalid length', async () => {
      const longPrivateKey = concatBytes(keyPair.privateKey, Uint8Array.of(0x00));
      const shortPublicKey = keyPair.publicKey.slice(0, scheme.publicKeyLen - 1);

      await expect(scheme.signer(longPrivateKey, keyPair.publicKey)).rejects.toThrow('Invalid composite key material');
      await expect(scheme.signer(keyPair.privateKey, shortPublicKey)).rejects.toThrow('Invalid composite key material');
      await expect(scheme.verifier(shortPublicKey)).rejects.toThrow('Invalid composite key material');
    });

    it.each([
      { field: 'the SEQUENCE header', offset: 1 },
      { field: 'the version', offset: 4 },
      { field: 'the curve OID', offset: 63 }
    ])('signer() rejects an ECPrivateKey deviating in $field', async ({ offset }) => {
      await expect(scheme.signer(flipBit(keyPair.privateKey, ML_DSA_SEED_LEN + offset), keyPair.publicKey)).rejects.toThrow('Invalid composite key material');
    });

    it('verifier() rejects a point, which is not on the curve', async () => {
      await expect(scheme.verifier(flipBit(keyPair.publicKey, keyPair.publicKey.length - 1))).rejects.toThrow('Invalid composite key material');
    });

    it('verifier() rejects a point, which is not in uncompressed form', async () => {
      const compressedPoint = keyPair.publicKey.slice();
      compressedPoint[ML_DSA_PUBLIC_KEY_LEN] = 0x02;

      await expect(scheme.verifier(compressedPoint)).rejects.toThrow('Invalid composite key material');
    });

    it('destroy() makes a signer unusable', async () => {
      const signer = await scheme.signer(keyPair.privateKey, keyPair.publicKey);
      const verifier = await scheme.verifier(keyPair.publicKey);

      signer.destroy();

      expect(await verifier.verify(message, await signer.sign(message))).toBe(false);
    });
  });

  describe('Ecdsa-Sig-Value', () => {
    // examples from draft-ietf-jose-pq-composite-sigs, Section 4.2.1, plus edge cases
    describe.each([
      { name: 'starting with a byte < 0x80', value: '4f' + '11'.repeat(31), der: '0220' + '4f' + '11'.repeat(31) },
      { name: 'starting with a byte >= 0x80', value: 'f3' + '11'.repeat(31), der: '022100' + 'f3' + '11'.repeat(31) },
      { name: 'starting with a zero byte', value: '0007' + '11'.repeat(30), der: '021f' + '07' + '11'.repeat(30) },
      { name: 'starting with a zero byte followed by a byte >= 0x80', value: '0080' + '11'.repeat(30), der: '022000' + '80' + '11'.repeat(30) },
      { name: 'of zero', value: '00'.repeat(32), der: '020100' }
    ])('with a value $name', ({ value, der }) => {
      const other = '4f' + '22'.repeat(31);
      const otherDer = '0220' + other;
      const sequenceHeader = '30' + hex.encode(Uint8Array.of((der.length + otherDer.length) / 2));

      it('encodeEcdsaSigValue()', () => {
        expect(hex.encode(encodeEcdsaSigValue(hex.decode(value + other)))).toBe(sequenceHeader + der + otherDer);
        expect(hex.encode(encodeEcdsaSigValue(hex.decode(other + value)))).toBe(sequenceHeader + otherDer + der);
      });

      it('decodeEcdsaSigValue()', () => {
        expect(decodeEcdsaSigValue(hex.decode(sequenceHeader + der + otherDer), 32)).toEqual(hex.decode(value + other));
        expect(decodeEcdsaSigValue(hex.decode(sequenceHeader + otherDer + der), 32)).toEqual(hex.decode(other + value));
      });
    });

    it.each([
      { name: 'unnecessary sign padding', der: '3007' + '02020001' + '020101' },
      { name: 'a negative integer', der: '3006' + '020180' + '020101' },
      { name: 'an empty integer', der: '3005' + '0200' + '020101' },
      { name: 'an integer exceeding the curve size', der: '3008' + '0203010203' + '020101' },
      { name: 'a long-form length', der: '308106' + '020101' + '020101' },
      { name: 'a long-form integer length', der: '3007' + '02810101' + '020101' },
      { name: 'a wrong sequence length', der: '3007' + '020101' + '020101' },
      { name: 'a wrong sequence tag', der: '3106' + '020101' + '020101' },
      { name: 'a wrong integer tag', der: '3006' + '030101' + '020101' },
      { name: 'a single integer', der: '3003' + '020101' },
      { name: 'three integers', der: '3009' + '020101' + '020101' + '020101' },
      { name: 'an integer exceeding the sequence', der: '3006' + '020101' + '020201' },
      { name: 'trailing bytes', der: '3006' + '020101' + '020101' + '00' },
      { name: 'nothing', der: '' }
    ])('decodeEcdsaSigValue() rejects $name', ({ der }) => {
      expect(decodeEcdsaSigValue(hex.decode(der), 2)).toBeUndefined();
    });
  });
});
