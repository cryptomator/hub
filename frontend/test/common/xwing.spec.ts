import { ml_kem768_x25519 } from '@noble/post-quantum/hybrid.js';
import { hex } from '@scure/base';
import { describe, expect, it } from 'vitest';
import { DecapsulationError, XWing } from '../../src/common/xwing';
import vectors from './hpke9.vectors.json';

describe('XWing', () => {
  // test vectors from draft-irtf-cfrg-concrete-hybrid-kems-04 (MLKEM768-X25519), as used by cryptomator/jose-java
  describe.each(vectors.xwing.map((vector, i) => ({ i: i, ...vector })))('test vector $i', (vector) => {
    const seed = hex.decode(vector.seed);
    const publicKey = hex.decode(vector.encapsulationKey);
    const ciphertext = hex.decode(vector.ciphertext);
    const sharedSecret = hex.decode(vector.sharedSecret);

    it('publicKey() derives the encapsulation key from the seed', async () => {
      expect(await XWing.publicKey(seed)).toEqual(publicKey);
    });

    it('encapsulate() reproduces ciphertext and shared secret for the given randomness', async () => {
      const encapsulation = await XWing.encapsulate(publicKey, hex.decode(vector.randomness));

      expect(encapsulation.ciphertext).toEqual(ciphertext);
      expect(encapsulation.sharedSecret).toEqual(sharedSecret);
    });

    it('decapsulate() recovers the shared secret', async () => {
      expect(await XWing.decapsulate(ciphertext, seed)).toEqual(sharedSecret);
    });
  });

  describe('interoperability with the X-Wing implementation of @noble/post-quantum', () => {
    const seed = XWing.generatePrivateKey();

    it('derives the same public key', async () => {
      expect(await XWing.publicKey(seed)).toEqual(ml_kem768_x25519.keygen(seed).publicKey);
    });

    it('decapsulates what noble encapsulated', async () => {
      const { cipherText, sharedSecret } = ml_kem768_x25519.encapsulate(await XWing.publicKey(seed));

      expect(await XWing.decapsulate(cipherText, seed)).toEqual(sharedSecret);
    });

    it('encapsulates what noble decapsulates', async () => {
      const { ciphertext, sharedSecret } = await XWing.encapsulate(ml_kem768_x25519.keygen(seed).publicKey);

      expect(ml_kem768_x25519.decapsulate(ciphertext, seed)).toEqual(sharedSecret);
    });
  });

  describe('encapsulate()', () => {
    it('yields a different ciphertext and shared secret each time', async () => {
      const publicKey = await XWing.publicKey(XWing.generatePrivateKey());

      const a = await XWing.encapsulate(publicKey);
      const b = await XWing.encapsulate(publicKey);

      expect(a.ciphertext).toHaveLength(XWing.CIPHERTEXT_LEN);
      expect(a.sharedSecret).toHaveLength(XWing.SHARED_SECRET_LEN);
      expect(a.ciphertext).not.toEqual(b.ciphertext);
      expect(a.sharedSecret).not.toEqual(b.sharedSecret);
    });

    it.each([XWing.PUBLIC_KEY_LEN - 1, XWing.PUBLIC_KEY_LEN + 1])('rejects a public key of %i bytes', async (len) => {
      await expect(XWing.encapsulate(new Uint8Array(len))).rejects.toThrow('Invalid public key length');
    });

    it('rejects a public key whose X25519 part is a point of small order', async () => {
      const publicKey = await XWing.publicKey(XWing.generatePrivateKey());
      publicKey.fill(0x00, XWing.PUBLIC_KEY_LEN - 32);

      await expect(XWing.encapsulate(publicKey)).rejects.toThrow();
    });
  });

  describe('decapsulate()', () => {
    const seed = XWing.generatePrivateKey();

    it.each([XWing.CIPHERTEXT_LEN - 1, XWing.CIPHERTEXT_LEN + 1])('rejects a ciphertext of %i bytes', async (len) => {
      await expect(XWing.decapsulate(new Uint8Array(len), seed)).rejects.toThrow(DecapsulationError);
    });

    it('rejects a ciphertext whose X25519 part is a point of small order', async () => {
      const { ciphertext } = await XWing.encapsulate(await XWing.publicKey(seed));
      ciphertext.fill(0x00, XWing.CIPHERTEXT_LEN - 32);

      await expect(XWing.decapsulate(ciphertext, seed)).rejects.toThrow(DecapsulationError);
    });

    it('yields a different shared secret for a different private key', async () => {
      const { ciphertext, sharedSecret } = await XWing.encapsulate(await XWing.publicKey(seed));

      expect(await XWing.decapsulate(ciphertext, XWing.generatePrivateKey())).not.toEqual(sharedSecret);
    });

    it.each([31, 33])('rejects a private key of %i bytes', async (len) => {
      await expect(XWing.decapsulate(new Uint8Array(XWing.CIPHERTEXT_LEN), new Uint8Array(len))).rejects.toThrow('Invalid private key length');
    });
  });
});
