import { concatBytes } from '@noble/hashes/utils.js';
import { ml_dsa65 } from '@noble/post-quantum/ml-dsa.js';
import { base64urlnopad } from '@scure/base';
import { UTF8 } from './util';

type Bytes = Uint8Array<ArrayBuffer>;

/** The supported JOSE algorithms. Deliberately just one of those registered by draft-ietf-jose-pq-composite-sigs, so that keys can not be downgraded to a weaker combination. */
export type CompositeSigAlg = 'ML-DSA-65-ES384';

export type CompositeKeyPair = {
  /** The serialized public key (ML-DSA public key, followed by the ECDSA public key) */
  publicKey: Bytes,
  /** The serialized private key (ML-DSA seed, followed by the ECDSA private key) */
  privateKey: Bytes
};

export type CompositeSigner = {
  /**
   * Signs a message.
   * @param message The message
   * @returns The serialized signature (ML-DSA signature, followed by the ECDSA signature)
   */
  sign: (message: Bytes) => Promise<Bytes>,
  /** Wipes the private key material. The signer must not be used afterwards. */
  destroy: () => void
};

export type CompositeVerifier = {
  /**
   * Verifies a signature.
   * @param message The signed message
   * @param signature The serialized signature
   * @returns `true` if and only if the signatures of both components are valid
   */
  verify: (message: Bytes, signature: Uint8Array) => Promise<boolean>
};

const PREFIX = UTF8.encode('CompositeAlgorithmSignatures2025');
const ML_DSA_SEED_LEN = 32;
const INVALID_KEY = 'Invalid composite key material';
const KEY_MISMATCH = 'Composite private key does not belong to the public key';

// an ML-DSA parameter set with its fixed sizes (RFC 10073, Table 1)
type MlDsa = {
  impl: typeof ml_dsa65,
  publicKeyLen: number,
  signatureLen: number
};
const ML_DSA_65: MlDsa = { impl: ml_dsa65, publicKeyLen: 1952, signatureLen: 3309 };

/**
 * The traditional component of a composite: ECDSA with keys and signatures encoded as described in
 * <a href="https://datatracker.ietf.org/doc/html/draft-ietf-jose-pq-composite-sigs-07#section-4.2">draft-ietf-jose-pq-composite-sigs, Section 4.2</a>:
 * public keys as uncompressed X9.62 point, private keys as ECPrivateKey (with curve OID, without public key), signatures as DER-encoded Ecdsa-Sig-Value.
 */
class Ecdsa {

  public static readonly P384 = new Ecdsa('P-384', 'SHA-384', 48,
    Uint8Array.of(0x30, 0x3e, 0x02, 0x01, 0x01, 0x04, 0x30),
    Uint8Array.of(0xa0, 0x07, 0x06, 0x05, 0x2b, 0x81, 0x04, 0x00, 0x22));

  public readonly publicKeyLen: number;
  public readonly privateKeyLen: number;
  public readonly maxSignatureLen: number;

  /**
   * @param curve The named curve
   * @param hash The hash function applied by ECDSA
   * @param n The length of a coordinate (and of the private key `d`) in bytes
   * @param beforeD The bytes of the ECPrivateKey preceding `d`
   * @param afterD The bytes of the ECPrivateKey following `d`
   */
  private constructor(private readonly curve: string, private readonly hash: string, private readonly n: number, private readonly beforeD: Uint8Array, private readonly afterD: Uint8Array) {
    this.publicKeyLen = 1 + 2 * n;
    this.privateKeyLen = beforeD.length + n + afterD.length;
    this.maxSignatureLen = 2 + 2 * (2 + 1 + n);
  }

  public async generateKeyPair(): Promise<CompositeKeyPair> {
    const keyPair = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: this.curve }, true, ['sign', 'verify']);
    const jwk = await crypto.subtle.exportKey('jwk', keyPair.privateKey);
    const d = this.decodeJwkParam(jwk.d);
    try {
      return {
        publicKey: concatBytes(Uint8Array.of(0x04), this.decodeJwkParam(jwk.x), this.decodeJwkParam(jwk.y)),
        privateKey: concatBytes(this.beforeD, d, this.afterD)
      };
    } finally {
      d.fill(0x00);
    }
  }

  public async importPublicKey(publicKey: Bytes): Promise<CryptoKey> {
    if (publicKey.length !== this.publicKeyLen || publicKey[0] !== 0x04) {
      throw new Error(INVALID_KEY);
    }
    try {
      return await crypto.subtle.importKey('raw', publicKey, { name: 'ECDSA', namedCurve: this.curve }, true, ['verify']);
    } catch (error) {
      throw new Error(INVALID_KEY, { cause: error });
    }
  }

  public async importPrivateKey(privateKey: Bytes, publicKey: Bytes): Promise<CryptoKey> {
    const verificationKey = await this.importPublicKey(publicKey);
    const d = this.decodeEcPrivateKey(privateKey);
    // Web Crypto can neither import a private key without its public key (reliably), nor derive the public key. Thus we import both...
    const jwk: JsonWebKey = {
      kty: 'EC',
      crv: this.curve,
      d: base64urlnopad.encode(d),
      x: base64urlnopad.encode(publicKey.subarray(1, 1 + this.n)),
      y: base64urlnopad.encode(publicKey.subarray(1 + this.n))
    };
    let signingKey: CryptoKey;
    try {
      signingKey = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDSA', namedCurve: this.curve }, false, ['sign']);
    } catch (error) {
      throw new Error(KEY_MISMATCH, { cause: error }); // some implementations check the key pair on import
    }
    // ...and since others don't, check the key pair's consistency ourselves:
    const probe = crypto.getRandomValues(new Uint8Array(32));
    if (!await this.verify(verificationKey, probe, await this.sign(signingKey, probe))) {
      throw new Error(KEY_MISMATCH);
    }
    return signingKey;
  }

  public async sign(privateKey: CryptoKey, message: Bytes): Promise<Bytes> {
    return encodeEcdsaSigValue(new Uint8Array(await crypto.subtle.sign({ name: 'ECDSA', hash: this.hash }, privateKey, message)));
  }

  public async verify(publicKey: CryptoKey, message: Bytes, signature: Uint8Array): Promise<boolean> {
    const rs = decodeEcdsaSigValue(signature, this.n);
    if (!rs) {
      return false;
    }
    return await crypto.subtle.verify({ name: 'ECDSA', hash: this.hash }, publicKey, rs, message);
  }

  // extracts `d` from an ECPrivateKey, which must have exactly the one permitted form
  private decodeEcPrivateKey(privateKey: Bytes): Bytes {
    const d = privateKey.subarray(this.beforeD.length, this.beforeD.length + this.n);
    const afterD = privateKey.subarray(this.beforeD.length + this.n);
    if (privateKey.length !== this.privateKeyLen || !this.beforeD.every((b, i) => b === privateKey[i]) || !this.afterD.every((b, i) => b === afterD[i])) {
      throw new Error(INVALID_KEY);
    }
    return d;
  }

  private decodeJwkParam(value?: string): Bytes {
    const decoded = base64urlnopad.decode(value ?? '') as Bytes;
    if (decoded.length !== this.n) {
      throw new Error(INVALID_KEY);
    }
    return decoded;
  }

}

/**
 * Encodes an ECDSA signature as DER-encoded `Ecdsa-Sig-Value ::= SEQUENCE { r INTEGER, s INTEGER }` (RFC 3279, Section 2.2.3).
 * @param rs The signature in its fixed-length form `r || s`, as used by JWS and the Web Cryptography API. Limited to curves of up to 488 bits.
 * @returns The DER encoding
 */
// visible for testing
export function encodeEcdsaSigValue(rs: Uint8Array): Bytes {
  const r = encodeDerInteger(rs.subarray(0, rs.length / 2));
  const s = encodeDerInteger(rs.subarray(rs.length / 2));
  return concatBytes(Uint8Array.of(0x30, r.length + s.length), r, s);
}

/**
 * Decodes a DER-encoded `Ecdsa-Sig-Value`. Any encoding other than the one produced by {@link encodeEcdsaSigValue} is rejected.
 * @param signature The DER encoding
 * @param n The length of `r` and `s` in bytes
 * @returns The signature in its fixed-length form `r || s`, or `undefined` if the encoding is invalid
 */
// visible for testing
export function decodeEcdsaSigValue(signature: Uint8Array, n: number): Bytes | undefined {
  if (signature.length < 2 || signature[0] !== 0x30 || signature[1] >= 0x80 || signature[1] !== signature.length - 2) {
    return undefined;
  }
  const rs = new Uint8Array(2 * n);
  let offset = 2;
  for (const end of [n, 2 * n]) {
    const value = decodeDerInteger(signature, offset);
    if (!value || value.length > n) {
      return undefined;
    }
    rs.set(value, end - value.length);
    offset += 2 + signature[offset + 1];
  }
  return offset === signature.length ? rs : undefined;
}

// encodes a non-negative big-endian integer as DER INTEGER, whose length fits into a single byte
function encodeDerInteger(value: Uint8Array): Uint8Array {
  let start = 0;
  while (start < value.length - 1 && value[start] === 0x00) {
    start++;
  }
  const trimmed = value.subarray(start);
  return trimmed[0] >= 0x80
    ? concatBytes(Uint8Array.of(0x02, trimmed.length + 1, 0x00), trimmed)
    : concatBytes(Uint8Array.of(0x02, trimmed.length), trimmed);
}

// reads the DER INTEGER at the given offset and returns its value without sign padding, or `undefined` if it is negative or not minimally encoded
function decodeDerInteger(der: Uint8Array, offset: number): Uint8Array | undefined {
  const len = der[offset + 1];
  if (der[offset] !== 0x02 || len === undefined || len === 0 || len >= 0x80 || offset + 2 + len > der.length) {
    return undefined;
  }
  const value = der.subarray(offset + 2, offset + 2 + len);
  if (value[0] >= 0x80) {
    return undefined; // negative
  } else if (value[0] !== 0x00 || value.length === 1) {
    return value;
  } else {
    return value[1] >= 0x80 ? value.subarray(1) : undefined; // sign padding is only permitted where required
  }
}

/**
 * Composite ML-DSA, a PQ/T hybrid signature scheme combining ML-DSA with ECDSA, as defined in
 * <a href="https://www.rfc-editor.org/rfc/rfc10073">RFC 10073</a> and registered for JOSE by
 * <a href="https://datatracker.ietf.org/doc/draft-ietf-jose-pq-composite-sigs/">draft-ietf-jose-pq-composite-sigs</a>.
 *
 * A signature is valid if and only if the signatures of both components are valid. Both components must be generated together and must not be
 * used anywhere else, neither on their own nor in another composite.
 *
 * ML-DSA is provided by `@noble/post-quantum`, ECDSA by the Web Cryptography API.
 */
export class CompositeMlDsa {

  private static readonly ALGS: Record<CompositeSigAlg, CompositeMlDsa> = {
    'ML-DSA-65-ES384': new CompositeMlDsa('ML-DSA-65-ES384', ML_DSA_65, Ecdsa.P384, 'SHA-512', 'COMPSIG-MLDSA65-ECDSA-P384-SHA512')
  };

  /** The length of a serialized public key */
  public readonly publicKeyLen: number;
  /** The length of a serialized private key */
  public readonly privateKeyLen: number;
  /** The maximum length of a signature. Signatures may be shorter by a few bytes, as their ECDSA part is DER-encoded. */
  public readonly maxSignatureLen: number;

  private readonly label: Bytes;

  /**
   * @param alg The JOSE algorithm name
   * @param mldsa The ML-DSA parameter set
   * @param trad The traditional component, i.e. ECDSA on a specific curve
   * @param preHash The hash function applied to the message
   * @param label The label binding signatures to this very algorithm
   */
  private constructor(public readonly alg: CompositeSigAlg, private readonly mldsa: MlDsa, private readonly trad: Ecdsa, private readonly preHash: string, label: string) {
    this.publicKeyLen = mldsa.publicKeyLen + trad.publicKeyLen;
    this.privateKeyLen = ML_DSA_SEED_LEN + trad.privateKeyLen;
    this.maxSignatureLen = mldsa.signatureLen + trad.maxSignatureLen;
    this.label = UTF8.encode(label);
  }

  /**
   * Checks whether an algorithm is one of the supported Composite ML-DSA algorithms.
   * @param alg A JOSE algorithm name
   * @returns `true` if supported
   */
  public static isSupported(alg: unknown): alg is CompositeSigAlg {
    return typeof alg === 'string' && Object.hasOwn(CompositeMlDsa.ALGS, alg);
  }

  /**
   * Gets the scheme for a JOSE algorithm.
   * @param alg The JOSE algorithm name
   * @returns The scheme
   * @throws Error if the algorithm is not supported
   */
  public static forAlg(alg: unknown): CompositeMlDsa {
    if (!CompositeMlDsa.isSupported(alg)) {
      throw new Error(`Unsupported signature algorithm: ${alg}`);
    }
    return CompositeMlDsa.ALGS[alg];
  }

  /**
   * Creates a new key pair, generating fresh keys for both components.
   * @returns The serialized keys
   */
  public async generateKeyPair(): Promise<CompositeKeyPair> {
    const seed = crypto.getRandomValues(new Uint8Array(ML_DSA_SEED_LEN));
    const mldsaKeys = this.mldsa.impl.keygen(seed);
    const tradKeys = await this.trad.generateKeyPair();
    try {
      return {
        publicKey: concatBytes(mldsaKeys.publicKey, tradKeys.publicKey),
        privateKey: concatBytes(seed, tradKeys.privateKey)
      };
    } finally {
      seed.fill(0x00);
      mldsaKeys.secretKey.fill(0x00);
      tradKeys.privateKey.fill(0x00);
    }
  }

  /**
   * Prepares signing with a private key.
   * @param privateKey The serialized private key
   * @param publicKey The serialized public key, the private key is claimed to belong to
   * @returns A signer holding its own copy of the private key
   * @throws Error if a key is malformed or if the private key does not belong to the public key
   */
  public async signer(privateKey: Bytes, publicKey: Bytes): Promise<CompositeSigner> {
    if (privateKey.length !== this.privateKeyLen || publicKey.length !== this.publicKeyLen) {
      throw new Error(INVALID_KEY);
    }
    const seed = privateKey.slice(0, ML_DSA_SEED_LEN);
    const mldsaKeys = this.mldsa.impl.keygen(seed);
    mldsaKeys.secretKey.fill(0x00); // re-derived from the seed for every signature
    const claimedMldsaPublicKey = publicKey.subarray(0, this.mldsa.publicKeyLen);
    let tradKey: CryptoKey;
    try {
      if (!mldsaKeys.publicKey.every((b, i) => b === claimedMldsaPublicKey[i])) {
        throw new Error(KEY_MISMATCH);
      }
      tradKey = await this.trad.importPrivateKey(privateKey.subarray(ML_DSA_SEED_LEN), publicKey.subarray(this.mldsa.publicKeyLen));
    } catch (error) {
      seed.fill(0x00);
      throw error;
    }
    return {
      sign: async (message: Bytes) => {
        const representative = await this.messageRepresentative(message);
        const { secretKey } = this.mldsa.impl.keygen(seed);
        try {
          const mldsaSignature = this.mldsa.impl.sign(representative, secretKey, { context: this.label });
          return concatBytes(mldsaSignature, await this.trad.sign(tradKey, representative));
        } finally {
          secretKey.fill(0x00);
        }
      },
      destroy: () => {
        seed.fill(0x00);
      }
    };
  }

  /**
   * Prepares verifying signatures with a public key.
   * @param publicKey The serialized public key
   * @returns A verifier
   * @throws Error if the key is malformed
   */
  public async verifier(publicKey: Bytes): Promise<CompositeVerifier> {
    if (publicKey.length !== this.publicKeyLen) {
      throw new Error(INVALID_KEY);
    }
    const mldsaPublicKey = publicKey.slice(0, this.mldsa.publicKeyLen);
    const tradKey = await this.trad.importPublicKey(publicKey.slice(this.mldsa.publicKeyLen));
    return {
      verify: async (message: Bytes, signature: Uint8Array) => {
        if (signature.length <= this.mldsa.signatureLen || signature.length > this.maxSignatureLen) {
          return false;
        }
        const representative = await this.messageRepresentative(message);
        // the label is passed to ML-DSA as context, hence the ML-DSA signature is of no use outside of this composite
        return this.mldsa.impl.verify(signature.subarray(0, this.mldsa.signatureLen), representative, mldsaPublicKey, { context: this.label })
          && await this.trad.verify(tradKey, representative, signature.subarray(this.mldsa.signatureLen));
      }
    };
  }

  /**
   * Computes the message representative `M' = Prefix || Label || len(ctx) || ctx || PH(M)`, which is signed by both components. As required for
   * JOSE, the application context `ctx` is empty.
   * @param message The message `M`
   * @returns The message representative `M'`
   */
  // visible for testing
  public async messageRepresentative(message: Bytes): Promise<Bytes> {
    const hash = new Uint8Array(await crypto.subtle.digest(this.preHash, message));
    return concatBytes(PREFIX, this.label, Uint8Array.of(0x00), hash);
  }

}
