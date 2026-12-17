import { base32, base64, base64urlnopad } from '@scure/base';
import JSZip from 'jszip';
import { VaultDto } from './backend';
import { AccessTokenPayload, AccessTokenProducing, OtherVaultMember, RecoveryKeyProducing, UserKeys, VaultTemplateProducing } from './crypto';
import { JWE, JWEHeader, JsonJWE, Recipient } from './jwe';
import { CRC32, DB, UTF8, wordEncoder } from './util';

/** Key ID of the member key (`A256KW`) recipient of a `vault.uvf` file. */
export const MEMBER_KEY_KID = 'org.cryptomator.hub.memberkey';

/** Key ID of the recovery key (`ECDH-ES+A256KW`) recipient of a `vault.uvf` file. */
export const RECOVERY_KEY_KID = 'org.cryptomator.recoverykey';

/**
 * KDF context of the key protecting a file header, which depends on the type of the node the encrypted object belongs to.
 * @see https://github.com/encryption-alliance/unified-vault-format/tree/develop/file-content-encryption#general-requirements
 */
export type HeaderContext = 'fileHeader' | 'dirHeader' | 'symlinkHeader';

export type MetadataPayload = {
  fileFormat: 'AES-256-GCM-32k';
  nameFormat: 'AES-SIV-512-B64URL';
  seeds: Record<string, string>;
  initialSeed: string;
  latestSeed: string;
  kdf: 'HKDF-SHA512';
  kdfSalt: string;
  /** threshold in bytes above which file names get shortened; shortening is disabled if `-1` or absent */
  nameShorteningThreshold?: number;
  recipientDetails: Record<string, RecipientDetails>;
  'org.cryptomator.automaticAccessGrant': VaultMetadataJWEAutomaticAccessGrantDto;
  [customField: string]: unknown;
};

/**
 * What the author of a `vault.uvf` file committed to for one of its recipients. Unlike the per-recipient header, this is part of the encrypted payload and therefore authentic.
 * @see https://github.com/encryption-alliance/unified-vault-format/tree/develop/vault-metadata#recipient-details
 */
export type RecipientDetails = {
  /** the recipient's key management algorithm */
  alg: string;
  /** the recipient's public key, present if and only if `alg` wraps the CEK with a public key */
  jwk?: JsonWebKey;
  [vendorSpecific: string]: unknown;
};

type VaultMetadataJWEAutomaticAccessGrantDto = {
  enabled: boolean,
  /**
   * Maximum Web of Trust distance (number of signatures in the trust chain from an existing vault member to a new
   * member) up to which access may be granted automatically:
   * - `0`: self-signed identities only (no practical use case)
   * - `1`: direct trust (an existing member has signed the new member's key directly)
   * - `>= 2`: transitive trust (a chain of up to N signatures)
   *
   * A value of `-1` is reserved for downstream products that disable the trust check entirely. This client neither
   * produces nor honors it: such vaults simply receive no automatic grants from here.
   */
  trustThreshold: number
};

type UvfAccessTokenPayload = AccessTokenPayload & {
  /**
   * optional private key of the recovery key pair (PKCS8-encoded; only shared with vault owners)
   */
  recoveryKey?: string;
};

// #region Member Key
/**
 * The AES Key Wrap Key used to encapsulate the UVF Vault Metadata CEK for a vault member.
 * This key is encrypted for each vault member individually, using the user's public key.
 */
export class MemberKey {

  public static readonly KEY_DESIGNATION: AesKeyGenParams | AesKeyAlgorithm = { name: 'AES-KW', length: 256 };

  public static readonly KEY_USAGE: KeyUsage[] = ['wrapKey', 'unwrapKey'];

  protected constructor(readonly key: CryptoKey) { }

  /**
   * Creates a new vault member key
   * @returns new key
   */
  public static async create(): Promise<MemberKey> {
    const key = await crypto.subtle.generateKey(MemberKey.KEY_DESIGNATION, true, MemberKey.KEY_USAGE);
    return new MemberKey(key);
  }

  /**
   * Creates a new vault member key
   * @param encodedKey base64-encoded raw 256 bit key (as retrieved from {@link AccessTokenPayload#key})
   * @returns new key
   */
  public static async load(encodedKey: string): Promise<MemberKey> {
    let rawKey: Uint8Array<ArrayBuffer> = new Uint8Array();
    try {
      rawKey = base64.decode(encodedKey) as Uint8Array<ArrayBuffer>;
      const memberKey = await crypto.subtle.importKey('raw', rawKey, MemberKey.KEY_DESIGNATION, true, MemberKey.KEY_USAGE);
      return new MemberKey(memberKey);
    } finally {
      rawKey.fill(0x00);
    }
  }

  /**
   * Encodes the key
   * @returns member key in base64-encoded raw format
   */
  public async serializeKey(): Promise<string> {
    const bytes = await crypto.subtle.exportKey('raw', this.key);
    return base64.encode(new Uint8Array(bytes));
  }

}
// #endregion

// #region Recovery Key
/**
 * The Recovery Key Pair used to encapsulate the UVF Vault Metadata CEK for recovery purposes.
 */
export class RecoveryKey {

  public static readonly KEY_DESIGNATION: EcKeyGenParams = { name: 'ECDH', namedCurve: 'P-384' };

  public static readonly KEY_USAGES: KeyUsage[] = ['deriveKey', 'deriveBits'];

  protected constructor(readonly publicKey: CryptoKey, readonly privateKey?: CryptoKey) { }

  /**
   * Creates a new vault member key
   * @returns new key
   */
  public static async create(): Promise<RecoveryKey> {
    const keypair = await crypto.subtle.generateKey(RecoveryKey.KEY_DESIGNATION, true, RecoveryKey.KEY_USAGES);
    return new RecoveryKey(keypair.publicKey, keypair.privateKey);
  }

  /**
   * Imports the public key of the recovery key pair.
   * @param publicKey the DER-encoded public key
   * @param publicKey the PKCS8-encoded private key
   * @returns recovery key for encrypting vault metadata
   */
  public static async import(publicKey: CryptoKey | Uint8Array<ArrayBuffer>, privateKey?: CryptoKey | Uint8Array<ArrayBuffer>): Promise<RecoveryKey> {
    if (publicKey instanceof Uint8Array) {
      publicKey = await crypto.subtle.importKey('spki', publicKey, RecoveryKey.KEY_DESIGNATION, true, []);
    }
    if (privateKey instanceof Uint8Array) {
      privateKey = await crypto.subtle.importKey('pkcs8', privateKey, RecoveryKey.KEY_DESIGNATION, true, RecoveryKey.KEY_USAGES);
    }
    return new RecoveryKey(publicKey, privateKey);
  }

  /**
   * Restores the Recovery Key Pair
   * @param recoveryKey the encoded recovery key
   * @returns complete recovery key for decrypting vault metadata
   * @throws DecodeUvfRecoveryKeyError, if passing a malformed recovery key
   */
  public static async recover(recoveryKey: string): Promise<RecoveryKey> {
    // decode and check recovery key:
    let decoded;
    try {
      decoded = wordEncoder.decode(recoveryKey);
    } catch (error) {
      throw new DecodeUvfRecoveryKeyError(error instanceof Error ? error.message : 'Internal error. See console log for more info.');
    }

    const paddingLength = decoded[decoded.length - 1];
    if (paddingLength < 0x01 || paddingLength > 0x03 || decoded.length < paddingLength) {
      throw new DecodeUvfRecoveryKeyError('Invalid padding');
    }
    const unpadded = decoded.subarray(0, -paddingLength);
    if (unpadded.length < 2) {
      throw new DecodeUvfRecoveryKeyError('Invalid recovery key length.');
    }
    const checksum = unpadded.subarray(-2);
    const rawkey = unpadded.slice(0, -2);
    const crc32 = CRC32.compute(rawkey);
    if (checksum[0] !== (crc32 & 0xFF)
      || checksum[1] !== (crc32 >> 8 & 0xFF)) {
      throw new DecodeUvfRecoveryKeyError('Invalid recovery key checksum.');
    }

    // construct new RecoveryKey from recovered key
    const privateKey = await crypto.subtle.importKey('pkcs8', rawkey, RecoveryKey.KEY_DESIGNATION, true, RecoveryKey.KEY_USAGES);
    const jwk = await crypto.subtle.exportKey('jwk', privateKey);
    delete jwk.d; // remove private part
    const publicKey = await crypto.subtle.importKey('jwk', jwk, RecoveryKey.KEY_DESIGNATION, true, []);
    return new RecoveryKey(publicKey, privateKey);
  }

  public async createRawRecoveryKey(): Promise<Uint8Array> {
    if (!this.privateKey) {
      throw new Error('Private key not available');
    }
    const rawkey = new Uint8Array(await crypto.subtle.exportKey('pkcs8', this.privateKey));

    // add 16 bit checksum:
    const crc32 = CRC32.compute(rawkey);
    const checksum = new Uint8Array(2);
    checksum[0] = crc32 & 0xff;      // append the least significant byte of the crc
    checksum[1] = crc32 >> 8 & 0xff; // followed by the second-least significant byte
    const combined = new Uint8Array([...rawkey, ...checksum]);

    // add 1-3 bytes of padding:
    const numPaddingBytes = 3 - (combined.length % 3);
    const padding = new Uint8Array(numPaddingBytes);
    padding.fill(numPaddingBytes & 0xFF); // 01 or 02 02 or 03 03 03

    return new Uint8Array([...combined, ...padding]);
  }

  /**
   * Encodes the private key as a list of words
   * @returns private key in a human-readable encoding
   */
  public async createRecoveryKey(): Promise<string> {
    const recoveryKeyBytes = await this.createRawRecoveryKey();

    // encode using human-readable words:
    return wordEncoder.encodePadded(recoveryKeyBytes);
  }

  /**
   * Encodes the private key
   * @returns private key in base64-encoded DER format
   */
  public async serializePrivateKey(): Promise<string> {
    if (!this.privateKey) {
      throw new Error('Private key not available');
    }
    const bytes = await crypto.subtle.exportKey('pkcs8', this.privateKey);
    return base64.encode(new Uint8Array(bytes));
  }

  /**
   * Verifies that the private key belongs to the public key, by agreeing on a secret with an ephemeral key pair from both sides.
   * @throws Error if the private key is not available or the keys do not belong together
   */
  public async verifyKeyPair(): Promise<void> {
    if (!this.privateKey) {
      throw new Error('Private key not available');
    }
    // not comparing exported coordinates: an imported private key may carry a public key that does not belong to it
    const ephemeral = await crypto.subtle.generateKey(RecoveryKey.KEY_DESIGNATION, false, ['deriveBits']);
    const [viaPrivateKey, viaPublicKey] = await Promise.all([
      crypto.subtle.deriveBits({ name: 'ECDH', public: ephemeral.publicKey }, this.privateKey, 384),
      crypto.subtle.deriveBits({ name: 'ECDH', public: this.publicKey }, ephemeral.privateKey, 384)
    ]);
    if (base64.encode(new Uint8Array(viaPrivateKey)) !== base64.encode(new Uint8Array(viaPublicKey))) {
      throw new Error('Recovery key pair mismatch: private key does not belong to public key');
    }
  }

  /**
   * Exports the public key
   * @returns public key as a JWK consisting of nothing but the key type, curve and coordinates
   */
  public async publicJwk(): Promise<JsonWebKey> {
    const jwk = await crypto.subtle.exportKey('jwk', this.publicKey);
    return {
      kty: jwk.kty,
      crv: jwk.crv,
      x: jwk.x,
      y: jwk.y
    };
  }

}

export class DecodeUvfRecoveryKeyError extends Error {

  constructor(message: string) {
    super(message);
  }

}

// #endregion

/**
 * Thrown when a `vault.uvf` file uses a file format, name format or KDF that is not supported by this implementation, or when it was written for a pre-release draft of the specification.
 */
export class UnsupportedVaultFormatError extends Error {

  constructor(message: string) {
    super(message);
    this.name = 'UnsupportedVaultFormatError';
  }

}

/**
 * Thrown when a `vault.uvf` file lacks a seed that this browser has seen in an earlier, validated version of the file. Either an outdated version of the file is being
 * presented, or one that somebody authored anew, e.g. a former member of the vault trying to make others encrypt for seeds they know.
 */
export class VaultRollbackError extends Error {

  constructor() {
    super('Vault metadata lacks a previously seen seed. It may be outdated or forged.');
    this.name = 'VaultRollbackError';
  }

}

// #region Seed pinning
/**
 * The digests of all seeds this browser has seen in validated versions of a vault's metadata file, pinned in the browser's IndexedDB.
 *
 * A `vault.uvf` file carries no version counter, but every security-relevant change to it adds a seed. A file lacking a seed that has been seen before is therefore
 * outdated or forged. The digest of a seed reveals nothing about the seed, but can not be produced without knowing it.
 * @see https://github.com/encryption-alliance/unified-vault-format/blob/develop/implementation-notes.md#seed-pinning
 */
export class PinnedSeeds {

  protected constructor(readonly digests: ReadonlySet<string>) { }

  /**
   * Pins the given seed digests, which must stem from a validated metadata file.
   * @param digests The base64url-encoded seed digests to pin
   * @returns The pinned seed digests (not yet stored)
   */
  public static of(digests: Iterable<string>): PinnedSeeds {
    return new PinnedSeeds(new Set(digests));
  }

  /**
   * Attempts to load previously pinned seed digests from the browser's IndexedDB.
   * @param vaultId The vault whose pinned seed digests to load
   * @returns The pinned seed digests, if any
   */
  public static async load(vaultId: string): Promise<PinnedSeeds | undefined> {
    const pinned: string[] | undefined = await DB.transaction(DB.PINNED_SEEDS_STORE, 'readonly', tx => {
      return tx.objectStore(DB.PINNED_SEEDS_STORE).get(vaultId);
    });
    return pinned ? PinnedSeeds.of(pinned) : undefined;
  }

  /**
   * Stores the pinned seed digests in the browser's IndexedDB, replacing any previous pin of the vault.
   * @param vaultId The vault whose seed digests are pinned
   */
  public async store(vaultId: string): Promise<void> {
    await DB.transaction(DB.PINNED_SEEDS_STORE, 'readwrite', tx => {
      return tx.objectStore(DB.PINNED_SEEDS_STORE).put([...this.digests], vaultId);
    });
  }

  /**
   * Asserts that every pinned seed digest is among the given ones.
   * @param digests The base64url-encoded digests of the seeds of a metadata file
   * @throws {VaultRollbackError} if a pinned seed digest is missing
   */
  public assertContainedIn(digests: ReadonlySet<string>): void {
    for (const pinned of this.digests) {
      if (!digests.has(pinned)) {
        throw new VaultRollbackError();
      }
    }
  }

}
// #endregion

// #region Vault metadata
/**
 * The UVF Metadata file
 */
export class VaultMetadata {

  // not an ES private field (`#`): instances are held in Vue refs, whose proxies can not access those
  private currentLatestSeedId: number;

  private constructor(
    public automaticAccessGrant: VaultMetadataJWEAutomaticAccessGrantDto,
    readonly seeds: Map<number, Uint8Array<ArrayBuffer>>,
    readonly initialSeedId: number,
    latestSeedId: number,
    readonly kdfSalt: Uint8Array<ArrayBuffer>,
    /** the recipients the file was encrypted for when it was read; empty for a new vault, replaced when {@link encrypt encrypting} */
    readonly recipientDetails: Record<string, RecipientDetails>,
    /** threshold in bytes above which file names get shortened; shortening is disabled if `-1` or `undefined` */
    readonly nameShorteningThreshold: number | undefined,
    // what this implementation does not interpret but has to carry over when writing the file: unknown payload fields and unknown protected header parameters
    private readonly preserved: { payload: Record<string, unknown>, protectedHeader: JWEHeader }) {
    if (!seeds.has(initialSeedId)) {
      throw new Error('Initial seed is missing');
    }
    if (!seeds.has(latestSeedId)) {
      throw new Error('Latest seed is missing');
    }
    this.currentLatestSeedId = latestSeedId;
  }

  /** ID of the seed used for new files and directories */
  public get latestSeedId(): number {
    return this.currentLatestSeedId;
  }

  /**
   * Adds a fresh random seed and makes it the latest one, so that files and directories created from now on are protected from anyone who only knows the previous seeds.
   * All existing seeds are kept, as existing data remains encrypted with them.
   * @returns the ID of the new seed
   */
  public async addSeed(): Promise<number> {
    let seed: Uint8Array<ArrayBuffer>;
    let seedId: number;
    do { // the ID is derived from the seed, so draw anew in the (unlikely) case it is taken
      seed = crypto.getRandomValues(new Uint8Array(32));
      seedId = await computeSeedId(seed, this.kdfSalt);
    } while (this.seeds.has(seedId));
    this.seeds.set(seedId, seed);
    this.currentLatestSeedId = seedId;
    return seedId;
  }

  /**
   * Creates a new UVF vault
   * @param automaticAccessGrant Configuration instructing the client how to automatically deal with permission requests
   * @returns new vault
   */
  public static async create(automaticAccessGrant: VaultMetadataJWEAutomaticAccessGrantDto): Promise<VaultMetadata> {
    const initialSeedValue = new Uint8Array(32);
    const kdfSalt = new Uint8Array(32);
    crypto.getRandomValues(initialSeedValue);
    crypto.getRandomValues(kdfSalt);
    const initialSeedNo = await computeSeedId(initialSeedValue, kdfSalt);
    const seeds: Map<number, Uint8Array<ArrayBuffer>> = new Map<number, Uint8Array<ArrayBuffer>>();
    seeds.set(initialSeedNo, initialSeedValue);
    return new VaultMetadata(automaticAccessGrant, seeds, initialSeedNo, initialSeedNo, kdfSalt, {}, RECOMMENDED_NAME_SHORTENING_THRESHOLD, { payload: {}, protectedHeader: {} });
  }

  public get initialSeed(): Uint8Array<ArrayBuffer> {
    if (!this.seeds.has(this.initialSeedId)) {
      throw new Error('Illegal State');
    }
    return this.seeds.get(this.initialSeedId)!;
  }

  public get latestSeed(): Uint8Array<ArrayBuffer> {
    if (!this.seeds.has(this.latestSeedId)) {
      throw new Error('Illegal State');
    }
    return this.seeds.get(this.latestSeedId)!;
  }

  /**
   * Computes the digests of all seeds, which identify the seeds without revealing anything about them.
   * @returns the base64url-encoded 32 byte digest of every seed
   */
  public async seedDigests(): Promise<Set<string>> {
    const digests = await Promise.all([...this.seeds.values()].map(seed => computeSeedDigest(seed, this.kdfSalt)));
    return new Set(digests.map(digest => base64urlnopad.encode(digest)));
  }

  /**
   * Decrypts the vault metadata using the members' vault key
   * @param uvfMetadataFile contents of the `vault.uvf` file
   * @param memberKey the vault members' wrapping key
   * @returns Decrypted vault metadata
   */
  public static async decryptWithMemberKey(uvfMetadataFile: string, memberKey: MemberKey): Promise<VaultMetadata> {
    return VaultMetadata.decrypt(uvfMetadataFile, Recipient.a256kw(MEMBER_KEY_KID, memberKey.key));
  }

  /**
   * Decrypts the vault metadata using the recovery key
   * @param uvfMetadataFile contents of the `vault.uvf` file
   * @param recoveryKey the vault's recovery key
   * @returns Decrypted vault metadata
   */
  public static async decryptWithRecoveryKey(uvfMetadataFile: string, recoveryKey: RecoveryKey): Promise<VaultMetadata> {
    if (!recoveryKey.privateKey) {
      throw new Error('Recovery key does not have a private key');
    }
    return VaultMetadata.decrypt(uvfMetadataFile, Recipient.ecdhEs(RECOVERY_KEY_KID, recoveryKey.privateKey));
  }

  // decrypts the `vault.uvf` JWE for the given recipient, validating the protected header and the (unauthenticated) recipient headers against the payload
  private static async decrypt(uvfMetadataFile: string, recipient: Recipient): Promise<VaultMetadata> {
    const json: JsonJWE = JSON.parse(uvfMetadataFile);
    const jwe = JWE.parseJson(json);
    validateProtectedHeader(jwe.header);
    const payload: MetadataPayload = await jwe.decrypt(recipient, [SPEC_VERSION_HEADER]);
    const metadata = await VaultMetadata.createFromJson(payload, jwe.header);
    validateRecipients(jwe.recipientHeaders, metadata.recipientDetails);
    return metadata;
  }

  /**
   * Parses the decrypted payload of a `vault.uvf` file.
   * @param payload the decrypted JWE payload
   * @param protectedHeader the validated protected header of the file, whose parameters will be carried over when {@link encrypt encrypting}
   * @returns vault metadata
   * @throws UnsupportedVaultFormatError if `fileFormat`, `nameFormat` or `kdf` are not supported by this implementation or the payload lacks `recipientDetails`
   * @throws Error if the payload is malformed or a seed ID is not derived from its seed
   */
  public static async createFromJson(payload: MetadataPayload, protectedHeader: JWEHeader = {}): Promise<VaultMetadata> {
    // the spec requires implementations to halt on formats not defined in the spec version denoted by `uvf.spec.version`
    if (payload.fileFormat !== 'AES-256-GCM-32k') {
      throw new UnsupportedVaultFormatError(`Unsupported fileFormat: ${JSON.stringify(payload.fileFormat)}`);
    }
    if (payload.nameFormat !== 'AES-SIV-512-B64URL') {
      throw new UnsupportedVaultFormatError(`Unsupported nameFormat: ${JSON.stringify(payload.nameFormat)}`);
    }
    if (payload.kdf !== 'HKDF-SHA512') {
      throw new UnsupportedVaultFormatError(`Unsupported kdf: ${JSON.stringify(payload.kdf)}`);
    }
    const kdfSalt = base64urlnopad.decode(payload['kdfSalt']) as Uint8Array<ArrayBuffer>;
    if (kdfSalt.length !== 32) {
      throw new Error('Malformed kdfSalt');
    }
    const seeds = await parseSeeds(payload.seeds, kdfSalt);
    const initialSeedId = parseSeedId(payload['initialSeed']);
    const latestSeedId = parseSeedId(payload['latestSeed']);
    return new VaultMetadata(
      payload['org.cryptomator.automaticAccessGrant'],
      seeds,
      initialSeedId,
      latestSeedId,
      kdfSalt,
      parseRecipientDetails(payload.recipientDetails),
      parseNameShorteningThreshold(payload.nameShorteningThreshold),
      {
        payload: Object.fromEntries(Object.entries(payload).filter(([field]) => !INTERPRETED_PAYLOAD_FIELDS.has(field))),
        protectedHeader: Object.fromEntries(Object.entries(protectedHeader).filter(([param]) => !MANAGED_HEADER_PARAMS.has(param)))
      }
    );
  }

  /**
   * Encrypts the vault metadata
   * @param apiURL absolute base URL of the API
   * @param vault the corresponding vault
   * @param memberKey the vault members' AES wrapping key
   * @param recoveryKey the public part of the recovery EC key pair
   * @returns `vault.uvf` file contents
   */
  public async encrypt(apiURL: string, vault: VaultDto, memberKey: MemberKey, recoveryKey: RecoveryKey): Promise<string> {
    const apiBase = apiURL.endsWith('/') ? apiURL.slice(0, -1) : apiURL; // tolerate both `.../api` and `.../api/`
    // see https://github.com/encryption-alliance/unified-vault-format/tree/develop/vault-metadata#jose-header
    const protectedHeader: JWEHeader = {
      ...this.preserved.protectedHeader, // parameters of the file this was read from, e.g. vendor-specific ones of other applications
      // enc: 'A256GCM', // will be set by JWE.build()
      cty: 'json',
      crit: [SPEC_VERSION_HEADER],
      [SPEC_VERSION_HEADER]: SPEC_VERSION,
      [CANONICAL_HEADER]: `${apiBase}/vaults/${vault.id}/uvf/vault.uvf` // single source of truth for this vault
    };
    // commit to the recipients this file is encrypted for, so that readers can tell tampered recipient headers (keeping vendor-specific members of these recipients):
    const recipientDetails: Record<string, RecipientDetails> = {
      [MEMBER_KEY_KID]: { ...this.recipientDetails[MEMBER_KEY_KID], alg: EXPECTED_ALGS[MEMBER_KEY_KID] },
      [RECOVERY_KEY_KID]: { ...this.recipientDetails[RECOVERY_KEY_KID], alg: EXPECTED_ALGS[RECOVERY_KEY_KID], jwk: await recoveryKey.publicJwk() }
    };
    const payload: MetadataPayload = { ...this.payload(), recipientDetails: recipientDetails };
    const json = await JWE.build(payload, protectedHeader).withRecipients(Recipient.a256kw(MEMBER_KEY_KID, memberKey.key), Recipient.ecdhEs(RECOVERY_KEY_KID, recoveryKey.publicKey)).toJson();
    return JSON.stringify(json);
  }

  public payload(): MetadataPayload {
    const encodedSeeds: Record<string, string> = {};
    for (const [key, value] of this.seeds) {
      const seedId = stringifySeedId(key);
      encodedSeeds[seedId] = base64urlnopad.encode(value);
    }
    return {
      fileFormat: 'AES-256-GCM-32k',
      nameFormat: 'AES-SIV-512-B64URL',
      seeds: encodedSeeds,
      initialSeed: stringifySeedId(this.initialSeedId),
      latestSeed: stringifySeedId(this.latestSeedId),
      kdf: 'HKDF-SHA512',
      kdfSalt: base64urlnopad.encode(this.kdfSalt),
      ...(this.nameShorteningThreshold !== undefined && { nameShorteningThreshold: this.nameShorteningThreshold }),
      recipientDetails: this.recipientDetails,
      'org.cryptomator.automaticAccessGrant': this.automaticAccessGrant,
      ...this.preserved.payload
    };
  }

}

const SPEC_VERSION_HEADER = 'uvf.spec.version';
const SPEC_VERSION = 1;
const CANONICAL_HEADER = 'org.cryptomator.hub.canonical';

// protected header parameters set on every encryption; all others are carried over from the file that was read
const MANAGED_HEADER_PARAMS: ReadonlySet<string> = new Set(['enc', 'cty', 'crit', SPEC_VERSION_HEADER, CANONICAL_HEADER]);

// payload fields this implementation interprets; all others are carried over from the file that was read
const INTERPRETED_PAYLOAD_FIELDS: ReadonlySet<string> = new Set(['fileFormat', 'nameFormat', 'seeds', 'initialSeed', 'latestSeed', 'kdf', 'kdfSalt', 'nameShorteningThreshold', 'recipientDetails', 'org.cryptomator.automaticAccessGrant']);

// Threshold recommended by the specification. Hub itself only ever writes the root directory, whose path components are far shorter than any valid threshold.
const RECOMMENDED_NAME_SHORTENING_THRESHOLD = 220;
const MIN_NAME_SHORTENING_THRESHOLD = 46; // the length of a shortened name
const NAME_SHORTENING_DISABLED = -1;

// see https://github.com/encryption-alliance/unified-vault-format/tree/develop/file-name-shortening#parameters
function parseNameShorteningThreshold(json: unknown): number | undefined {
  if (json === undefined) {
    return undefined;
  }
  if (typeof json !== 'number' || !Number.isInteger(json) || (json !== NAME_SHORTENING_DISABLED && json < MIN_NAME_SHORTENING_THRESHOLD)) {
    throw new Error(`Invalid nameShorteningThreshold: ${JSON.stringify(json)}`);
  }
  return json;
}

// decodes the payload's `seeds` and verifies that every ID is derived from its seed
async function parseSeeds(json: unknown, kdfSalt: Uint8Array<ArrayBuffer>): Promise<Map<number, Uint8Array<ArrayBuffer>>> {
  if (!isJsonObject(json) || Object.keys(json).length === 0) {
    throw new Error('No seeds');
  }
  const seeds = new Map<number, Uint8Array<ArrayBuffer>>();
  for (const [key, encodedSeed] of Object.entries(json)) {
    const num = parseSeedId(key);
    const value = base64urlnopad.decode(encodedSeed as string) as Uint8Array<ArrayBuffer>;
    if (value.length !== 32) {
      throw new Error(`Malformed seed: ${key}`);
    }
    if (await computeSeedId(value, kdfSalt) !== num) {
      throw new Error(`Seed ID does not match its seed: ${key}`);
    }
    seeds.set(num, value);
  }
  return seeds;
}

/**
 * Validates the protected header of a `vault.uvf` file. Parameters other than the ones defined by the specification, e.g. vendor-specific ones, are ignored.
 * @param header the protected header of the JWE
 * @throws UnsupportedVaultFormatError if the file was written for another version of the specification
 * @throws Error if a parameter defined by the specification is missing, has another value than the specified one or must not be present
 * @see https://github.com/encryption-alliance/unified-vault-format/tree/develop/vault-metadata#jose-header
 */
export function validateProtectedHeader(header: JWEHeader): void {
  if (header[SPEC_VERSION_HEADER] !== SPEC_VERSION) {
    throw new UnsupportedVaultFormatError(`Unsupported UVF spec version: ${JSON.stringify(header[SPEC_VERSION_HEADER])}`);
  }
  if (JSON.stringify(header.crit) !== JSON.stringify([SPEC_VERSION_HEADER])) {
    throw new Error(`Unsupported critical header parameters: ${JSON.stringify(header.crit)}`);
  }
  if (header.enc !== 'A256GCM') {
    throw new Error(`Unsupported enc: ${JSON.stringify(header.enc)}`);
  }
  if (header.cty !== 'json') {
    throw new Error(`Unsupported cty: ${JSON.stringify(header.cty)}`);
  }
  if ('zip' in header) {
    throw new Error('Compression is not allowed');
  }
  if ('alg' in header || 'kid' in header) {
    throw new Error('alg and kid must be per-recipient header parameters');
  }
}

// the one key management algorithm of each recipient a Hub-managed vault has
const EXPECTED_ALGS: Readonly<Record<string, string>> = {
  [MEMBER_KEY_KID]: 'A256KW',
  [RECOVERY_KEY_KID]: 'ECDH-ES+A256KW'
};

function isJsonObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

// checks the structure of the payload's `recipientDetails`; whether its content is acceptable is up to validateRecipients()
function parseRecipientDetails(json: unknown): Record<string, RecipientDetails> {
  if (json === undefined) {
    throw new UnsupportedVaultFormatError('Vault metadata lacks recipientDetails. Vaults created with a pre-release draft of the UVF specification are not supported.');
  }
  if (!isJsonObject(json)) {
    throw new Error('Malformed recipientDetails');
  }
  for (const [kid, details] of Object.entries(json)) {
    if (!isJsonObject(details) || typeof details.alg !== 'string' || (details.jwk !== undefined && !isJsonObject(details.jwk))) {
      throw new Error(`Malformed recipientDetails: ${kid}`);
    }
  }
  return json as Record<string, RecipientDetails>;
}

/**
 * Validates the (unauthenticated) per-recipient headers of a `vault.uvf` file against the `recipientDetails` of its decrypted payload, and checks that the vault has exactly
 * the two recipients of a Hub-managed vault: the member key and the recovery key.
 * @param headers the per-recipient headers of the JWE
 * @param recipientDetails the `recipientDetails` of the decrypted payload
 * @throws Error if headers and details disagree or the recipients are not the expected two
 * @see https://github.com/encryption-alliance/unified-vault-format/blob/develop/implementation-notes.md#validation-on-unlock
 */
export function validateRecipients(headers: JWEHeader[], recipientDetails: Record<string, RecipientDetails>): void {
  const kids = validateRecipientHeaders(headers, recipientDetails);
  for (const [kid, details] of Object.entries(recipientDetails)) {
    validateRecipientDetails(kid, details);
  }
  if (kids.size !== Object.keys(EXPECTED_ALGS).length) {
    throw new Error(`Expected a member key and a recovery key recipient, got: ${[...kids].join(', ')}`);
  }
}

// spec rule: every recipient header has a unique kid with a recipientDetails entry of the same alg, and there is no entry without a recipient
function validateRecipientHeaders(headers: JWEHeader[], recipientDetails: Record<string, RecipientDetails>): Set<string> {
  const kids = new Set<string>();
  for (const header of headers) {
    const kid = header.kid;
    if (typeof kid !== 'string' || kids.has(kid)) {
      throw new Error(`Recipient without kid or duplicate kid: ${kid}`);
    }
    kids.add(kid);
    if (!Object.hasOwn(recipientDetails, kid)) {
      throw new Error(`Recipient ${kid} has no recipientDetails entry`);
    }
    if (recipientDetails[kid].alg !== header.alg) {
      throw new Error(`Recipient ${kid}: alg differs from recipientDetails`);
    }
  }
  const committedKids = Object.keys(recipientDetails);
  if (committedKids.length !== kids.size) { // every header has an entry, so equal sizes mean equal sets
    throw new Error(`recipients and recipientDetails disagree: ${[...kids].join(', ')} vs. ${committedKids.join(', ')}`);
  }
  return kids;
}

// spec rule: a jwk is committed exactly for public key algorithms; Hub's model: only the known kids, each with its one algorithm
function validateRecipientDetails(kid: string, details: RecipientDetails): void {
  const isPublicKeyAlg = /^(ECDH-|RSA)/.test(details.alg); // key agreement and key encryption, as opposed to symmetric key wrapping, direct and password-based encryption
  if (isPublicKeyAlg !== (details.jwk !== undefined)) {
    throw new Error(`Recipient ${kid}: jwk must be present exactly for public key algorithms`);
  }
  const jwkAlg = (details.jwk as { alg?: unknown } | undefined)?.alg;
  if (jwkAlg !== undefined && jwkAlg !== details.alg) {
    throw new Error(`Recipient ${kid}: jwk alg differs from recipientDetails alg`);
  }
  if (!Object.hasOwn(EXPECTED_ALGS, kid)) {
    throw new Error(`Unsupported recipient ${kid}`);
  }
  if (EXPECTED_ALGS[kid] !== details.alg) {
    throw new Error(`Recipient ${kid}: unsupported alg ${details.alg}`);
  }
}
// #endregion
// #region UVF

/**
 * A UVF-formatted Vault
 */
export class UniversalVaultFormat implements AccessTokenProducing, VaultTemplateProducing, RecoveryKeyProducing {

  // the `vault.uvf` file this vault was read from or encrypted to, together with the payload it contains, which tells whether the file is still up to date (see createMetadataFile())
  private metadataFile?: { contents: string, payload: string };

  private constructor(readonly metadata: VaultMetadata, readonly memberKey: MemberKey, readonly recoveryKey: RecoveryKey, validatedMetadataFile?: string) {
    if (validatedMetadataFile) {
      this.metadataFile = { contents: validatedMetadataFile, payload: JSON.stringify(metadata.payload()) };
    }
  }

  public static async create(automaticAccessGrant: VaultMetadataJWEAutomaticAccessGrantDto): Promise<UniversalVaultFormat> {
    const metadata = await VaultMetadata.create(automaticAccessGrant);
    const memberKey = await MemberKey.create();
    const recoveryKey = await RecoveryKey.create();
    return new UniversalVaultFormat(metadata, memberKey, recoveryKey);
  }

  public static async forTesting(metadata: VaultMetadata) {
    const memberKey = await MemberKey.create();
    const recoveryKey = await RecoveryKey.create();
    return new UniversalVaultFormat(metadata, memberKey, recoveryKey);
  }

  /**
   * Decrypts a UVF vault.
   * @param vault The vault to decrypt
   * @param accessToken The vault member's access token
   * @param userKeyPair THe vault member's key pair
   * @returns The decrypted vault
   * @throws {VaultRollbackError} if the vault metadata lacks a seed this browser has seen for this vault before
   * @throws Error if the vault metadata is invalid or the recovery key shared with a vault owner is not the vault's recovery key
   */
  public static async decrypt(vault: VaultDto, accessToken: string, userKeyPair: UserKeys): Promise<UniversalVaultFormat> {
    if (!vault.uvfMetadataFile) {
      throw new Error('Not a UVF vault.');
    }
    const payload = await userKeyPair.decryptAccessToken(accessToken) as UvfAccessTokenPayload;
    const memberKey = await MemberKey.load(payload.key);
    const metadata = await VaultMetadata.decryptWithMemberKey(vault.uvfMetadataFile, memberKey);
    const recoveryPrivateKey = payload.recoveryKey ? base64.decode(payload.recoveryKey) as Uint8Array<ArrayBuffer> : undefined;
    const recoveryKey = await UniversalVaultFormat.committedRecoveryKey(metadata, recoveryPrivateKey);
    const uvf = new UniversalVaultFormat(metadata, memberKey, recoveryKey, vault.uvfMetadataFile);
    await uvf.pinSeeds(vault.id);
    return uvf;
  }

  /**
   * Makes this browser remember the seeds of this vault, so that it will reject any later version of the vault metadata lacking one of them. To be called for metadata
   * that has been validated or created by this browser only.
   * @param vaultId The ID of this vault
   * @throws {VaultRollbackError} if this vault lacks a seed this browser has already seen for the given vault ID
   */
  public async pinSeeds(vaultId: string): Promise<void> {
    const digests = await this.metadata.seedDigests();
    const pinned = await UniversalVaultFormat.assertPinnedSeedsContainedIn(vaultId, digests);
    if (digests.size !== pinned?.digests.size) { // containing all pinned ones, a different size means newly seen seeds
      await PinnedSeeds.of(digests).store(vaultId);
    }
  }

  // checks the given seed digests against the ones pinned for the given vault, without pinning anything
  private static async assertPinnedSeedsContainedIn(vaultId: string, digests: ReadonlySet<string>): Promise<PinnedSeeds | undefined> {
    const pinned = await PinnedSeeds.load(vaultId);
    pinned?.assertContainedIn(digests);
    return pinned;
  }

  // The vault's recovery key as committed in the (authenticated) payload of the vault metadata, never as claimed by the server. If given, the private key must belong to it.
  private static async committedRecoveryKey(metadata: VaultMetadata, privateKey?: CryptoKey | Uint8Array<ArrayBuffer>): Promise<RecoveryKey> {
    const jwk = metadata.recipientDetails[RECOVERY_KEY_KID]?.jwk;
    if (!jwk) {
      throw new Error('Vault metadata lacks the public recovery key');
    }
    const publicKey = await crypto.subtle.importKey('jwk', { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y }, RecoveryKey.KEY_DESIGNATION, true, []);
    const recoveryKey = await RecoveryKey.import(publicKey, privateKey);
    if (privateKey) {
      await recoveryKey.verifyKeyPair();
    }
    return recoveryKey;
  }

  /** @inheritdoc */
  public async createPaddedRecoveryKeyBytes(): Promise<Uint8Array> {
    return this.recoveryKey.createRawRecoveryKey();
  }

  /**
   * Recovers a vault known to this Hub using the recovery key, replacing its member key. Its {@link createMetadataFile metadata file} and all access tokens need to be
   * replaced afterwards, and its seeds {@link pinSeeds pinned} once that succeeded.
   * @param vault The vault to recover
   * @param recoveryKey the vault's recovery key encoded into human-readable words
   * @returns The recovered vault
   * @throws {VaultRollbackError} if the vault metadata lacks a seed this browser has seen for this vault before
   */
  public static async recoverVault(vault: VaultDto & { uvfMetadataFile: string }, recoveryKey: string): Promise<UniversalVaultFormat> {
    const uvf = await UniversalVaultFormat.recoverWithoutNewSeed(vault.uvfMetadataFile, recoveryKey);
    // check before adding the new seed, but don't pin anything yet: the new seed must not be pinned before the server stored it
    await UniversalVaultFormat.assertPinnedSeedsContainedIn(vault.id, await uvf.metadata.seedDigests());
    await uvf.metadata.addSeed();
    return uvf;
  }

  /**
   * Recover the `vault.uvf` file using the recovery key, replacing its member key. Its {@link createMetadataFile metadata file} and all access tokens need to be replaced
   * afterwards.
   *
   * This does not check the seeds against the ones this browser has seen before. Use {@link recoverVault} for a vault known to this Hub.
   * @param uvfMetadataFile contents of the `vault.uvf` file
   * @param recoveryKey the vault's recovery key encoded into human-readable words
   * @returns The recovered vault
   */
  public static async recover(uvfMetadataFile: string, recoveryKey: string): Promise<UniversalVaultFormat> {
    const uvf = await UniversalVaultFormat.recoverWithoutNewSeed(uvfMetadataFile, recoveryKey);
    await uvf.metadata.addSeed();
    return uvf;
  }

  // Replacing the member key requires a new seed, since whoever knew the previous member key knows all previous seeds. Both public callers add it.
  private static async recoverWithoutNewSeed(uvfMetadataFile: string, recoveryKey: string): Promise<UniversalVaultFormat> {
    const recoveryKeyPair = await RecoveryKey.recover(recoveryKey);
    const metadata = await VaultMetadata.decryptWithRecoveryKey(uvfMetadataFile, recoveryKeyPair);
    const committedRecoveryKey = await UniversalVaultFormat.committedRecoveryKey(metadata, recoveryKeyPair.privateKey);
    const memberKey = await MemberKey.create();
    // not passing on the file: it is not encrypted for the new member key, so the recovered vault needs to be encrypted anew
    return new UniversalVaultFormat(metadata, memberKey, committedRecoveryKey);
  }

  /**
   * Returns the `vault.uvf` file. A decrypted vault returns the validated file it was read from verbatim, and repeated calls return the same file. The metadata is only
   * encrypted if there is no file containing it yet, i.e. for a new or recovered vault or after the metadata has been changed.
   * @param apiURL absolute base URL of the API (used when encrypting)
   * @param vault the vault (used when encrypting)
   * @returns `vault.uvf` file contents
   */
  public async createMetadataFile(apiURL: string, vault: VaultDto): Promise<string> {
    // every encryption wraps a fresh content key for the recipients, so an up-to-date file is never encrypted again
    const payload = JSON.stringify(this.metadata.payload());
    if (this.metadataFile?.payload !== payload) {
      this.metadataFile = { contents: await this.metadata.encrypt(apiURL, vault, this.memberKey, this.recoveryKey), payload: payload };
    }
    return this.metadataFile.contents;
  }

  public async computeRootDirId(): Promise<Uint8Array<ArrayBuffer>> {
    const initialSeed = await crypto.subtle.importKey('raw', this.metadata.initialSeed, { name: 'HKDF' }, false, ['deriveBits']);
    const rootDirId = await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-512', salt: this.metadata.kdfSalt, info: UTF8.encode('rootDirId') }, initialSeed, 256);
    return new Uint8Array(rootDirId);
  }

  public async computeRootDirIdHash(rootDirId: Uint8Array<ArrayBuffer>): Promise<string> {
    const initialSeed = await crypto.subtle.importKey('raw', this.metadata.initialSeed, { name: 'HKDF' }, false, ['deriveKey']);
    const hmacKey = await crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-512', salt: this.metadata.kdfSalt, info: UTF8.encode('hmac') }, initialSeed, { name: 'HMAC', hash: 'SHA-256', length: 512 }, false, ['sign']);
    const rootDirHash = await crypto.subtle.sign('HMAC', hmacKey, rootDirId);
    return base32.encode(new Uint8Array(rootDirHash).slice(0, 20));
  }

  /**
   * Encrypts a single-block file.
   * @param content the cleartext, which must fit into a single block
   * @param seedId ID of the seed to derive the header key from
   * @param headerContext KDF context matching the type of the node this file belongs to
   * @returns the encrypted file (header and body)
   */
  public async encryptFile(content: Uint8Array<ArrayBuffer>, seedId: number, headerContext: HeaderContext): Promise<Uint8Array> {
    const seed = this.metadata.seeds.get(seedId);
    if (!seed) {
      throw new Error('Seed not found');
    }
    if (content.length >= 32740) { // max single-block cleartext size without needing an additional EOF block
      throw new Error('Only files up to 32k are supported.');
    }
    const fileKey = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt']);

    // general header:
    const generalHeader = new ArrayBuffer(8);
    const view = new DataView(generalHeader);
    view.setUint32(0, 0x75766601); // magic bytes "uvf1"
    view.setUint32(4, seedId);

    // format-specific header:
    const headerKeySeed = await crypto.subtle.importKey('raw', seed, { name: 'HKDF' }, false, ['deriveKey']);
    const headerKey = await crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-512', salt: this.metadata.kdfSalt, info: UTF8.encode(headerContext) }, headerKeySeed, { name: 'AES-GCM', length: 256 }, false, ['wrapKey']);
    const headerNonce = new Uint8Array(12);
    crypto.getRandomValues(headerNonce);
    const encryptedFileKeyAndTag = await crypto.subtle.wrapKey('raw', fileKey, headerKey, { name: 'AES-GCM', iv: headerNonce, additionalData: generalHeader });

    // complete header:
    const header = new Uint8Array([...new Uint8Array(generalHeader), ...headerNonce, ...new Uint8Array(encryptedFileKeyAndTag)]);

    // encrypt chunk 0:
    const blockNonce = new Uint8Array(12);
    crypto.getRandomValues(blockNonce);
    const blockAd = new Uint8Array([0x00, 0x00, 0x00, 0x00, ...headerNonce]); // block number 0 + header nonce
    const blockCiphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv: blockNonce, additionalData: blockAd }, fileKey, content);

    // result:
    return new Uint8Array([...header, ...blockNonce, ...new Uint8Array(blockCiphertext)]);
  }

  /** @inheritdoc */
  public async exportTemplate(apiURL: string, vault: VaultDto): Promise<Blob> {
    const rootDirId = await this.computeRootDirId();
    const rootDirHash = await this.computeRootDirIdHash(rootDirId);
    const dirFile = await this.encryptFile(rootDirId, this.metadata.initialSeedId, 'dirHeader');
    const zip = new JSZip();
    zip.file('vault.uvf', this.createMetadataFile(apiURL, vault));
    const rootDir = zip.folder('d')?.folder(rootDirHash.substring(0, 2))?.folder(rootDirHash.substring(2));
    rootDir?.file('dir.uvf', dirFile);
    return zip.generateAsync({ type: 'blob' });
  }

  /** @inheritdoc */
  public async encryptForUser(userPublicKey: CryptoKey | Uint8Array<ArrayBuffer>, isOwner?: boolean): Promise<string> {
    const payload: UvfAccessTokenPayload = {
      key: await this.memberKey.serializeKey(),
      recoveryKey: isOwner && this.recoveryKey.privateKey ? await this.recoveryKey.serializePrivateKey() : undefined
    };
    return OtherVaultMember.withPublicKey(userPublicKey).createAccessToken(payload);
  }

}

/**
 * Computes the digest of a seed, i.e. `kdf(seed, 32, "seedDigest")`.
 * @param seed the 32 byte seed
 * @param kdfSalt the vault's KDF salt
 * @returns the 32 byte digest
 * @see https://github.com/encryption-alliance/unified-vault-format/tree/develop/vault-metadata#seed-ids
 */
async function computeSeedDigest(seed: Uint8Array<ArrayBuffer>, kdfSalt: Uint8Array<ArrayBuffer>): Promise<Uint8Array<ArrayBuffer>> {
  const key = await crypto.subtle.importKey('raw', seed, { name: 'HKDF' }, false, ['deriveBits']);
  const digest = await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-512', salt: kdfSalt, info: UTF8.encode('seedDigest') }, key, 256);
  return new Uint8Array(digest);
}

/**
 * Derives the ID of a seed, which is the first four bytes of its digest.
 * @param seed the 32 byte seed
 * @param kdfSalt the vault's KDF salt
 * @returns the seed ID as a 32 bit big endian number
 */
async function computeSeedId(seed: Uint8Array<ArrayBuffer>, kdfSalt: Uint8Array<ArrayBuffer>): Promise<number> {
  const digest = await computeSeedDigest(seed, kdfSalt);
  return new DataView(digest.buffer).getUint32(0, false);
}

/**
 * Decodes a base64url-encoded 32 bit big endian number.
 * @param encoded base64url-encoded seed ID
 * @returns a 32 bit number
 * @throws Error if the input is invalid
 */
function parseSeedId(encoded: string): number {
  const bytes = base64urlnopad.decode(encoded);
  if (bytes.length != 4) {
    throw new Error('Malformed seed ID');
  }
  return new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(0, false);
}

/**
 * Encodes the seed ID as a 32 bit big endian integer and base64url-encodes it.
 * @param id numeric seed ID
 * @returns a base6url-encoded seed ID
 */
function stringifySeedId(id: number): string {
  const bytes = new Uint8Array(4);
  new DataView(bytes.buffer).setUint32(0, id, false);
  return base64urlnopad.encode(bytes);
}
