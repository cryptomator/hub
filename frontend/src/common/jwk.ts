import { base64urlnopad } from '@scure/base';
import { CompositeMlDsa, CompositeSigAlg, CompositeSigner, CompositeVerifier } from './compositesig';
import { UTF8 } from './util';
import { XWing } from './xwing';

/**
 * An Algorithm Key Pair JWK as defined in <a href="https://www.rfc-editor.org/rfc/rfc9964#section-3">RFC 9964, Section 3</a>.
 */
export type AkpJwk = {
  kty: 'AKP',
  /** The algorithm this key is bound to */
  alg: string,
  /** The base64url-encoded public key */
  pub: string,
  /** The base64url-encoded private key */
  priv?: string,
  kid?: string,
  [other: string]: unknown
};

/** JOSE algorithms using HPKE Key Encryption, for which AKP keys are supported */
export type HpkeKeAlg = 'HPKE-9-KE';

export const HPKE_9_KE: HpkeKeAlg = 'HPKE-9-KE';

/**
 * A public key bound to an HPKE Key Encryption algorithm. For `HPKE-9-KE` this is a MLKEM768-X25519 (X-Wing) public key.
 */
export class HpkePublicKey {

  readonly alg: HpkeKeAlg = HPKE_9_KE;

  /**
   * @param bytes The raw public key
   * @throws Error if the key has an invalid length
   */
  constructor(readonly bytes: Uint8Array<ArrayBuffer>) {
    if (bytes.length !== XWing.PUBLIC_KEY_LEN) {
      throw new Error('Invalid AKP key material');
    }
  }

  /**
   * Parses the public part of an AKP JWK. Private key material, if present, is ignored.
   * @param jwk The JWK
   * @returns The public key
   * @throws Error if the JWK is malformed or bound to an unsupported algorithm
   */
  public static fromJwk(jwk: unknown): HpkePublicKey {
    const akp = requireAkp(jwk, isHpkeKeAlg);
    return new HpkePublicKey(decode(akp.pub));
  }

  /**
   * Encodes this key as JWK.
   * @returns An AKP JWK without private key material
   */
  public toJwk(): AkpJwk {
    return { kty: 'AKP', alg: this.alg, pub: base64urlnopad.encode(this.bytes) };
  }

  /**
   * Computes the JWK Thumbprint (RFC 7638) using SHA-256. For AKP keys, the required members are `alg`, `kty` and `pub`
   * (<a href="https://www.rfc-editor.org/rfc/rfc9964">RFC 9964</a>).
   * @returns The thumbprint
   */
  public async thumbprint(): Promise<Uint8Array<ArrayBuffer>> {
    return akpThumbprint(this.toJwk());
  }

  /**
   * Checks whether this is the same key as another one.
   * @param other The key to compare with
   * @returns `true` if both keys are bound to the same algorithm and have the same key material
   */
  public equals(other: HpkePublicKey): boolean {
    return this.alg === other.alg && this.bytes.length === other.bytes.length && this.bytes.every((b, i) => b === other.bytes[i]);
  }

}

/**
 * A private key bound to an HPKE Key Encryption algorithm, together with its public key. For `HPKE-9-KE` the private key is the 32 byte
 * seed of a MLKEM768-X25519 (X-Wing) key pair.
 */
export class HpkePrivateKey {

  readonly alg: HpkeKeAlg = HPKE_9_KE;

  private constructor(readonly seed: Uint8Array<ArrayBuffer>, readonly publicKey: HpkePublicKey) { }

  /**
   * Creates a new key pair.
   * @returns The private key
   */
  public static async generate(): Promise<HpkePrivateKey> {
    return HpkePrivateKey.fromSeed(XWing.generatePrivateKey());
  }

  /**
   * Restores a key pair from its seed.
   * @param seed The private key
   * @returns The private key and the public key derived from it
   * @throws Error if the seed has an invalid length
   */
  public static async fromSeed(seed: Uint8Array<ArrayBuffer>): Promise<HpkePrivateKey> {
    if (seed.length !== XWing.PRIVATE_KEY_LEN) {
      throw new Error('Invalid AKP key material');
    }
    return new HpkePrivateKey(seed, new HpkePublicKey(await XWing.publicKey(seed)));
  }

  /**
   * Parses an AKP JWK that carries private key material.
   *
   * The public key is derived from `priv` and must match `pub`, since mismatched parameters may be a sign of tampering
   * (<a href="https://www.rfc-editor.org/rfc/rfc9964#section-7.4">RFC 9964, Section 7.4</a>).
   * @param jwk The JWK
   * @returns The private key
   * @throws Error if the JWK is malformed, bound to an unsupported algorithm, lacks private key material or is inconsistent
   */
  public static async fromJwk(jwk: unknown): Promise<HpkePrivateKey> {
    const akp = requireAkp(jwk, isHpkeKeAlg);
    if (typeof akp.priv !== 'string') {
      throw new Error('JWK contains no private key material');
    }
    const claimedPublicKey = new HpkePublicKey(decode(akp.pub));
    const privateKey = await HpkePrivateKey.fromSeed(decode(akp.priv));
    if (!privateKey.publicKey.equals(claimedPublicKey)) {
      privateKey.destroy();
      throw new Error('AKP "pub" does not match the public key derived from "priv"');
    }
    return privateKey;
  }

  /**
   * Encodes this key as JWK.
   * @returns An AKP JWK including the private key material
   */
  public toJwk(): AkpJwk {
    return { ...this.publicKey.toJwk(), priv: base64urlnopad.encode(this.seed) };
  }

  /**
   * Wipes the private key material. The key must not be used afterwards.
   */
  public destroy(): void {
    this.seed.fill(0x00);
  }

}

/**
 * A public key bound to a Composite ML-DSA signature algorithm (e.g. `ML-DSA-65-ES384`), used for verifying signatures.
 */
export class SignaturePublicKey {

  private constructor(readonly alg: CompositeSigAlg, readonly bytes: Uint8Array<ArrayBuffer>, private readonly verifier: CompositeVerifier) { }

  /**
   * Creates a key from its serialized form.
   * @param alg The algorithm the key is bound to
   * @param bytes The serialized public key (ML-DSA public key, followed by the traditional public key)
   * @returns The public key
   * @throws Error if the key is malformed
   */
  public static async fromBytes(alg: CompositeSigAlg, bytes: Uint8Array<ArrayBuffer>): Promise<SignaturePublicKey> {
    return new SignaturePublicKey(alg, bytes, await CompositeMlDsa.forAlg(alg).verifier(bytes));
  }

  /**
   * Parses the public part of an AKP JWK. Private key material, if present, is ignored.
   * @param jwk The JWK
   * @returns The public key
   * @throws Error if the JWK is malformed or bound to an unsupported algorithm
   */
  public static async fromJwk(jwk: unknown): Promise<SignaturePublicKey> {
    const akp = requireAkp(jwk, CompositeMlDsa.isSupported);
    return SignaturePublicKey.fromBytes(akp.alg, decode(akp.pub));
  }

  /**
   * Encodes this key as JWK.
   * @returns An AKP JWK without private key material
   */
  public toJwk(): AkpJwk {
    return { kty: 'AKP', alg: this.alg, pub: base64urlnopad.encode(this.bytes) };
  }

  /**
   * Computes the JWK Thumbprint (RFC 7638) using SHA-256.
   * @returns The thumbprint
   */
  public async thumbprint(): Promise<Uint8Array<ArrayBuffer>> {
    return akpThumbprint(this.toJwk());
  }

  /**
   * Checks whether this is the same key as another one.
   * @param other The key to compare with
   * @returns `true` if both keys are bound to the same algorithm and have the same key material
   */
  public equals(other: SignaturePublicKey): boolean {
    return this.alg === other.alg && this.bytes.length === other.bytes.length && this.bytes.every((b, i) => b === other.bytes[i]);
  }

  /**
   * Verifies a signature created by the holder of the corresponding private key.
   * @param message The signed message
   * @param signature The signature
   * @returns `true` if the signature is valid
   */
  public async verify(message: Uint8Array<ArrayBuffer>, signature: Uint8Array): Promise<boolean> {
    return this.verifier.verify(message, signature);
  }

}

/**
 * A private key bound to a Composite ML-DSA signature algorithm, together with its public key.
 */
export class SignaturePrivateKey {

  readonly alg: CompositeSigAlg;

  private constructor(private readonly bytes: Uint8Array<ArrayBuffer>, readonly publicKey: SignaturePublicKey, private readonly signer: CompositeSigner) {
    this.alg = publicKey.alg;
  }

  /**
   * Creates a new key pair. Both of its components are freshly generated, as they must not be used anywhere else.
   * @param alg The algorithm to bind the key to
   * @returns The private key
   */
  public static async generate(alg: CompositeSigAlg): Promise<SignaturePrivateKey> {
    const keyPair = await CompositeMlDsa.forAlg(alg).generateKeyPair();
    return SignaturePrivateKey.fromBytes(alg, keyPair.privateKey, keyPair.publicKey);
  }

  /**
   * Parses an AKP JWK that carries private key material.
   *
   * `priv` must belong to `pub`, since mismatched parameters may be a sign of tampering
   * (<a href="https://www.rfc-editor.org/rfc/rfc9964#section-7.4">RFC 9964, Section 7.4</a>).
   * @param jwk The JWK
   * @returns The private key
   * @throws Error if the JWK is malformed, bound to an unsupported algorithm, lacks private key material or is inconsistent
   */
  public static async fromJwk(jwk: unknown): Promise<SignaturePrivateKey> {
    const akp = requireAkp(jwk, CompositeMlDsa.isSupported);
    if (typeof akp.priv !== 'string') {
      throw new Error('JWK contains no private key material');
    }
    return SignaturePrivateKey.fromBytes(akp.alg, decode(akp.priv), decode(akp.pub));
  }

  private static async fromBytes(alg: CompositeSigAlg, privateKey: Uint8Array<ArrayBuffer>, publicKey: Uint8Array<ArrayBuffer>): Promise<SignaturePrivateKey> {
    const signer = await CompositeMlDsa.forAlg(alg).signer(privateKey, publicKey);
    return new SignaturePrivateKey(privateKey, await SignaturePublicKey.fromBytes(alg, publicKey), signer);
  }

  /**
   * Encodes this key as JWK.
   * @returns An AKP JWK including the private key material
   */
  public toJwk(): AkpJwk {
    return { ...this.publicKey.toJwk(), priv: base64urlnopad.encode(this.bytes) };
  }

  /**
   * Signs a message.
   * @param message The message
   * @returns The signature
   */
  public async sign(message: Uint8Array<ArrayBuffer>): Promise<Uint8Array<ArrayBuffer>> {
    return this.signer.sign(message);
  }

  /**
   * Wipes the private key material. The key must not be used afterwards.
   */
  public destroy(): void {
    this.bytes.fill(0x00);
    this.signer.destroy();
  }

}

function isHpkeKeAlg(alg: unknown): alg is HpkeKeAlg {
  return alg === HPKE_9_KE;
}

// checks the members common to public and private AKP JWKs
function requireAkp<A extends string>(jwk: unknown, isSupported: (alg: unknown) => alg is A): AkpJwk & { alg: A } {
  if (typeof jwk !== 'object' || jwk === null) {
    throw new Error('JWK must be an object');
  }
  const { kty, alg, pub } = jwk as Record<string, unknown>;
  if (kty !== 'AKP') {
    throw new Error(`Unsupported JWK key type: ${kty}`);
  }
  if (!isSupported(alg)) { // a key published for one algorithm (or HPKE mode) must not be used with another
    throw new Error(`Unsupported AKP algorithm: ${alg}`);
  }
  if (typeof pub !== 'string') {
    throw new Error('AKP JWK lacks "pub"');
  }
  return jwk as AkpJwk & { alg: A };
}

// RFC 7638 using SHA-256. For AKP keys, the required members are `alg`, `kty` and `pub`
async function akpThumbprint(jwk: AkpJwk): Promise<Uint8Array<ArrayBuffer>> {
  const orderedJson = `{"alg":"${jwk.alg}","kty":"${jwk.kty}","pub":"${jwk.pub}"}`;
  return new Uint8Array(await crypto.subtle.digest('SHA-256', UTF8.encode(orderedJson)));
}

function decode(base64url: string): Uint8Array<ArrayBuffer> {
  try {
    return base64urlnopad.decode(base64url) as Uint8Array<ArrayBuffer>;
  } catch (error) {
    throw new Error('Invalid AKP key material', { cause: error });
  }
}
