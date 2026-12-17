import { base64urlnopad } from '@scure/base';
import { describe, expect, it } from 'vitest';
import { AkpJwk, HpkePrivateKey, HpkePublicKey, SignaturePrivateKey, SignaturePublicKey } from '../../src/common/jwk';
import { UTF8 } from '../../src/common/util';
import { XWing } from '../../src/common/xwing';
import compositeSigFixture from './compositesig.vectors.json';
import vectors from './hpke9.vectors.json';

describe('AKP JWK', () => {
  // the HPKE-9-KE private JWK from draft-ietf-jose-hpke-pq-pqt, Appendix A.4
  const privateJwk = vectors.jose.privateJwk as AkpJwk;
  const pub = base64urlnopad.decode(privateJwk.pub);

  function jwk(overrides: Record<string, unknown>): Record<string, unknown> {
    const result: Record<string, unknown> = { ...privateJwk, ...overrides };
    Object.keys(result).filter(key => result[key] === undefined).forEach(key => delete result[key]);
    return result;
  }

  describe('HpkePrivateKey', () => {
    it('fromJwk() parses a private JWK, whose "pub" matches the key derived from "priv"', async () => {
      const key = await HpkePrivateKey.fromJwk(privateJwk);

      expect(key.alg).toBe('HPKE-9-KE');
      expect(key.seed).toEqual(base64urlnopad.decode(privateJwk.priv!));
      expect(key.publicKey.bytes).toEqual(pub);
    });

    it('toJwk() restores the JWK', async () => {
      const key = await HpkePrivateKey.fromJwk(privateJwk);

      expect(key.toJwk()).toEqual({ kty: 'AKP', alg: 'HPKE-9-KE', pub: privateJwk.pub, priv: privateJwk.priv });
    });

    it('generate() creates distinct key pairs, which survive a JWK round trip', async () => {
      const a = await HpkePrivateKey.generate();
      const b = await HpkePrivateKey.generate();

      const restored = await HpkePrivateKey.fromJwk(a.toJwk());

      expect(a.publicKey.equals(b.publicKey)).toBe(false);
      expect(restored.seed).toEqual(a.seed);
      expect(restored.publicKey.equals(a.publicKey)).toBe(true);
    });

    it('destroy() wipes the seed', async () => {
      const key = await HpkePrivateKey.generate();

      key.destroy();

      expect(key.seed).toEqual(new Uint8Array(XWing.PRIVATE_KEY_LEN));
    });

    it('fromJwk() rejects a public JWK', async () => {
      await expect(HpkePrivateKey.fromJwk(jwk({ priv: undefined }))).rejects.toThrow('no private key material');
    });

    it('fromJwk() rejects a "pub" of another key pair (RFC 9964, Section 7.4)', async () => {
      const other = await HpkePrivateKey.generate();

      await expect(HpkePrivateKey.fromJwk(jwk({ pub: other.toJwk().pub }))).rejects.toThrow('does not match');
    });

    it('fromJwk() rejects a "pub" with one flipped bit', async () => {
      const flipped = pub.slice();
      flipped[flipped.length - 1] ^= 0x01;

      await expect(HpkePrivateKey.fromJwk(jwk({ pub: base64urlnopad.encode(flipped) }))).rejects.toThrow('does not match');
    });

    it.each([31, 33])('fromJwk() rejects a "priv" of %i bytes', async (len) => {
      await expect(HpkePrivateKey.fromJwk(jwk({ priv: base64urlnopad.encode(new Uint8Array(len)) }))).rejects.toThrow('Invalid AKP key material');
    });

    it('fromJwk() rejects a non-string "priv"', async () => {
      await expect(HpkePrivateKey.fromJwk(jwk({ priv: {} }))).rejects.toThrow('no private key material');
    });
  });

  describe('HpkePublicKey', () => {
    it('fromJwk() parses a public JWK', () => {
      const key = HpkePublicKey.fromJwk(jwk({ priv: undefined }));

      expect(key.alg).toBe('HPKE-9-KE');
      expect(key.bytes).toEqual(pub);
    });

    it('fromJwk() ignores private key material', () => {
      const key = HpkePublicKey.fromJwk(privateJwk);

      expect(key.toJwk()).toEqual({ kty: 'AKP', alg: 'HPKE-9-KE', pub: privateJwk.pub });
    });

    it('thumbprint() computes the RFC 7638 thumbprint, which the test vector uses as "kid"', async () => {
      const thumbprint = await HpkePublicKey.fromJwk(privateJwk).thumbprint();

      expect(base64urlnopad.encode(thumbprint)).toBe(privateJwk.kid);
    });

    it.each([
      { name: 'null', value: null },
      { name: 'a string', value: JSON.stringify(privateJwk) },
      { name: 'an EC key', value: jwk({ kty: 'EC' }) },
      { name: '"pub" missing (RFC 9964, Section 3: REQUIRED)', value: jwk({ pub: undefined }) },
      { name: '"pub" not a string', value: jwk({ pub: {} }) },
      { name: '"pub" not base64url', value: jwk({ pub: '!' }) },
      { name: '"pub" too short', value: jwk({ pub: base64urlnopad.encode(pub.slice(0, 1215)) }) },
      { name: '"pub" too long', value: jwk({ pub: base64urlnopad.encode(new Uint8Array([...pub, 0x00])) }) },
      { name: '"alg" missing', value: jwk({ alg: undefined }) }
    ])('fromJwk() rejects $name', ({ value }) => {
      expect(() => HpkePublicKey.fromJwk(value)).toThrow();
    });

    // a key published for Integrated Encryption (HPKE-9) must not be used for Key Encryption
    it.each(['HPKE-9', 'HPKE-90', 'HPKE-9-KE-', 'hpke-9-ke', 'HPKE-0-KE', 'ECDH-ES+A256KW', ''])('fromJwk() rejects alg "%s"', (alg) => {
      expect(() => HpkePublicKey.fromJwk(jwk({ alg: alg }))).toThrow('Unsupported AKP algorithm');
    });
  });

  // the JWK and JWS from draft-ietf-jose-pq-composite-sigs, Appendix A.1
  describe('Signature keys', () => {
    const vector = compositeSigFixture.vector;
    const { kid, ...privateSigJwk } = vector.jwk;
    const { priv, ...publicSigJwk } = privateSigJwk;
    const [encodedHeader, encodedPayload, encodedSignature] = vector.jws.split('.');
    const message = UTF8.encode(encodedHeader + '.' + encodedPayload);

    it('SignaturePrivateKey.fromJwk() parses a private JWK, whose "priv" belongs to "pub"', async () => {
      const key = await SignaturePrivateKey.fromJwk(vector.jwk);

      expect(key.alg).toBe(vector.jwk.alg);
      expect(key.toJwk()).toEqual(privateSigJwk);
      expect(key.publicKey.toJwk()).toEqual(publicSigJwk);
    });

    it('SignaturePublicKey.fromJwk() ignores private key material', async () => {
      const key = await SignaturePublicKey.fromJwk(vector.jwk);

      expect(key.alg).toBe(vector.jwk.alg);
      expect(key.toJwk()).toEqual(publicSigJwk);
    });

    it('thumbprint() computes the RFC 7638 thumbprint, which the test vector uses as "kid"', async () => {
      const thumbprint = await (await SignaturePublicKey.fromJwk(publicSigJwk)).thumbprint();

      expect(base64urlnopad.encode(thumbprint)).toBe(kid);
    });

    it('verify() accepts the signature of the JWS', async () => {
      const key = await SignaturePublicKey.fromJwk(publicSigJwk);

      expect(await key.verify(message, base64urlnopad.decode(encodedSignature))).toBe(true);
      expect(await key.verify(UTF8.encode(encodedHeader + '.'), base64urlnopad.decode(encodedSignature))).toBe(false);
    });

    it('generate() creates distinct key pairs, which survive a JWK round trip', async () => {
      const key = await SignaturePrivateKey.generate('ML-DSA-65-ES384');
      const otherKey = await SignaturePrivateKey.generate('ML-DSA-65-ES384');
      const restored = await SignaturePrivateKey.fromJwk(JSON.parse(JSON.stringify(key.toJwk())));
      const restoredPublicKey = await SignaturePublicKey.fromJwk(JSON.parse(JSON.stringify(key.publicKey.toJwk())));

      expect(key.publicKey.equals(otherKey.publicKey)).toBe(false);
      expect(restored.publicKey.equals(key.publicKey)).toBe(true);
      expect(await restoredPublicKey.verify(message, await restored.sign(message))).toBe(true);
      expect(await otherKey.publicKey.verify(message, await restored.sign(message))).toBe(false);
    });

    it('destroy() wipes the private key', async () => {
      const key = await SignaturePrivateKey.generate('ML-DSA-65-ES384');

      key.destroy();

      expect(base64urlnopad.decode(key.toJwk().priv!).every(b => b === 0x00)).toBe(true);
      expect(await key.publicKey.verify(message, await key.sign(message))).toBe(false);
    });

    it('SignaturePrivateKey.fromJwk() rejects a public JWK', async () => {
      await expect(SignaturePrivateKey.fromJwk(publicSigJwk)).rejects.toThrow('JWK contains no private key material');
    });

    it('SignaturePrivateKey.fromJwk() rejects a "pub" of another key pair (RFC 9964, Section 7.4)', async () => {
      const otherKey = await SignaturePrivateKey.generate('ML-DSA-65-ES384');
      const inconsistentJwk = { ...privateSigJwk, pub: otherKey.publicKey.toJwk().pub };

      await expect(SignaturePrivateKey.fromJwk(inconsistentJwk)).rejects.toThrow('Composite private key does not belong to the public key');
    });

    // a key published for one algorithm must not be used with another, and no other (possibly weaker) combination is accepted
    it.each(['ML-DSA-65', 'ML-DSA-65-ES256', 'ML-DSA-44-ES256', 'ML-DSA-87-ES384', 'ML-DSA-65-Ed25519', 'ES384', 'HPKE-9-KE', 'ml-dsa-65-es384', '', undefined])('fromJwk() rejects alg "%s"', async (alg) => {
      await expect(SignaturePublicKey.fromJwk({ ...publicSigJwk, alg: alg })).rejects.toThrow('Unsupported AKP algorithm');
      await expect(SignaturePrivateKey.fromJwk({ ...privateSigJwk, alg: alg })).rejects.toThrow('Unsupported AKP algorithm');
    });

    it('HpkePublicKey.fromJwk() rejects a signature key', () => {
      expect(() => HpkePublicKey.fromJwk(publicSigJwk)).toThrow('Unsupported AKP algorithm');
    });
  });
});
