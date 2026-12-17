import { hex } from '@scure/base';
import { describe, expect, it } from 'vitest';
import { HPKE, HpkeContext } from '../../src/common/hpke';
import { UTF8 } from '../../src/common/util';
import { DecapsulationError, XWing } from '../../src/common/xwing';
import vectors from './hpke9.vectors.json';

describe('HPKE', () => {
  // test vectors from draft-ietf-hpke-pq-05, Appendix A.12 (MLKEM768-X25519, SHAKE256, ChaCha20Poly1305, mode_base), as used by cryptomator/jose-java
  describe('draft-ietf-hpke-pq test vectors', () => {
    const vector = vectors.hpkePq;
    const info = hex.decode(vector.info);
    const skRm = hex.decode(vector.skRm);
    const pkRm = hex.decode(vector.pkRm);
    const enc = hex.decode(vector.enc);
    const sharedSecret = hex.decode(vector.sharedSecret);

    it('the recipient key pair is consistent', async () => {
      expect(await XWing.publicKey(skRm)).toEqual(pkRm);
    });

    it('setupS() with the given ikmE reproduces enc', async () => {
      const sender = await HPKE.hpke9().setupS(pkRm, info, hex.decode(vector.ikmE));

      expect(sender.enc).toEqual(enc);
    });

    it('decapsulating enc yields the shared secret', async () => {
      expect(await XWing.decapsulate(enc, skRm)).toEqual(sharedSecret);
    });

    it('combineSecrets() derives key and base_nonce', () => {
      const suiteId = HPKE.suiteId(0x647a, 0x0011, 0x0003); // the vector uses ChaCha20Poly1305, which has the same Nk and Nn as AES-256-GCM

      const derived = HPKE.combineSecrets(suiteId, sharedSecret, info, 32, 12, 64);

      expect(derived.key).toEqual(hex.decode(vector.key));
      expect(derived.baseNonce).toEqual(hex.decode(vector.baseNonce));
    });
  });

  describe('hpke9', () => {
    const hpke = HPKE.hpke9();
    const info = UTF8.encode('info');
    const aad = UTF8.encode('aad');
    const skR = XWing.generatePrivateKey();

    it('is named HPKE-9', () => {
      expect(hpke.baseName).toBe('HPKE-9');
    });

    it('the recipient opens what the sender sealed, message by message', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, skR, info);

      const ct1 = await sender.context.seal(aad, UTF8.encode('first'));
      const ct2 = await sender.context.seal(aad, UTF8.encode('second'));

      expect(UTF8.decode(await recipient.open(aad, ct1))).toBe('first');
      expect(UTF8.decode(await recipient.open(aad, ct2))).toBe('second');
    });

    it('messages can not be opened out of order', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, skR, info);
      await sender.context.seal(aad, UTF8.encode('first'));
      const ct2 = await sender.context.seal(aad, UTF8.encode('second'));

      await expect(recipient.open(aad, ct2)).rejects.toThrow();
    });

    it('open() fails for different associated data', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, skR, info);
      const ct = await sender.context.seal(aad, UTF8.encode('message'));

      await expect(recipient.open(UTF8.encode('other aad'), ct)).rejects.toThrow();
    });

    it('open() fails for different info', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, skR, UTF8.encode('other info'));
      const ct = await sender.context.seal(aad, UTF8.encode('message'));

      await expect(recipient.open(aad, ct)).rejects.toThrow();
    });

    it('open() fails for a different private key', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, XWing.generatePrivateKey(), info);
      const ct = await sender.context.seal(aad, UTF8.encode('message'));

      await expect(recipient.open(aad, ct)).rejects.toThrow();
    });

    it('setupR() rejects a malformed enc', async () => {
      await expect(hpke.setupR(new Uint8Array(XWing.CIPHERTEXT_LEN - 1), skR, info)).rejects.toThrow(DecapsulationError);
    });

    it('a sender context can not open and a recipient context can not seal', async () => {
      const sender = await hpke.setupS(await XWing.publicKey(skR), info);
      const recipient = await hpke.setupR(sender.enc, skR, info);
      const ct = await sender.context.seal(aad, UTF8.encode('message'));

      await expect(sender.context.open(aad, ct)).rejects.toThrow();
      await expect(recipient.seal(aad, UTF8.encode('message'))).rejects.toThrow();
    });
  });

  describe('HpkeContext', () => {
    const baseNonce = hex.decode('ffffffffffffffffffffffff') as Uint8Array<ArrayBuffer>;

    async function context(sequence: number): Promise<HpkeContext> {
      const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
      return new HpkeContext(key, baseNonce, sequence);
    }

    it('still seals at the last sequence number', async () => {
      const ctx = await context(0xFFFFFFFF);

      await expect(ctx.seal(new Uint8Array(), new Uint8Array(1))).resolves.toHaveLength(17);
    });

    it('refuses to seal once the sequence number would wrap and reuse a nonce', async () => {
      const ctx = await context(0xFFFFFFFF);
      await ctx.seal(new Uint8Array(), new Uint8Array(1));

      await expect(ctx.seal(new Uint8Array(), new Uint8Array(1))).rejects.toThrow('HPKE message limit reached');
    });

    it('uses a distinct nonce per message', async () => {
      const ctx = await context(0);

      const ct1 = await ctx.seal(new Uint8Array(), new Uint8Array(1));
      const ct2 = await ctx.seal(new Uint8Array(), new Uint8Array(1));

      expect(ct1).not.toEqual(ct2);
    });
  });
});
