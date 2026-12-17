import { base64, base64urlnopad } from '@scure/base';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { UnwrapKeyError } from '../../src/common/crypto';
import { ConcatKDF, ECDH_ES, ECDH_P384, EncryptedJWE, JWE, JWEHeader, PBES2, Recipient } from '../../src/common/jwe';
import { HpkePrivateKey } from '../../src/common/jwk';
import { UTF8 } from '../../src/common/util';
import { XWing } from '../../src/common/xwing';
import vectors from './hpke9.vectors.json';

describe('JWE', () => {
  describe('NIST SP 800-56A Rev. 2 Section 5.8.1', () => {
    it('should fulfill test vectors', async () => {
      const z = new Uint8Array([158, 86, 217, 29, 129, 113, 53, 211, 114, 131, 66, 131, 191, 132, 38, 156, 251, 49, 110, 163, 218, 128, 106, 72, 246, 218, 167, 121, 140, 254, 144, 196]);
      const algorithmId = new Uint8Array([0, 0, 0, 7, 65, 49, 50, 56, 71, 67, 77]);
      const partyUInfo = new Uint8Array([0, 0, 0, 5, 65, 108, 105, 99, 101]);
      const partyVInfo = new Uint8Array([0, 0, 0, 3, 66, 111, 98]);
      const suppPubInfo = new Uint8Array([0, 0, 0, 128]);

      const otherInfo = new Uint8Array([...algorithmId, ...partyUInfo, ...partyVInfo, ...new Uint8Array(suppPubInfo)]);
      const derivedKey = await ConcatKDF.kdf(z, 16, otherInfo);
      expect(new Uint8Array(derivedKey)).toEqual(new Uint8Array([86, 170, 141, 234, 248, 35, 109, 32, 92, 34, 40, 205, 113, 167, 16, 26]));
    });
  });

  describe('JWE serialization for single recipient', () => {
    const jwe = new EncryptedJWE('protectedHeader', [{ encrypted_key: 'encryptedKey', header: { kid: 'alice' } }], 'iv', 'ciphertext', 'tag');

    it('compactSerialization', () => {
      const token = jwe.toCompact();

      expect(token).to.eq('protectedHeader.encryptedKey.iv.ciphertext.tag');
    });

    it('jsonSerialization', () => {
      const token = jwe.toJson();

      expect(token.protected).to.eq('protectedHeader');
      expect(token.iv).to.eq('iv');
      expect(token.ciphertext).to.eq('ciphertext');
      expect(token.tag).to.eq('tag');
      expect(token.recipients[0].encrypted_key).to.eq('encryptedKey');
      expect(token.recipients[0].header.kid).to.eq('alice');
    });
  });

  describe('JWE serialization for multiple recipients', () => {
    const recipients = [
      { encrypted_key: 'encryptedKey1', header: { kid: 'alice' } },
      { encrypted_key: 'encryptedKey2', header: { kid: 'bob' } }
    ];
    const jwe = new EncryptedJWE('protectedHeader', recipients, 'iv', 'ciphertext', 'tag');

    it('compactSerialization', () => {
      expect(() => jwe.toCompact()).to.throw('requires exactly one recipient');
    });

    it('jsonSerialization', () => {
      const token = jwe.toJson();

      expect(token.protected).to.eq('protectedHeader');
      expect(token.iv).to.eq('iv');
      expect(token.ciphertext).to.eq('ciphertext');
      expect(token.tag).to.eq('tag');
      expect(token.recipients[0].encrypted_key).to.eq('encryptedKey1');
      expect(token.recipients[0].header.kid).to.eq('alice');
      expect(token.recipients[1].encrypted_key).to.eq('encryptedKey2');
      expect(token.recipients[1].header.kid).to.eq('bob');
    });
  });

  describe('JWE header layout', () => {
    const orig = { hello: 'world' };
    let recipient: Recipient;

    beforeEach(async () => {
      const kek = await crypto.subtle.generateKey({ name: 'AES-KW', length: 256 }, false, ['wrapKey', 'unwrapKey']);
      recipient = Recipient.a256kw('kw', kek);
    });

    it('toCompact() moves all params into the protected header', async () => {
      const token = await JWE.build(orig, { cty: 'json' }).withRecipients(recipient).toCompact();

      const header = JWE.parseCompact(token).header;
      expect(header).to.deep.eq({ cty: 'json', enc: 'A256GCM', kid: 'kw', alg: 'A256KW' });
    });

    it('toJson() keeps alg and kid per recipient, even for a single recipient', async () => {
      const json = await JWE.build(orig, { cty: 'json' }).withRecipients(recipient).toJson();

      expect(JWE.parseJson(json).header).to.deep.eq({ cty: 'json', enc: 'A256GCM' });
      expect(json.recipients[0].header).to.deep.eq({ kid: 'kw', alg: 'A256KW' });
      await expect(JWE.parseJson(json).decrypt(recipient)).resolves.toEqual(orig);
    });

    it('toCompact() rejects multiple recipients', async () => {
      await expect(JWE.build(orig).withRecipients(recipient, recipient).toCompact()).rejects.toThrow('exactly one recipient');
    });

    it('can only be serialized once', async () => {
      const pending = JWE.build(orig).withRecipients(recipient);
      await pending.toJson();

      await expect(pending.toCompact()).rejects.toThrow('already been encrypted');
    });
  });

  describe('JWE using alg: ECDH-ES+A256KW', () => {
    it('x = decrypt(encrypt(x, pubKey), privKey)', async () => {
      // pkcs8: ME8CAQAwEAYHKoZIzj0CAQYFK4EEACIEODA2AgEBBDEA6QybmBitf94veD5aCLr7nlkF5EZpaXHCfq1AXm57AKQyGOjTDAF9EQB28fMywTDQ:
      const publicKeyJwk: JsonWebKey = {
        kty: 'EC',
        crv: 'P-384',
        x: 'RxQR-NRN6Wga01370uBBzr2NHDbKIC56tPUEq2HX64RhITGhii8Zzbkb1HnRmdF0',
        y: 'aq6uqmUy4jUhuxnKxsv59A6JeK7Unn-mpmm3pQAygjoGc9wrvoH4HWJSQYUlsXDu'
      };
      const privateKeyJwk: JsonWebKey = {
        ...publicKeyJwk,
        d: '6QybmBitf94veD5aCLr7nlkF5EZpaXHCfq1AXm57AKQyGOjTDAF9EQB28fMywTDQ'
      };
      const recipientPublicKey = await crypto.subtle.importKey('jwk', publicKeyJwk, ECDH_P384, false, []);
      const recipientPrivateKey = await crypto.subtle.importKey('jwk', privateKeyJwk, ECDH_P384, true, ['deriveBits']);

      const orig = { hello: 'world' };

      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.ecdhEs('alice', recipientPublicKey)).toCompact());

      const decrypted = await jwe.decrypt(Recipient.ecdhEs('alice', recipientPrivateKey));
      expect(decrypted).to.deep.eq(orig);
    });

    it('decrypt ECDH-ES', async () => {
      // JWE generated by https://dinochiesa.github.io/jwt/
      const jwe = 'eyJhbGciOiJFQ0RILUVTIiwiZW5jIjoiQTI1NkdDTSIsImVwayI6eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6InpMYlRUN3M5d3lZeGpHdGZxeHVDQk81TTNTMTlNRzJHUGJzTlJhMFEwT2MiLCJ5IjoiTGpmVG9jLXpIcWRqcHA4VURPSl9aS1JLQ0FoSGpSSmFGS0FJbjdTR1RXdyJ9fQ..30WmoR8Qp1VA5NMr.TBRC30hVRwi_W_HIe03JWNY.zvfl5wQuG8vhUjhr1-f8jQ';
      const rawRecipientPrivateKey = base64.decode('MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgzMoA2cm0rNRLA3zZa2VzYxd1QLFTdOxsMQ+6V6faoLmhRANCAAR4M7kZS/VdkdOQG56ELvL2/3L8ti+yQeQBv0BuyUJqWHMOv13VLZOKTnvtFrAZbjM6lONayft9qSr43thfj1Pb') as Uint8Array<ArrayBuffer>;
      const recipientPrivateKey = await crypto.subtle.importKey('pkcs8', rawRecipientPrivateKey, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
      const orig = { hello: 'world' };
      const recipient = Recipient.ecdhEs('alice', recipientPrivateKey);

      const decrypted = await JWE.parseCompact(jwe).decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });

    it('decrypt ECDH-ES+A256KW 1', async () => {
      // JWE generated by https://dinochiesa.github.io/jwt/
      const jwe = 'eyJlcGsiOnsia3R5IjoiRUMiLCJjcnYiOiJQLTI1NiIsIngiOiJGX3lIQWlEQkNMajdVdW43NXZtTGpsSkRnSFRmVnFPUW51X0g0cGhNbjVZIiwieSI6IlFMRThtd1V2M0tDU3pjNmtqT0R2QnhEQjFqRFdUVnE1N052UlpUcFZNZFUifSwiZW5jIjoiQTI1NkdDTSIsImFsZyI6IkVDREgtRVMrQTI1NktXIn0.ziLX2llBDAO0Ha_EV2QyLVGo47qN0c2QpSt-tu35yn8t6Q-elpVG3A.QXT0c27wNHVbvcQN.z82EXvOQ_IWaCGcSmlizzFY.JkrlVlJin8E4uH4WEjPs0w';
      const rawRecipientPrivateKey = base64.decode('MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg8w/B3QWfLRwtt+pCYScLE8CzqWOYGYl/t2gwmb89AA2hRANCAAR/S7NvYpmAinsrGaDaFNmN8eQFRpwc5alP4Clu8hV//hcrN9DMHGbO2lsKk//ktpUNXt4Fj4UIsBw3ABUchbxI') as Uint8Array<ArrayBuffer>;
      const recipientPrivateKey = await crypto.subtle.importKey('pkcs8', rawRecipientPrivateKey, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
      const orig = { hello: 'world' };
      const recipient = Recipient.ecdhEs('alice', recipientPrivateKey);

      const decrypted = await JWE.parseCompact(jwe).decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });

    // 

    it('decrypt ECDH-ES+A256KW 2', async () => {
      // JWE generated by nimbus-jose-jwt
      const jwe = 'eyJlcGsiOnsia3R5IjoiRUMiLCJjcnYiOiJQLTM4NCIsIngiOiJDMndad2lrUUc2NFVjNWdHRHV4VWhVb0dHbEpDVnI4ZHFjMFZkelZIUDl3WUtmSTNCYl8tVnQ3VGtfRER5N1RoIiwieSI6IlNTMTNRS18wLWJYQ1J4OHkyZXFETUNPU0I5OUhqOGtHQWh3b2hzWmwwYi1vamdiTzBsNUpKQW4wYmFCTWE4d1YifSwiZW5jIjoiQTI1NkdDTSIsImFsZyI6IkVDREgtRVMrQTI1NktXIn0.VZPzMmLm31EfxoOhVmLRIu0ILMs473FKeLd8jhaCrzHlLhXS0S2VSA.7W9iNEn-1B1PnfuQ.6y_7YaOXUCCXvuaxwbHLtpc.yHRzBceUHw6huMv4jFApxg';
      const privateKeyJwk: JsonWebKey = { 'kty': 'EC', 'crv': 'P-384', 'x': 'I47LcQjeZZ5_HxIbw3e5nwaA2S7BFr0CFfiGaay9q3OTNNxFm-O4pjQ2wntSS3hu', 'y': 'mDFWsM-fkpHpM6JmJczl31PkjrfCbz6B_IhYcMKsJc3NBIO1ALRvmsjrX0aTRH_e', 'd': 'tgit5ED1PpM6rwIDqMovYkKSZ8n5V05wc_sHi-AiqwM9atiTsO3w2E2wDa-L1lFN' };
      const privateKey = await crypto.subtle.importKey('jwk', privateKeyJwk, { name: 'ECDH', namedCurve: 'P-384' }, false, ['deriveBits']);
      const orig = { hello: 'world' };
      const recipient = Recipient.ecdhEs('alice', privateKey);

      const decrypted = await JWE.parseCompact(jwe).decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });
  });

  describe('JWE using alg: PBES2-HS512+A256KW', () => {
    it('x = decrypt(encrypt(x, pass), pass)', async () => {
      const orig = { hello: 'world' };
      const recipient = Recipient.pbes2('password', 'topsecret', 1000);

      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(recipient).toCompact());

      const decrypted = await jwe.decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });

    it('encrypt JWE used in Java unit tests', async () => {
      const orig = { key: 'ME8CAQAwEAYHKoZIzj0CAQYFK4EEACIEODA2AgEBBDEA6QybmBitf94veD5aCLr7nlkF5EZpaXHCfq1AXm57AKQyGOjTDAF9EQB28fMywTDQ' };

      const recipient = Recipient.pbes2('password', '123456', 1000);
      const token = await JWE.build(orig).withRecipients(recipient).toCompact();

      expect(token).to.not.be.undefined;
    });

    it('decrypt PBES2-HS512+A256KW', async () => {
      // JWE generated by nimbus-jose-jwt
      const jwe = 'eyJwMnMiOiI1REp2cFJVTzJkOWlUdjdHc24wTlp3IiwicDJjIjoxMDAwLCJlbmMiOiJBMjU2R0NNIiwiYWxnIjoiUEJFUzItSFM1MTIrQTI1NktXIn0.uOPjfcgWobRPtoO124qLyv9XSRWEw1rmdzDqroH6iTBQyyNMKIjdPw.dIH9LVbMH5aAmCMj.hsIdH2JSliAV2ueFErovkHY.OA2nayTnJYTQO04HGvlaMA';
      const orig = { hello: 'world' };

      const recipient = Recipient.pbes2('password', 'topsecret');

      const decrypted = await JWE.parseCompact(jwe).decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });

    it('refuses to encrypt with an out-of-range iteration count', () => {
      expect(() => Recipient.pbes2('password', 'topsecret', PBES2.MIN_ITERATION_COUNT - 1)).toThrow('Unsupported PBKDF2 iteration count');
      expect(() => Recipient.pbes2('password', 'topsecret', PBES2.MAX_ITERATION_COUNT + 1)).toThrow('Unsupported PBKDF2 iteration count');
    });

    describe('rejects unauthenticated p2c outside of the permitted range', () => {
      const recipient = Recipient.pbes2('password', 'topsecret', 1000);

      // re-encodes the protected header of a legitimate compact JWE with the given p2c, simulating a tampered token:
      async function withTamperedP2c(p2c: unknown): Promise<EncryptedJWE> {
        const [protectedHeader, ...rest] = (await JWE.build({ hello: 'world' }).withRecipients(recipient).toCompact()).split('.');
        const header = JSON.parse(new TextDecoder().decode(base64urlnopad.decode(protectedHeader)));
        const tamperedHeader = base64urlnopad.encode(new TextEncoder().encode(JSON.stringify({ ...header, p2c: p2c })));
        return JWE.parseCompact([tamperedHeader, ...rest].join('.'));
      }

      it('rejects an excessive p2c without running the KDF', async () => {
        const jwe = await withTamperedP2c(2 ** 31);

        await expect(jwe.decrypt(recipient)).rejects.toThrow('Unsupported PBKDF2 iteration count');
      });

      it('rejects a downgraded p2c', async () => {
        const jwe = await withTamperedP2c(PBES2.MIN_ITERATION_COUNT - 1);

        await expect(jwe.decrypt(recipient)).rejects.toThrow('Unsupported PBKDF2 iteration count');
      });

      it('rejects a non-integer p2c', async () => {
        const jwe = await withTamperedP2c(1000.5);

        await expect(jwe.decrypt(recipient)).rejects.toThrow('Unsupported PBKDF2 iteration count');
      });
    });
  });

  describe('JWE using alg: A256KW', () => {
    it('x = decrypt(encrypt(x, kek), kek)', async () => {
      const kek = await crypto.subtle.generateKey({ name: 'AES-KW', length: 256 }, false, ['wrapKey', 'unwrapKey']);
      const orig = { hello: 'world' };
      const recipient = Recipient.a256kw('kw', kek);

      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(recipient).toCompact());

      const decrypted = await jwe.decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });

    it('decrypt', async () => {
      // JWE generated by https://dinochiesa.github.io/jwt/
      const jwe = 'eyJhbGciOiJBMjU2S1ciLCJlbmMiOiJBMjU2R0NNIn0.JTSrGbw4XEKXYFTC7siTT7DIZUX2SogThcLKXgxe0FPK3Fi8ckjr9A.zQx0t4qoTVIc-h5f.cmqzZ-md3cvdTNH9FWbKOsw.DCdGhmdwjoYKIuNC5zgQJQ';
      const rawKek = base64urlnopad.decode('y_uxz8iAtcOXlqMYpm2jASvDWokpCYMtwkthFSK6IF0') as Uint8Array<ArrayBuffer>;
      const kek = await crypto.subtle.importKey('raw', rawKek, 'AES-KW', false, ['unwrapKey']);
      const orig = { hello: 'world' };
      const recipient = Recipient.a256kw('kw', kek);

      const decrypted = await JWE.parseCompact(jwe).decrypt(recipient);
      expect(decrypted).to.deep.eq(orig);
    });
  });

  describe('JWE using alg: HPKE-9-KE', () => {
    const orig = { hello: 'world' };
    let privateKey: HpkePrivateKey;

    beforeAll(async () => {
      privateKey = await HpkePrivateKey.generate();
    });

    it('x = decrypt(encrypt(x, pubKey), privKey) in compact serialization', async () => {
      const compact = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toCompact();

      const jwe = JWE.parseCompact(compact);

      expect(jwe.header.alg).to.eq('HPKE-9-KE');
      expect(jwe.header.enc).to.eq('A256GCM');
      expect(jwe.header.kid).to.eq('kid');
      expect(base64urlnopad.decode(jwe.header.ek!)).to.have.length(XWing.CIPHERTEXT_LEN);
      expect(base64urlnopad.decode(compact.split('.')[1])).to.have.length(32 + 16); // CEK and AEAD tag
      expect(await jwe.decrypt(Recipient.hpke9Ke('kid', privateKey))).to.deep.eq(orig);
    });

    it('x = decrypt(encrypt(x, pubKey), privKey) in JSON serialization with further recipients', async () => {
      const otherKey = await HpkePrivateKey.generate();
      const json = await JWE.build(orig).withRecipients(
        Recipient.hpke9Ke('alice', privateKey.publicKey),
        Recipient.hpke9Ke('bob', otherKey.publicKey),
        Recipient.pbes2('carol', 'topsecret', PBES2.MIN_ITERATION_COUNT)
      ).toJson();

      const jwe = JWE.parseJson(json);

      expect(json.recipients.map(r => r.header.alg)).to.deep.eq(['HPKE-9-KE', 'HPKE-9-KE', 'PBES2-HS512+A256KW']);
      expect(json.recipients[0].header.ek).to.not.eq(json.recipients[1].header.ek);
      expect(await jwe.decrypt(Recipient.hpke9Ke('alice', privateKey))).to.deep.eq(orig);
      expect(await jwe.decrypt(Recipient.hpke9Ke('bob', otherKey))).to.deep.eq(orig);
      expect(await jwe.decrypt(Recipient.pbes2('carol', 'topsecret'))).to.deep.eq(orig);
    });

    it('decrypt test vector from draft-ietf-jose-hpke-pq-pqt, Appendix A.4', async () => {
      const recipient = Recipient.hpke9Ke('', await HpkePrivateKey.fromJwk(vectors.jose.privateJwk));

      const decrypted = await JWE.parseCompact(vectors.jose.compactJwe).decryptToBytes(recipient);

      expect(UTF8.decode(decrypted)).to.eq(vectors.jose.payload);
    });

    it('decrypt JWE created by cryptomator/jose-java', async () => {
      const recipient = Recipient.hpke9Ke('', await HpkePrivateKey.fromJwk(vectors.joseJava.privateJwk));

      const decrypted = await JWE.parseCompact(vectors.joseJava.compactJwe).decrypt(recipient);

      expect(decrypted).to.deep.eq(JSON.parse(vectors.joseJava.payload));
    });

    it('forKey() chooses the algorithm the key is bound to', async () => {
      const ecdhKey = await crypto.subtle.generateKey(ECDH_P384, false, ['deriveBits']);

      const hpkeJwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.forKey('kid', privateKey.publicKey)).toCompact());
      const ecdhJwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.forKey('kid', ecdhKey.publicKey)).toCompact());

      expect(hpkeJwe.header.alg).to.eq('HPKE-9-KE');
      expect(ecdhJwe.header.alg).to.eq('ECDH-ES+A256KW');
      expect(await hpkeJwe.decrypt(Recipient.forKey('kid', privateKey))).to.deep.eq(orig);
      expect(await ecdhJwe.decrypt(Recipient.forKey('kid', ecdhKey.privateKey))).to.deep.eq(orig);
    });

    it('can not decrypt with a different private key', async () => {
      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toCompact());
      const otherKey = await HpkePrivateKey.generate();

      await expect(jwe.decrypt(Recipient.hpke9Ke('kid', otherKey))).rejects.toThrow(UnwrapKeyError);
    });

    it('can not decrypt a JWE of a different algorithm', async () => {
      const ecdhKey = await crypto.subtle.generateKey(ECDH_P384, false, ['deriveBits']);
      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.ecdhEs('kid', ecdhKey.publicKey)).toCompact());

      await expect(jwe.decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow('Missing or invalid header parameters.');
    });

    it('rejects a tampered "ek"', async () => {
      const json = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toJson();
      const ek = base64urlnopad.decode(json.recipients[0].header.ek!);
      ek[0] ^= 0x01;
      json.recipients[0].header.ek = base64urlnopad.encode(ek);

      await expect(JWE.parseJson(json).decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow(UnwrapKeyError);
    });

    it('rejects a truncated "ek"', async () => {
      const json = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toJson();
      json.recipients[0].header.ek = base64urlnopad.encode(base64urlnopad.decode(json.recipients[0].header.ek!).slice(1));

      await expect(JWE.parseJson(json).decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow(UnwrapKeyError);
    });

    it('rejects a missing "ek"', async () => {
      const json = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toJson();
      delete json.recipients[0].header.ek;

      await expect(JWE.parseJson(json).decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow('Missing or invalid header parameters.');
    });

    it('rejects a JWE using HPKE mode_psk', async () => {
      const json = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toJson();
      json.recipients[0].header.psk_id = 'cHNr';

      await expect(JWE.parseJson(json).decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow('HPKE mode_psk is not supported.');
    });

    it('binds the encrypted key to "enc"', async () => {
      const compact = await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toCompact();
      const [protectedHeader, ...rest] = compact.split('.');
      const header = { ...JSON.parse(UTF8.decode(base64urlnopad.decode(protectedHeader))), enc: 'A128GCM' };
      const tampered = [base64urlnopad.encode(UTF8.encode(JSON.stringify(header))), ...rest].join('.');

      await expect(JWE.parseCompact(tampered).decrypt(Recipient.hpke9Ke('kid', privateKey))).rejects.toThrow(UnwrapKeyError);
    });

    it('encryption requires a public key, decryption a private key', async () => {
      const jwe = JWE.parseCompact(await JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey.publicKey)).toCompact());

      await expect(JWE.build(orig).withRecipients(Recipient.hpke9Ke('kid', privateKey)).toCompact()).rejects.toThrow('Recipient public key required.');
      await expect(jwe.decrypt(Recipient.hpke9Ke('kid', privateKey.publicKey))).rejects.toThrow('Recipient private key required.');
    });
  });

  describe('JWE with "crit" header parameter', () => {
    const orig = { hello: 'world' };
    const protectedHeader: JWEHeader = { crit: ['org.example.ext'], 'org.example.ext': 42 };
    let recipient: Recipient;

    beforeEach(async () => {
      const kek = await crypto.subtle.generateKey({ name: 'AES-KW', length: 256 }, false, ['wrapKey', 'unwrapKey']);
      recipient = Recipient.a256kw('kw', kek);
    });

    it('decrypts if all critical params are understood', async () => {
      const jwe = JWE.parseJson(await JWE.build(orig, protectedHeader).withRecipients(recipient).toJson());

      const decrypted = await jwe.decrypt(recipient, ['org.example.ext']);
      expect(decrypted).to.deep.eq(orig);
    });

    it('rejects if a critical param is not understood', async () => {
      const jwe = JWE.parseJson(await JWE.build(orig, protectedHeader).withRecipients(recipient).toJson());

      await expect(jwe.decrypt(recipient)).rejects.toThrow('Unsupported critical header parameter: org.example.ext');
    });

    it('rejects if a critical param is listed but missing', async () => {
      const jwe = JWE.parseJson(await JWE.build(orig, { crit: ['org.example.ext'] }).withRecipients(recipient).toJson());

      await expect(jwe.decrypt(recipient, ['org.example.ext'])).rejects.toThrow('Critical header parameter is missing: org.example.ext');
    });

    it('rejects if "crit" lists a registered param', async () => {
      const jwe = JWE.parseJson(await JWE.build(orig, { crit: ['enc'] }).withRecipients(recipient).toJson());

      await expect(jwe.decrypt(recipient, ['enc'])).rejects.toThrow('must not list registered header parameter: enc');
    });

    it('rejects if "crit" is not integrity protected', async () => {
      const json = await JWE.build(orig).withRecipients(recipient).toJson();
      json.recipients[0].header.crit = ['org.example.ext'];

      await expect(JWE.parseJson(json).decrypt(recipient, ['org.example.ext'])).rejects.toThrow('"crit" must be integrity protected');
    });
  });

  describe('PBES2', () => {
    /**
     * Test vectors from https://www.rfc-editor.org/rfc/rfc7517#appendix-C.4
     */
    it('should derive expected key using PBES2', async () => {
      const saltInput = Uint8Array.of(217, 96, 147, 112, 150, 117, 70, 247, 127, 8, 155, 137, 174, 42, 80, 215);
      const iterations = 4096;
      const password = 'Thus from my lips, by yours, my sin is purged.';

      const wrappingKey = await PBES2.deriveWrappingKey(password, 'PBES2-HS256+A128KW', saltInput, iterations, true);
      const rawKey = await crypto.subtle.exportKey('raw', wrappingKey);
      expect(new Uint8Array(rawKey)).toEqual(Uint8Array.of(110, 171, 169, 92, 129, 92, 109, 117, 233, 242, 116, 233, 170, 14,
        24, 75));
    });
  });

  describe('ECDH_ES', () => {
    // Test vectors from https://www.rfc-editor.org/rfc/rfc7518#appendix-C
    const alicePub: JsonWebKey = {
      kty: 'EC',
      crv: 'P-256',
      x: 'gI0GAILBdu7T53akrFmMyGcsF3n5dO7MmwNBHKW5SV0',
      y: 'SLW_xSffzlPWrHEVI30DHM_4egVwt3NQqeUD7nMFpps'
    };
    const alicePriv: JsonWebKey = {
      ...alicePub,
      d: '0_NxaRPUMQoAJt50Gz8YiTr8gRTwyEaCumd-MToTmIo'
    };
    let alice: CryptoKey;
    const bobPub: JsonWebKey = {
      kty: 'EC',
      crv: 'P-256',
      x: 'weNJy2HscCSM6AEDTDg04biOvhFhyyWvOHQfeF_PxMQ',
      y: 'e8lnCO-AlStT-NJVX-crhB7QRYhiix03illJOVAOyck'
    };
    let bob: CryptoKey;

    beforeEach(async () => {
      const importParams: EcKeyImportParams = { name: 'ECDH', namedCurve: 'P-256' };
      alice = await crypto.subtle.importKey('jwk', alicePriv, importParams, false, ['deriveBits']);
      bob = await crypto.subtle.importKey('jwk', bobPub, importParams, false, []);
      expect(alice.type).toEqual('private');
      expect(bob.type).toEqual('public');
    });

    it('should derive expected key using ECDH-ES', async () => {
      // Test vectors from https://www.rfc-editor.org/rfc/rfc7518#appendix-C
      const apu = new Uint8Array([65, 108, 105, 99, 101]);
      const apv = new Uint8Array([66, 111, 98]);
      const header: JWEHeader = {
        alg: 'ECDH-ES', // not relevant for this test
        enc: 'A128GCM',
        epk: alicePub,
        apu: base64urlnopad.encode(apu),
        apv: base64urlnopad.encode(apv)
      };
      const derived = await ECDH_ES.deriveContentKey(bob, alice, 256, 16, header, true);
      const derivedBytes = await crypto.subtle.exportKey('raw', derived);
      expect(new Uint8Array(derivedBytes)).toEqual(new Uint8Array([86, 170, 141, 234, 248, 35, 109, 32, 92, 34, 40, 205, 113, 167, 16, 26]));
    });

    it('should derive content key despite missing apu/apv', async () => {
      const header: JWEHeader = {
        alg: 'ECDH-ES', // not relevant for this test
        enc: 'A128GCM',
        epk: alicePub,
        apu: undefined,
        apv: undefined
      };
      const derived = await ECDH_ES.deriveContentKey(bob, alice, 256, 16, header, true);
      const derivedBytes = await crypto.subtle.exportKey('raw', derived);
      expect(new Uint8Array(derivedBytes)).toEqual(new Uint8Array([187, 151, 171, 93, 14, 133, 109, 143, 143, 192, 62, 38, 91, 36, 42, 125]));
    });
  });
});
