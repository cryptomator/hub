import { shake256 } from '@noble/hashes/sha3.js';
import { concatBytes } from '@noble/hashes/utils.js';
import { XWing } from './xwing';

const MODE_BASE = 0x00;
const HPKE_V1 = Uint8Array.of(0x48, 0x50, 0x4b, 0x45, 0x2d, 0x76, 0x31); // "HPKE-v1"
const SECRET_LABEL = Uint8Array.of(0x73, 0x65, 0x63, 0x72, 0x65, 0x74); // "secret"
const EMPTY = new Uint8Array();
const AES_GCM_TAG_BITS = 128;

export type HpkeSender = {
  /** The encapsulated secret to be transmitted to the recipient */
  enc: Uint8Array<ArrayBuffer>,
  /** The sender's encryption context */
  context: HpkeContext
};

// visible for testing
export type DerivedKeys = {
  key: Uint8Array<ArrayBuffer>,
  baseNonce: Uint8Array<ArrayBuffer>
};

/**
 * An HPKE ciphersuite (KEM, KDF, AEAD) as defined in <a href="https://datatracker.ietf.org/doc/draft-ietf-hpke-hpke/">draft-ietf-hpke-hpke</a>, offering the
 * `mode_base` sender and recipient setups. Neither the other modes (`mode_psk`, `mode_auth`, `mode_auth_psk`) nor the secret export interface are supported.
 */
export class HPKE {

  private constructor(
    /** The JOSE `alg` name of the suite's Integrated Encryption variant (the Key Encryption variant appends `-KE`) */
    readonly baseName: string,
    private readonly suiteId: Uint8Array,
    private readonly nk: number,
    private readonly nn: number,
    private readonly nh: number
  ) { }

  /**
   * The suite registered as `HPKE-9` by <a href="https://datatracker.ietf.org/doc/draft-ietf-jose-hpke-pq-pqt/">draft-ietf-jose-hpke-pq-pqt</a>.
   * @returns MLKEM768-X25519 (KEM `0x647a`), SHAKE256 (KDF `0x0011`), AES-256-GCM (AEAD `0x0002`)
   */
  public static hpke9(): HPKE {
    return new HPKE('HPKE-9', HPKE.suiteId(0x647a, 0x0011, 0x0002), 32, 12, 64);
  }

  // visible for testing
  public static suiteId(kemId: number, kdfId: number, aeadId: number): Uint8Array<ArrayBuffer> {
    return Uint8Array.of(0x48, 0x50, 0x4b, 0x45, kemId >>> 8, kemId & 0xff, kdfId >>> 8, kdfId & 0xff, aeadId >>> 8, aeadId & 0xff); // "HPKE" || I2OSP(kem_id, 2) || I2OSP(kdf_id, 2) || I2OSP(aead_id, 2)
  }

  /**
   * `SetupBaseS`: encapsulates a shared secret for the recipient and derives the sender's encryption context.
   * @param pkR The recipient's public key
   * @param info Application-supplied information
   * @param randomness Replaces the randomness of the KEM, only to be used for reproducing test vectors
   * @returns The encapsulated secret and the sender's context
   * @throws Error if the public key is invalid
   */
  public async setupS(pkR: Uint8Array, info: Uint8Array, randomness?: Uint8Array): Promise<HpkeSender> {
    const { ciphertext, sharedSecret } = await XWing.encapsulate(pkR, randomness);
    try {
      return { enc: ciphertext, context: await this.keySchedule(sharedSecret, info, ['encrypt']) };
    } finally {
      sharedSecret.fill(0x00);
    }
  }

  /**
   * `SetupBaseR`: decapsulates the shared secret and derives the recipient's encryption context.
   * @param enc The encapsulated secret
   * @param skR The recipient's private key
   * @param info Application-supplied information
   * @returns The recipient's context
   * @throws {DecapsulationError} if `enc` can not be decapsulated
   */
  public async setupR(enc: Uint8Array, skR: Uint8Array, info: Uint8Array): Promise<HpkeContext> {
    const sharedSecret = await XWing.decapsulate(enc, skR);
    try {
      return await this.keySchedule(sharedSecret, info, ['decrypt']);
    } finally {
      sharedSecret.fill(0x00);
    }
  }

  private async keySchedule(sharedSecret: Uint8Array, info: Uint8Array, keyUsages: KeyUsage[]): Promise<HpkeContext> {
    const { key, baseNonce } = HPKE.combineSecrets(this.suiteId, sharedSecret, info, this.nk, this.nn, this.nh);
    try {
      const aeadKey = await crypto.subtle.importKey('raw', key, { name: 'AES-GCM' }, false, keyUsages);
      return new HpkeContext(aeadKey, baseNonce);
    } finally {
      key.fill(0x00);
    }
  }

  /**
   * `CombineSecrets_OneStage` in `mode_base` (i.e. without a PSK) using SHAKE256, see draft-ietf-hpke-hpke, Section 5.1.
   * @param suiteId The `suite_id` of the ciphersuite
   * @param sharedSecret The KEM shared secret
   * @param info Application-supplied information
   * @param nk The AEAD key length `Nk`
   * @param nn The AEAD nonce length `Nn`
   * @param nh The KDF output length `Nh`, i.e. the length of the (unused) exporter secret
   * @returns The AEAD key and base nonce
   */
  // visible for testing
  public static combineSecrets(suiteId: Uint8Array, sharedSecret: Uint8Array, info: Uint8Array, nk: number, nn: number, nh: number): DerivedKeys {
    const secrets = concatBytes(lengthPrefixed(EMPTY), lengthPrefixed(sharedSecret)); // psk || shared_secret
    const context = concatBytes(Uint8Array.of(MODE_BASE), lengthPrefixed(EMPTY), lengthPrefixed(info)); // mode || psk_id || info
    const secret = HPKE.labeledDerive(suiteId, secrets, SECRET_LABEL, context, nk + nn + nh);
    try {
      return { key: secret.slice(0, nk), baseNonce: secret.slice(nk, nk + nn) }; // secret[nk + nn:] is the exporter secret
    } finally {
      secrets.fill(0x00);
      secret.fill(0x00);
    }
  }

  // `LabeledDerive` for one-stage KDFs, see draft-ietf-hpke-hpke, Section 4.4
  private static labeledDerive(suiteId: Uint8Array, ikm: Uint8Array, label: Uint8Array, context: Uint8Array, length: number): Uint8Array {
    const labeledIkm = concatBytes(ikm, HPKE_V1, suiteId, lengthPrefixed(label), i2osp2(length), context);
    try {
      return shake256(labeledIkm, { dkLen: length });
    } finally {
      labeledIkm.fill(0x00);
    }
  }

}

/**
 * An HPKE encryption context as defined in draft-ietf-hpke-hpke, Section 5.2, using AES-GCM.
 * A sender's context can only seal, a recipient's context can only open.
 */
export class HpkeContext {

  // the sequence number is encoded into the low 4 bytes of the nonce, so refuse further messages before it would wrap and reuse a nonce
  private static readonly MESSAGE_LIMIT = 0xFFFFFFFF;

  private sequence = 0;

  // visible for testing
  constructor(private readonly key: CryptoKey, private readonly baseNonce: Uint8Array<ArrayBuffer>, sequence: number = 0) {
    this.sequence = sequence;
  }

  /**
   * Encrypts a message.
   * @param aad Associated data to authenticate
   * @param pt The plaintext
   * @returns The ciphertext including the authentication tag
   */
  public async seal(aad: Uint8Array, pt: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
    const params = this.nextParams(aad);
    return new Uint8Array(await crypto.subtle.encrypt(params, this.key, pt as Uint8Array<ArrayBuffer>));
  }

  /**
   * Decrypts a message.
   * @param aad Associated data to authenticate
   * @param ct The ciphertext including the authentication tag
   * @returns The plaintext
   * @throws Error if the ciphertext or the associated data are not authentic
   */
  public async open(aad: Uint8Array, ct: Uint8Array): Promise<Uint8Array<ArrayBuffer>> {
    const params = this.nextParams(aad);
    return new Uint8Array(await crypto.subtle.decrypt(params, this.key, ct as Uint8Array<ArrayBuffer>));
  }

  // computes the nonce for the current sequence number and increments it, regardless of the outcome of the operation
  private nextParams(aad: Uint8Array): AesGcmParams {
    if (this.sequence > HpkeContext.MESSAGE_LIMIT) {
      throw new Error('HPKE message limit reached');
    }
    const nonce = this.baseNonce.slice();
    const view = new DataView(nonce.buffer);
    const offset = nonce.length - 4;
    view.setUint32(offset, (view.getUint32(offset, false) ^ this.sequence) >>> 0, false);
    this.sequence++;
    return { name: 'AES-GCM', iv: nonce, additionalData: aad as Uint8Array<ArrayBuffer>, tagLength: AES_GCM_TAG_BITS };
  }

}

// lengthPrefixed(x) = concat(I2OSP(len(x), 2), x)
function lengthPrefixed(x: Uint8Array): Uint8Array {
  return concatBytes(i2osp2(x.length), x);
}

function i2osp2(i: number): Uint8Array {
  if (!Number.isInteger(i) || i < 0 || i > 0xFFFF) {
    throw new Error('Value does not fit into 2 bytes');
  }
  return Uint8Array.of(i >>> 8, i & 0xff);
}
