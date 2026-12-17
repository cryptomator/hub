import { base64urlnopad } from '@scure/base';
import { CompositeSigAlg } from './compositesig';
import { SignaturePrivateKey, SignaturePublicKey } from './jwk';
import { UTF8 } from './util';

export type JWTHeader = {
  alg: 'ES384' | CompositeSigAlg;
  typ: 'JWT';
  b64: true;
  [other: string]: undefined | string | number | boolean | object; // allow further properties
};

export const ECDSA_P384: EcKeyImportParams | EcKeyGenParams = {
  name: 'ECDSA',
  namedCurve: 'P-384'
};

export class JWT {

  public header: any;
  public payload: any;
  public signature: Uint8Array;

  private constructor(header: any, payload: any, signature: Uint8Array) {
    this.header = header;
    this.payload = payload;
    this.signature = signature;
  }

  /**
   * Creates a signed JWT, using the algorithm the key is bound to: ES384 (ECDSA using P-384 and SHA-384) for a `CryptoKey`, Composite ML-DSA for a {@link SignaturePrivateKey}.
   * 
   * See <a href="https://datatracker.ietf.org/doc/html/rfc7519">RFC 7519</a>,
   * <a href="https://datatracker.ietf.org/doc/html/rfc7515">RFC 7515</a> and
   * <a href="https://datatracker.ietf.org/doc/html/rfc7518#section-3.4">RFC 7518, Section 3.4</a>
   * 
   * @param header The header, whose `alg` must be the algorithm of the key
   * @param payload The payload
   * @param signerPrivateKey The signers's private key
   * @throws Error if `header.alg` is not the algorithm of the key
   */
  public static async build(header: JWTHeader, payload: object, signerPrivateKey: CryptoKey | SignaturePrivateKey): Promise<string> {
    if (header.alg !== algOf(signerPrivateKey)) {
      throw new Error('Algorithm does not match the key');
    }
    const encodedHeader = base64urlnopad.encode(UTF8.encode(JSON.stringify(header)));
    const encodedPayload = base64urlnopad.encode(UTF8.encode(JSON.stringify(payload)));
    const encodedSignature = signerPrivateKey instanceof SignaturePrivateKey
      ? base64urlnopad.encode(await signerPrivateKey.sign(UTF8.encode(encodedHeader + '.' + encodedPayload)))
      : await this.es384sign(encodedHeader, encodedPayload, signerPrivateKey);
    return encodedHeader + '.' + encodedPayload + '.' + encodedSignature;
  }

  // visible for testing
  public static async es384sign(encodedHeader: string, encodedPayload: string, signerPrivateKey: CryptoKey): Promise<string> {
    const headerAndPayload = UTF8.encode(encodedHeader + '.' + encodedPayload);
    const signature = await globalThis.crypto.subtle.sign(
      {
        name: 'ECDSA',
        hash: { name: 'SHA-384' },
      },
      signerPrivateKey,
      headerAndPayload
    );
    return base64urlnopad.encode(new Uint8Array(signature));
  }

  /**
   * Decodes and verifies a JWT, which must be signed with the algorithm the key is bound to: ES384 for a `CryptoKey`, Composite ML-DSA for a {@link SignaturePublicKey}.
   * @param jwt 
   * @param signerPublicKey 
   * @returns header and payload
   * @throws Error if the JWT is invalid
   */
  public static async parse(jwt: string, signerPublicKey: CryptoKey | SignaturePublicKey): Promise<[JWTHeader, object]> {
    const [encodedHeader, encodedPayload] = jwt.split('.');
    const header: JWTHeader = JSON.parse(UTF8.decode(base64urlnopad.decode(encodedHeader)));
    if (header.alg !== algOf(signerPublicKey)) { // never let the token choose the algorithm
      throw new Error('Unsupported algorithm');
    }
    const validSignature = signerPublicKey instanceof SignaturePublicKey
      ? await this.compositeVerify(jwt, signerPublicKey)
      : await this.es384verify(jwt, signerPublicKey);
    if (!validSignature) {
      throw new Error('Invalid signature');
    }
    const payload = JSON.parse(UTF8.decode(base64urlnopad.decode(encodedPayload)));
    return [header, payload];
  }

  // visible for testing
  public static async es384verify(jwt: string, signerPublicKey: CryptoKey): Promise<boolean> {
    const [encodedHeader, encodedPayload, encodedSignature] = jwt.split('.');
    const headerAndPayload = UTF8.encode(encodedHeader + '.' + encodedPayload);
    const signature = base64urlnopad.decode(encodedSignature) as Uint8Array<ArrayBuffer>;
    return globalThis.crypto.subtle.verify(
      {
        name: 'ECDSA',
        hash: { name: 'SHA-384' },
      },
      signerPublicKey,
      signature,
      headerAndPayload
    );
  }

  private static async compositeVerify(jwt: string, signerPublicKey: SignaturePublicKey): Promise<boolean> {
    const [encodedHeader, encodedPayload, encodedSignature] = jwt.split('.');
    return signerPublicKey.verify(UTF8.encode(encodedHeader + '.' + encodedPayload), base64urlnopad.decode(encodedSignature));
  }

}

// the JWS algorithm a key is bound to
function algOf(key: CryptoKey | SignaturePrivateKey | SignaturePublicKey): JWTHeader['alg'] {
  return key instanceof SignaturePrivateKey || key instanceof SignaturePublicKey ? key.alg : 'ES384';
}
