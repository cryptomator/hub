import { sha3_256, shake256 } from '@noble/hashes/sha3.js';
import { concatBytes } from '@noble/hashes/utils.js';
import { ml_kem768 } from '@noble/post-quantum/ml-kem.js';

/**
 * Thrown when a ciphertext can not be decapsulated, e.g. due to an invalid length or an invalid X25519 share.
 */
export class DecapsulationError extends Error {

  constructor(message: string, options?: ErrorOptions) {
    super(message, options);
  }

}

export type Encapsulation = {
  /** The ciphertext to be sent to the holder of the private key */
  ciphertext: Uint8Array<ArrayBuffer>,
  /** The shared secret (to be wiped by the caller after use) */
  sharedSecret: Uint8Array<ArrayBuffer>
};

const X25519: AlgorithmIdentifier = { name: 'X25519' };
const X25519_LEN = 32;
// DER-encoded PKCS#8 PrivateKeyInfo for X25519 (RFC 8410) up to and including the header of the 32 byte private key
const X25519_PKCS8_PREFIX = Uint8Array.of(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x04, 0x22, 0x04, 0x20);
// u-coordinate of the base point (RFC 7748, Section 4.1)
const X25519_BASE_POINT = Uint8Array.of(9, ...new Uint8Array(X25519_LEN - 1));
const ML_KEM_SEED_LEN = 64; // d || z
const ML_KEM_PUBLIC_KEY_LEN = 1184;
const ML_KEM_CIPHERTEXT_LEN = 1088;
const ML_KEM_MSG_LEN = 32;
const XWING_LABEL = Uint8Array.of(0x5c, 0x2e, 0x2f, 0x2f, 0x5e, 0x5c); // "\.//^\"

// the key material a 32 byte X-Wing private key (seed) expands to
type ExpandedKeys = {
  skM: Uint8Array,
  pkM: Uint8Array,
  skX: CryptoKey,
  pkX: Uint8Array
};

/**
 * The MLKEM768-X25519 hybrid KEM, a.k.a. X-Wing, as defined in
 * <a href="https://datatracker.ietf.org/doc/draft-connolly-cfrg-xwing-kem/">draft-connolly-cfrg-xwing-kem</a> and referenced as HPKE KEM `0x647a` by
 * <a href="https://datatracker.ietf.org/doc/draft-ietf-hpke-pq/">draft-ietf-hpke-pq</a>.
 *
 * ML-KEM-768 is provided by `@noble/post-quantum`, X25519 by the Web Cryptography API. The private key is a 32 byte seed, from which
 * the keys of both components are derived on every use.
 */
export class XWing {

  public static readonly PRIVATE_KEY_LEN = 32;
  public static readonly PUBLIC_KEY_LEN = ML_KEM_PUBLIC_KEY_LEN + X25519_LEN;
  public static readonly CIPHERTEXT_LEN = ML_KEM_CIPHERTEXT_LEN + X25519_LEN;
  public static readonly SHARED_SECRET_LEN = 32;
  public static readonly ENCAPSULATION_RANDOMNESS_LEN = ML_KEM_MSG_LEN + X25519_LEN;

  /**
   * Creates a new private key.
   * @returns A random 32 byte seed
   */
  public static generatePrivateKey(): Uint8Array<ArrayBuffer> {
    return crypto.getRandomValues(new Uint8Array(XWing.PRIVATE_KEY_LEN));
  }

  /**
   * Derives the public key belonging to a private key.
   * @param privateKey The 32 byte seed
   * @returns The 1216 byte public key (ML-KEM-768 encapsulation key, followed by the X25519 public key)
   */
  public static async publicKey(privateKey: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
    const keys = await XWing.expand(privateKey);
    try {
      return concatBytes(keys.pkM, keys.pkX);
    } finally {
      keys.skM.fill(0x00);
    }
  }

  /**
   * Creates a shared secret and encapsulates it for the holder of the private key belonging to the given public key.
   * @param publicKey The recipient's 1216 byte public key
   * @param randomness 64 bytes replacing the randomness of the encapsulation, only to be used for reproducing test vectors
   * @returns The ciphertext and the shared secret
   * @throws Error if the public key is invalid
   */
  public static async encapsulate(publicKey: Uint8Array, randomness?: Uint8Array): Promise<Encapsulation> {
    if (publicKey.length !== XWing.PUBLIC_KEY_LEN) {
      throw new Error('Invalid public key length');
    }
    if (randomness && randomness.length !== XWing.ENCAPSULATION_RANDOMNESS_LEN) {
      throw new Error('Invalid randomness length');
    }
    const pkM = publicKey.subarray(0, ML_KEM_PUBLIC_KEY_LEN);
    const pkX = publicKey.subarray(ML_KEM_PUBLIC_KEY_LEN);

    // ML-KEM:
    const { cipherText: ctM, sharedSecret: ssM } = ml_kem768.encapsulate(pkM, randomness?.subarray(0, ML_KEM_MSG_LEN));

    // X25519:
    let ekX: CryptoKey;
    let ctX: Uint8Array;
    if (randomness) {
      ekX = await x25519PrivateKey(randomness.subarray(ML_KEM_MSG_LEN));
      ctX = await x25519(ekX, X25519_BASE_POINT);
    } else {
      const ephemeral = await crypto.subtle.generateKey(X25519, false, ['deriveBits']) as CryptoKeyPair;
      ekX = ephemeral.privateKey;
      ctX = new Uint8Array(await crypto.subtle.exportKey('raw', ephemeral.publicKey));
    }
    let ssX = new Uint8Array();
    try {
      ssX = await x25519(ekX, pkX);
      return {
        ciphertext: concatBytes(ctM, ctX),
        sharedSecret: combine(ssM, ssX, ctX, pkX)
      };
    } finally {
      ssM.fill(0x00);
      ssX.fill(0x00);
    }
  }

  /**
   * Recovers the shared secret from a ciphertext.
   * @param ciphertext The 1120 byte ciphertext
   * @param privateKey The 32 byte seed
   * @returns The shared secret (to be wiped by the caller after use)
   * @throws {DecapsulationError} if the ciphertext is invalid. A ciphertext created for a different key is not detected here, but yields a different shared secret.
   */
  public static async decapsulate(ciphertext: Uint8Array, privateKey: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
    if (ciphertext.length !== XWing.CIPHERTEXT_LEN) { // reject trailing bytes too, otherwise one ciphertext would have many valid encodings
      throw new DecapsulationError('Invalid ciphertext length');
    }
    const ctM = ciphertext.subarray(0, ML_KEM_CIPHERTEXT_LEN);
    const ctX = ciphertext.subarray(ML_KEM_CIPHERTEXT_LEN);
    const keys = await XWing.expand(privateKey);
    let ssM = new Uint8Array();
    let ssX = new Uint8Array();
    try {
      ssM = ml_kem768.decapsulate(ctM, keys.skM);
      try {
        ssX = await x25519(keys.skX, ctX);
      } catch (error) {
        throw new DecapsulationError('Invalid X25519 ciphertext', { cause: error });
      }
      return combine(ssM, ssX, ctX, keys.pkX);
    } finally {
      keys.skM.fill(0x00);
      ssM.fill(0x00);
      ssX.fill(0x00);
    }
  }

  // derives the ML-KEM-768 and the X25519 key pair from the seed (see draft-connolly-cfrg-xwing-kem, Section 5.2)
  private static async expand(privateKey: Uint8Array): Promise<ExpandedKeys> {
    if (privateKey.length !== XWing.PRIVATE_KEY_LEN) {
      throw new Error('Invalid private key length');
    }
    const expanded = shake256(privateKey, { dkLen: ML_KEM_SEED_LEN + X25519_LEN });
    try {
      const { publicKey: pkM, secretKey: skM } = ml_kem768.keygen(expanded.subarray(0, ML_KEM_SEED_LEN));
      const skX = await x25519PrivateKey(expanded.subarray(ML_KEM_SEED_LEN));
      const pkX = await x25519(skX, X25519_BASE_POINT);
      return { skM: skM, pkM: pkM, skX: skX, pkX: pkX };
    } finally {
      expanded.fill(0x00);
    }
  }

}

// see draft-connolly-cfrg-xwing-kem, Section 5.3
function combine(ssM: Uint8Array, ssX: Uint8Array, ctX: Uint8Array, pkX: Uint8Array): Uint8Array<ArrayBuffer> {
  const input = concatBytes(ssM, ssX, ctX, pkX, XWING_LABEL);
  try {
    return sha3_256(input) as Uint8Array<ArrayBuffer>;
  } finally {
    input.fill(0x00);
  }
}

async function x25519PrivateKey(sk: Uint8Array): Promise<CryptoKey> {
  const pkcs8 = concatBytes(X25519_PKCS8_PREFIX, sk);
  try {
    return await crypto.subtle.importKey('pkcs8', pkcs8, X25519, false, ['deriveBits']);
  } finally {
    pkcs8.fill(0x00);
  }
}

/**
 * X25519 as defined in RFC 7748.
 * @throws Error if the result is the all-zero value, i.e. the public key is a point of small order
 */
async function x25519(privateKey: CryptoKey, publicKey: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
  const pk = await crypto.subtle.importKey('raw', publicKey.slice() as Uint8Array<ArrayBuffer>, X25519, false, []);
  const result = new Uint8Array(await crypto.subtle.deriveBits({ name: 'X25519', public: pk }, privateKey, X25519_LEN * 8));
  // required by the Web Cryptography API already, but not enforced by all implementations:
  if (result.every(b => b === 0x00)) {
    throw new Error('X25519 public key is a point of small order');
  }
  return result;
}
