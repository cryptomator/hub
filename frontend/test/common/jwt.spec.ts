import { base64urlnopad } from '@scure/base';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { SignaturePrivateKey } from '../../src/common/jwk';
import { JWT, JWTHeader } from '../../src/common/jwt';
import { UTF8 } from '../../src/common/util';

describe('JWT', () => {
  describe('RFC 7515 / RFC 7519', () => {
    let signerKey: CryptoKeyPair;

    beforeEach(async () => {
      const signerPublicJwk: JsonWebKey = {
        kty: 'EC',
        crv: 'P-384',
        // key coordinates from MDN examples:
        x: 'SzrRXmyI8VWFJg1dPUNbFcc9jZvjZEfH7ulKI1UkXAltd7RGWrcfFxqyGPcwu6AQ',
        y: 'hHUag3OvDzEr0uUQND4PXHQTXP5IDGdYhJhL-WLKjnGjQAw0rNGy5V29-aV-yseW'
      };
      const signerPrivateJwk: JsonWebKey = {
        ...signerPublicJwk,
        // key coordinates from MDN examples:
        d: 'wouCtU7Nw4E8_7n5C1-xBjB4xqSb_liZhYMsy8MGgxUny6Q8NCoH9xSiviwLFfK_',
      };
      signerKey = {
        privateKey: await crypto.subtle.importKey('jwk', signerPrivateJwk, { name: 'ECDSA', namedCurve: 'P-384' }, false, ['sign']),
        publicKey: await crypto.subtle.importKey('jwk', signerPublicJwk, { name: 'ECDSA', namedCurve: 'P-384' }, true, ['verify'])
      };
    });

    it('es384sign()', async () => {
      const encodedHeader = 'eyJhbGciOiJFUzM4NCIsInR5cCI6IkpXVCIsImI2NCI6dHJ1ZX0';
      const encodedPayload = 'eyJmb28iOjQyLCJiYXIiOiJsb2wiLCJvYmoiOnsibmVzdGVkIjp0cnVlfX0';

      const encodedSignature = await JWT.es384sign(encodedHeader, encodedPayload, signerKey.privateKey);

      expect(encodedSignature).toBeTypeOf('string');
    });

    it('es384verify() a valid signature', async () => {
      const jwt = 'eyJhbGciOiJFUzM4NCIsInR5cCI6IkpXVCIsImI2NCI6dHJ1ZX0.eyJmb28iOjQyLCJiYXIiOiJsb2wiLCJvYmoiOnsibmVzdGVkIjp0cnVlfX0.9jS7HDRkbwEbmJ_cpkFHcQuNHSsOzSO3ObkT_FBQIIJehYYk-1aAK0KVnOgeDg6hVELy5-XcRHOCETwuTuYG5eQ3jIbxpTviHttJ-r26BYynw6dlmJTuLSvsTjtpoTa_';

      const validSignature = await JWT.es384verify(jwt, signerKey.publicKey);

      expect(validSignature).toBe(true);
    });

    it('es384verify() an invalid signature', async () => {
      const jwt = 'eyJhbGciOiJFUzM4NCIsInR5cCI6IkpXVCIsImI2NCI6dHJ1ZX0.eyJmb28iOjQyLCJiYXIiOiJsb2wiLCJvYmoiOnsibmVzdGVkIjp0cnVlfX0.9jS7HDRkbwEbmJ_cpkFHcQuNHSsOzSO3ObkT_FBQIIJehYYk-1aAK0KVnOgeDg6hVELy5-XcRHOCETwuTuYG5eQ3jIbxpTviHttJ-r26BYynw6dlmJTuLSvsTjtpoTaX';

      const validSignature = await JWT.es384verify(jwt, signerKey.publicKey);

      expect(validSignature).toBe(false);
    });

    it('build() ES384-signed JWT', async () => {
      const header: JWTHeader = {
        alg: 'ES384',
        typ: 'JWT',
        b64: true,

      };
      const payload = {
        foo: 42,
        bar: 'lol',
        obj: { nested: true }
      };

      const jwt = await JWT.build(header, payload, signerKey.privateKey);

      expect(jwt).not.toBeNull();
    });

    it('parse() ES384-signed JWT', async () => {
      const jwt = 'eyJhbGciOiJFUzM4NCIsInR5cCI6IkpXVCIsImI2NCI6dHJ1ZX0.eyJmb28iOjQyLCJiYXIiOiJsb2wiLCJvYmoiOnsibmVzdGVkIjp0cnVlfX0.9jS7HDRkbwEbmJ_cpkFHcQuNHSsOzSO3ObkT_FBQIIJehYYk-1aAK0KVnOgeDg6hVELy5-XcRHOCETwuTuYG5eQ3jIbxpTviHttJ-r26BYynw6dlmJTuLSvsTjtpoTa_';

      const [header, payload] = await JWT.parse(jwt, signerKey.publicKey);

      expect(header).toEqual({ alg: 'ES384', typ: 'JWT', b64: true });
      expect(payload).toEqual({ foo: 42, bar: 'lol', obj: { nested: true } });
    });
  });

  describe('Composite ML-DSA (draft-ietf-jose-pq-composite-sigs)', () => {
    const header: JWTHeader = { alg: 'ML-DSA-65-ES384', typ: 'JWT', b64: true };
    const payload = { foo: 42, bar: 'lol', obj: { nested: true } };
    let signerKey: SignaturePrivateKey;
    let ecdsaKey: CryptoKeyPair;
    let jwt: string;

    beforeAll(async () => {
      signerKey = await SignaturePrivateKey.generate('ML-DSA-65-ES384');
      ecdsaKey = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-384' }, false, ['sign', 'verify']);
      jwt = await JWT.build(header, payload, signerKey);
    });

    it('parse() verifies a JWT created by build()', async () => {
      const [parsedHeader, parsedPayload] = await JWT.parse(jwt, signerKey.publicKey);

      expect(parsedHeader).toEqual(header);
      expect(parsedPayload).toEqual(payload);
      expect(base64urlnopad.decode(jwt.split('.')[2]).length).toBeGreaterThan(3309);
    });

    it('parse() rejects a JWT signed with another key', async () => {
      const otherKey = await SignaturePrivateKey.generate('ML-DSA-65-ES384');

      await expect(JWT.parse(jwt, otherKey.publicKey)).rejects.toThrow('Invalid signature');
    });

    it('parse() rejects a tampered payload', async () => {
      const [encodedHeader, , encodedSignature] = jwt.split('.');
      const tamperedPayload = base64urlnopad.encode(UTF8.encode(JSON.stringify({ ...payload, foo: 43 })));

      await expect(JWT.parse([encodedHeader, tamperedPayload, encodedSignature].join('.'), signerKey.publicKey)).rejects.toThrow('Invalid signature');
    });

    it('parse() rejects a JWT, whose algorithm is not the one of the key', async () => {
      const es384Jwt = await JWT.build({ ...header, alg: 'ES384' }, payload, ecdsaKey.privateKey);

      await expect(JWT.parse(es384Jwt, signerKey.publicKey)).rejects.toThrow('Unsupported algorithm');
      await expect(JWT.parse(jwt, ecdsaKey.publicKey)).rejects.toThrow('Unsupported algorithm');
    });

    it('build() rejects a header, whose algorithm is not the one of the key', async () => {
      await expect(JWT.build({ ...header, alg: 'ES384' }, payload, signerKey)).rejects.toThrow('Algorithm does not match the key');
      await expect(JWT.build(header, payload, ecdsaKey.privateKey)).rejects.toThrow('Algorithm does not match the key');
    });
  });
});
