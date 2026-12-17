import { base64, base64urlnopad } from '@scure/base';
import JSZip from 'jszip';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { ref } from 'vue';
import { VaultDto } from '../../src/common/backend';
import { OtherVaultMember, UnwrapKeyError, UserKeys } from '../../src/common/crypto';
import { JWE, JWEHeader, JsonJWE, Recipient } from '../../src/common/jwe';
import { MemberKey, MetadataPayload, PinnedSeeds, RecipientDetails, RecoveryKey, UniversalVaultFormat, UnsupportedVaultFormatError, VaultMetadata, VaultRollbackError, validateProtectedHeader, validateRecipients } from '../../src/common/universalVaultFormat';
import { DB, UTF8 } from '../../src/common/util';

// example payload from the UVF specification (vault-metadata/README.md); seed IDs are the first four bytes of kdf(seed, 32, "seedDigest")
const SPEC_PAYLOAD = {
  fileFormat: 'AES-256-GCM-32k',
  nameFormat: 'AES-SIV-512-B64URL',
  seeds: {
    DU3kfQ: 'ypeBEsobvcr6wjGzmiPcTaeG7_gUfE5yuYB3ha_uSLs',
    YuRlmw: 'PiPoFgA5WUoziU9lZOGxNIu9egCI1CxKy3PurtWcAJ0',
    q8ZMqw: 'Ln0sA6lQeuJl7PW1NWiFpTOTogKdJBOUmXJloaJa78Y'
  },
  initialSeed: 'DU3kfQ',
  latestSeed: 'q8ZMqw',
  kdf: 'HKDF-SHA512',
  kdfSalt: 'NIlr89R7FhochyP4yuXZmDqCnQ0dBB3UZ2D-6oiIjr8',
  recipientDetails: {
    'com.example.vaultpassword': {
      alg: 'PBES2-HS512+A256KW'
    },
    'com.example.userkey.42': {
      alg: 'ECDH-ES+A256KW',
      jwk: { kty: 'OKP', crv: 'X25519', x: '...' }
    }
  },
  'org.example.customfield': 42
} as unknown as MetadataPayload;
const SPEC_INITIAL_SEED_ID = 0x0D4DE47D; // DU3kfQ
const SPEC_LATEST_SEED_ID = 0xABC64CAB; // q8ZMqw

// key coordinates from MDN examples:
const alicePublic: JsonWebKey = {
  kty: 'EC',
  crv: 'P-384',
  x: 'SzrRXmyI8VWFJg1dPUNbFcc9jZvjZEfH7ulKI1UkXAltd7RGWrcfFxqyGPcwu6AQ',
  y: 'hHUag3OvDzEr0uUQND4PXHQTXP5IDGdYhJhL-WLKjnGjQAw0rNGy5V29-aV-yseW'
};
const alicePrivate: JsonWebKey = {
  ...alicePublic,
  d: 'wouCtU7Nw4E8_7n5C1-xBjB4xqSb_liZhYMsy8MGgxUny6Q8NCoH9xSiviwLFfK_',
};

describe('UVF', () => {
  let alice: UserKeys;

  beforeAll(async () => {
    // prepare some test key pairs:
    const ecdhP384: EcKeyImportParams = { name: 'ECDH', namedCurve: 'P-384' };
    const ecdsaP384: EcKeyImportParams = { name: 'ECDSA', namedCurve: 'P-384' };
    const aliceEcdhPrv = crypto.subtle.importKey('jwk', alicePrivate, ecdhP384, true, ['deriveKey', 'deriveBits']);
    const aliceEcdhPub = crypto.subtle.importKey('jwk', alicePublic, ecdhP384, true, []);
    const aliceEcdsaPrv = crypto.subtle.importKey('jwk', alicePrivate, ecdsaP384, true, ['sign']);
    const aliceEcdsaPub = crypto.subtle.importKey('jwk', alicePublic, ecdsaP384, true, []);
    const aliceEcdh: CryptoKeyPair = { privateKey: await aliceEcdhPrv, publicKey: await aliceEcdhPub };
    const aliceEcdsa: CryptoKeyPair = { privateKey: await aliceEcdsaPrv, publicKey: await aliceEcdsaPub };
    alice = new TestUserKeys(aliceEcdh, aliceEcdsa);
  });

  // in-memory replacement for the browser's IndexedDB, which the test environment lacks; empty before each test
  beforeEach(() => {
    const objectStores = new Map<string, Map<IDBValidKey, unknown>>();
    vi.spyOn(DB, 'transaction').mockImplementation(async <T>(objectStore: string, _mode: IDBTransactionMode, query: (transaction: IDBTransaction) => IDBRequest<T>) => {
      const entries = objectStores.get(objectStore) ?? new Map<IDBValidKey, unknown>();
      objectStores.set(objectStore, entries);
      const store = {
        get: (key: IDBValidKey) => ({ result: entries.get(key) }),
        put: (value: unknown, key: IDBValidKey) => {
          entries.set(key, value);
          return { result: key };
        }
      };
      return query({ objectStore: () => store } as unknown as IDBTransaction).result;
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  describe('PinnedSeeds', () => {
    it('assertContainedIn() accepts digests containing all pinned ones', () => {
      const pinned = PinnedSeeds.of(['digest1', 'digest2']);

      expect(() => pinned.assertContainedIn(new Set(['digest1', 'digest2']))).to.not.throw();
      expect(() => pinned.assertContainedIn(new Set(['digest3', 'digest2', 'digest1']))).to.not.throw();
    });

    it('assertContainedIn() rejects digests lacking a pinned one', () => {
      const pinned = PinnedSeeds.of(['digest1', 'digest2']);

      expect(() => pinned.assertContainedIn(new Set(['digest1']))).to.throw(VaultRollbackError);
      expect(() => pinned.assertContainedIn(new Set(['digest1', 'digest3']))).to.throw(VaultRollbackError);
      expect(() => pinned.assertContainedIn(new Set())).to.throw(VaultRollbackError);
    });

    it('load() returns what store() pinned for the same vault only', async () => {
      await PinnedSeeds.of(['digest1', 'digest2']).store('vault1');

      const pinned = await PinnedSeeds.load('vault1');
      const pinnedForOtherVault = await PinnedSeeds.load('vault2');

      expect(pinned?.digests).to.eql(new Set(['digest1', 'digest2']));
      expect(pinnedForOtherVault).to.be.undefined;
    });
  });

  describe('MemberKey', () => {
    it('serializeKey()', async () => {
      const memberKey = await TestMemberKey.create();

      const encrypted = await memberKey.serializeKey();

      expect(encrypted).to.not.be.undefined;
    });

    it('load(userKeyPair.decryptAccessToken(...))', async () => {
      const jwe = 'eyJlbmMiOiJBMjU2R0NNIiwia2lkIjoib3JnLmNyeXB0b21hdG9yLmh1Yi51c2Vya2V5IiwiYWxnIjoiRUNESC1FUytBMjU2S1ciLCJlcGsiOnsia2V5X29wcyI6W10sImV4dCI6dHJ1ZSwia3R5IjoiRUMiLCJ4IjoicFotVXExTjNOVElRcHNpZC11UGZMaW95bVVGVFJLM1dkTXVkLWxDcGh5MjQ4bUlJelpDc3RPRzZLTGloZnBkZyIsInkiOiJzMnl6eF9Ca2QweFhIcENnTlJFOWJiQUIyQkNNTF80cWZwcFEza1N2LXhqcEROVWZZdmlxQS1xRERCYnZkNDdYIiwiY3J2IjoiUC0zODQifSwiYXB1IjoiIiwiYXB2IjoiIn0.I_rXJagNrrCa9zISf0DZJLQbIZDxEpGxCyjFbNE0iZs6yFeVayNOGQ.7rASe4SqyKJJLHZ4.l6T2N_ATytZUyh1IZTIJJDY4dXCyQVsRB19QIIPrAi0QQiS4gl4.fnOtAJhdvPFFHVi6L5Ma_R8iL3IXq1_xAq2PvdEfx0A';

      const payload = await alice.decryptAccessToken(jwe);
      const decrypted = await MemberKey.load(payload.key);

      expect(decrypted).to.not.be.undefined;
      await expect(decrypted.serializeKey()).resolves.toBe('VVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVU=');
    });
  });

  describe('VaultMetadata', () => {
    it('create()', async () => {
      const orig = await VaultMetadata.create({ enabled: true, trustThreshold: 1 });
      expect(orig).to.not.be.undefined;
      expect(orig.seeds.get(orig.initialSeedId)).to.not.be.undefined;
      expect(orig.seeds.get(orig.initialSeedId)!.length).to.eq(32);
      expect(orig.initialSeedId).to.eq(orig.latestSeedId);
      expect(orig.kdfSalt.length).to.eq(32);
      expect(orig.payload().nameShorteningThreshold).to.eq(220);
    });

    describe('createFromJson()', () => {
      let valid: MetadataPayload;
      const withField = (field: string, value: unknown) => ({ ...valid, [field]: value }) as unknown as MetadataPayload;

      beforeAll(async () => {
        valid = (await VaultMetadata.create({ enabled: true, trustThreshold: 1 })).payload();
      });

      it('accepts a valid payload', async () => {
        const parsed = await VaultMetadata.createFromJson(valid);

        expect(parsed.payload()).to.deep.eq(valid);
      });

      it('accepts the seed IDs of the spec example, including one with the most significant bit set', async () => {
        const parsed = await VaultMetadata.createFromJson(SPEC_PAYLOAD);

        expect(parsed.initialSeedId).to.eq(SPEC_INITIAL_SEED_ID);
        expect(parsed.latestSeedId).to.eq(SPEC_LATEST_SEED_ID);
        expect(parsed.payload().seeds).to.deep.eq(SPEC_PAYLOAD.seeds);
        expect(parsed.payload().latestSeed).to.eq('q8ZMqw');
      });

      it('round-trips the spec example, including the fields it does not interpret', async () => {
        const parsed = await VaultMetadata.createFromJson(SPEC_PAYLOAD);

        expect(JSON.parse(JSON.stringify(parsed.payload()))).to.eql(SPEC_PAYLOAD);
        expect(parsed.payload()['org.example.customfield']).to.eq(42);
        expect(parsed.nameShorteningThreshold).to.be.undefined;
      });

      it.each([-1, 46, 220])('accepts nameShorteningThreshold %s', async (threshold) => {
        const parsed = await VaultMetadata.createFromJson(withField('nameShorteningThreshold', threshold));

        expect(parsed.nameShorteningThreshold).to.eq(threshold);
        expect(parsed.payload().nameShorteningThreshold).to.eq(threshold);
      });

      it.each([0, 45, -2, 220.5, '220', null])('rejects nameShorteningThreshold %s', async (threshold) => {
        await expect(VaultMetadata.createFromJson(withField('nameShorteningThreshold', threshold))).rejects.toThrow(/Invalid nameShorteningThreshold/);
      });

      it('addSeed() adds a seed whose ID is derived from it and makes it the latest one', async () => {
        const parsed = await VaultMetadata.createFromJson(SPEC_PAYLOAD);

        const seedId = await parsed.addSeed();
        const reparsed = await VaultMetadata.createFromJson(parsed.payload()); // verifies all seed IDs

        expect(parsed.latestSeedId).to.eq(seedId);
        expect(parsed.initialSeedId).to.eq(SPEC_INITIAL_SEED_ID);
        expect(reparsed.seeds.size).to.eq(4);
        expect(reparsed.latestSeedId).to.eq(seedId);
      });

      it('seedDigests() yields one 32 byte digest per seed, each starting with the seed ID', async () => {
        const parsed = await VaultMetadata.createFromJson(SPEC_PAYLOAD);

        const digests = [...await parsed.seedDigests()].map(digest => base64urlnopad.decode(digest));

        expect(digests.map(digest => digest.length)).to.eql([32, 32, 32]);
        expect(digests.map(digest => base64urlnopad.encode(digest.slice(0, 4)))).to.have.members(['DU3kfQ', 'YuRlmw', 'q8ZMqw']);
      });

      it('rejects seed IDs that are not derived from their seed', async () => {
        const seed = Object.values(valid.seeds)[0];
        const payload = { ...valid, seeds: { AAAAAA: seed }, initialSeed: 'AAAAAA', latestSeed: 'AAAAAA' };

        await expect(VaultMetadata.createFromJson(payload)).rejects.toThrow('Seed ID does not match its seed: AAAAAA');
      });

      it('rejects unsupported fileFormat', async () => {
        const unsupported = VaultMetadata.createFromJson(withField('fileFormat', 'AES-256-GCM-64k'));
        const missing = VaultMetadata.createFromJson(withField('fileFormat', undefined));

        await Promise.all([ // attach all handlers at once, so that none of the rejections is reported as unhandled
          expect(unsupported).rejects.toBeInstanceOf(UnsupportedVaultFormatError),
          expect(unsupported).rejects.toThrow('Unsupported fileFormat: "AES-256-GCM-64k"'),
          expect(missing).rejects.toBeInstanceOf(UnsupportedVaultFormatError)
        ]);
      });

      it('rejects unsupported nameFormat', async () => {
        const unsupported = VaultMetadata.createFromJson(withField('nameFormat', 'AES-SIV-512-B32-CI'));
        const missing = VaultMetadata.createFromJson(withField('nameFormat', undefined));

        await Promise.all([
          expect(unsupported).rejects.toBeInstanceOf(UnsupportedVaultFormatError),
          expect(unsupported).rejects.toThrow('Unsupported nameFormat: "AES-SIV-512-B32-CI"'),
          expect(missing).rejects.toBeInstanceOf(UnsupportedVaultFormatError)
        ]);
      });

      it('rejects unsupported kdf', async () => {
        const unsupported = VaultMetadata.createFromJson(withField('kdf', 'HKDF-SHA256'));
        const missing = VaultMetadata.createFromJson(withField('kdf', undefined));

        await Promise.all([
          expect(unsupported).rejects.toBeInstanceOf(UnsupportedVaultFormatError),
          expect(unsupported).rejects.toThrow('Unsupported kdf: "HKDF-SHA256"'),
          expect(missing).rejects.toBeInstanceOf(UnsupportedVaultFormatError)
        ]);
      });

      it('rejects seeds that are not 32 bytes', async () => {
        const shortSeed = base64urlnopad.encode(new Uint8Array(16));
        const payload = { ...valid, seeds: { ...valid.seeds, 'AAAAAA': shortSeed } };

        await expect(VaultMetadata.createFromJson(payload)).rejects.toThrow('Malformed seed: AAAAAA');
      });

      it('rejects malformed seed IDs', async () => {
        const payload = { ...valid, seeds: { ...valid.seeds, 'AAAA': base64urlnopad.encode(new Uint8Array(32)) } };

        await expect(VaultMetadata.createFromJson(payload)).rejects.toThrow('Malformed seed ID');
        await expect(VaultMetadata.createFromJson(withField('latestSeed', 'AAAA'))).rejects.toThrow('Malformed seed ID');
      });

      it('rejects kdfSalt that is not 32 bytes', async () => {
        await expect(VaultMetadata.createFromJson(withField('kdfSalt', base64urlnopad.encode(new Uint8Array(16))))).rejects.toThrow('Malformed kdfSalt');
      });

      it('rejects missing initialSeed or latestSeed', async () => {
        await expect(VaultMetadata.createFromJson(withField('initialSeed', 'AAAAAA'))).rejects.toThrow('Initial seed is missing');
        await expect(VaultMetadata.createFromJson(withField('latestSeed', 'AAAAAA'))).rejects.toThrow('Latest seed is missing');
      });

      it('rejects a payload without seeds', async () => {
        await expect(VaultMetadata.createFromJson(withField('seeds', {}))).rejects.toThrow('No seeds');
        await expect(VaultMetadata.createFromJson(withField('seeds', undefined))).rejects.toThrow('No seeds');
      });

      it('rejects non-canonical base64url', async () => {
        const base64urlAlphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
        // the last character of a canonical encoding has zero padding bits, which its successor in the alphabet has not:
        const withNonZeroPaddingBits = (canonical: string) => canonical.slice(0, -1) + base64urlAlphabet[base64urlAlphabet.indexOf(canonical.at(-1)!) + 1];
        const [seedId, seed] = Object.entries(valid.seeds)[0];

        await expect(VaultMetadata.createFromJson(withField('seeds', { [seedId]: withNonZeroPaddingBits(seed) }))).rejects.toThrow(/Non-zero padding/);
        await expect(VaultMetadata.createFromJson(withField('seeds', { [seedId]: seed + '=' }))).rejects.toThrow();
        await expect(VaultMetadata.createFromJson(withField('seeds', { [withNonZeroPaddingBits(seedId)]: seed }))).rejects.toThrow(/Non-zero padding/);
        await expect(VaultMetadata.createFromJson(withField('kdfSalt', withNonZeroPaddingBits(valid.kdfSalt)))).rejects.toThrow(/Non-zero padding/);
      });

      it('rejects a payload without recipientDetails as a pre-release draft', async () => {
        const legacy = VaultMetadata.createFromJson(withField('recipientDetails', undefined));

        await Promise.all([
          expect(legacy).rejects.toBeInstanceOf(UnsupportedVaultFormatError),
          expect(legacy).rejects.toThrow(/pre-release draft/)
        ]);
      });

      it('rejects malformed recipientDetails', async () => {
        await expect(VaultMetadata.createFromJson(withField('recipientDetails', []))).rejects.toThrow('Malformed recipientDetails');
        await expect(VaultMetadata.createFromJson(withField('recipientDetails', { 'com.example.key': { jwk: {} } }))).rejects.toThrow('Malformed recipientDetails: com.example.key');
        await expect(VaultMetadata.createFromJson(withField('recipientDetails', { 'com.example.key': { alg: 'ECDH-ES+A256KW', jwk: 'x' } }))).rejects.toThrow('Malformed recipientDetails: com.example.key');
      });
    });

    describe('validateProtectedHeader()', () => {
      // the protected header of the spec example
      const specHeader: JWEHeader = JSON.parse(UTF8.decode(base64urlnopad.decode('eyJlbmMiOiJBMjU2R0NNIiwiY3R5IjoianNvbiIsImNyaXQiOlsidXZmLnNwZWMudmVyc2lvbiJdLCJ1dmYuc3BlYy52ZXJzaW9uIjoxfQ')));

      it('accepts the protected header of the spec example', () => {
        expect(() => validateProtectedHeader(specHeader)).to.not.throw();
      });

      it('ignores vendor-specific parameters', () => {
        expect(() => validateProtectedHeader({ ...specHeader, 'com.example.customparam': 42 })).to.not.throw();
      });

      it('rejects another spec version as unsupported vault format', () => {
        expect(() => validateProtectedHeader({ ...specHeader, 'uvf.spec.version': 2 })).to.throw(UnsupportedVaultFormatError, 'Unsupported UVF spec version: 2');
      });

      it.each<[string, JWEHeader, RegExp]>([
        ['a missing crit', { ...specHeader, crit: undefined }, /Unsupported critical header parameters/],
        ['a further critical parameter', { ...specHeader, crit: ['uvf.spec.version', 'com.example.customparam'], 'com.example.customparam': 42 }, /Unsupported critical header parameters/],
        ['another content encryption algorithm', { ...specHeader, enc: 'A128GCM' }, /Unsupported enc: "A128GCM"/],
        ['a missing content type', { ...specHeader, cty: undefined }, /Unsupported cty/],
        ['compression', { ...specHeader, zip: 'DEF' }, /Compression is not allowed/],
        ['alg in the protected header', { ...specHeader, alg: 'A256KW' }, /alg and kid must be per-recipient header parameters/],
        ['kid in the protected header', { ...specHeader, kid: 'org.cryptomator.hub.memberkey' }, /alg and kid must be per-recipient header parameters/]
      ])('rejects %s', (_, header, expectedError) => {
        expect(() => validateProtectedHeader(header)).to.throw(expectedError);
      });
    });

    describe('validateRecipients()', () => {
      const memberHeader: JWEHeader = { kid: 'org.cryptomator.hub.memberkey', alg: 'A256KW' };
      const recoveryHeader: JWEHeader = { kid: 'org.cryptomator.recoverykey', alg: 'ECDH-ES+A256KW', epk: alicePublic };
      const memberDetails: RecipientDetails = { alg: 'A256KW' };
      const recoveryDetails: RecipientDetails = { alg: 'ECDH-ES+A256KW', jwk: alicePublic };
      const details = (member: RecipientDetails = memberDetails, recovery: RecipientDetails = recoveryDetails) => ({ 'org.cryptomator.hub.memberkey': member, 'org.cryptomator.recoverykey': recovery });

      it('accepts headers matching the committed recipient details', () => {
        expect(() => validateRecipients([memberHeader, recoveryHeader], details())).to.not.throw();
      });

      it.each<[string, JWEHeader[], Record<string, RecipientDetails>, RegExp]>([
        ['recipient without kid', [memberHeader, { alg: 'ECDH-ES+A256KW' }], details(), /without kid or duplicate kid/],
        ['duplicate kid', [memberHeader, { ...recoveryHeader, kid: 'org.cryptomator.hub.memberkey' }], details(), /without kid or duplicate kid/],
        ['recipient without committed details', [memberHeader, { ...recoveryHeader, kid: 'com.example.other' }], details(), /com\.example\.other has no recipientDetails entry/],
        ['kid inherited from Object.prototype', [memberHeader, { ...recoveryHeader, kid: 'toString' }], details(), /toString has no recipientDetails entry/],
        ['alg downgrade in the header', [memberHeader, { ...recoveryHeader, alg: 'ECDH-ES' }], details(), /alg differs from recipientDetails/],
        ['added recipient', [memberHeader, recoveryHeader, { kid: 'com.example.extra', alg: 'A256KW' }], details(), /com\.example\.extra has no recipientDetails entry/],
        ['committed details without recipient', [memberHeader, recoveryHeader], { ...details(), 'com.example.other': { alg: 'A256KW' } }, /recipients and recipientDetails disagree/],
        ['removed recipient', [memberHeader], details(), /recipients and recipientDetails disagree/],
        ['jwk for a symmetric recipient', [memberHeader, recoveryHeader], details({ alg: 'A256KW', jwk: alicePublic }), /jwk must be present exactly for public key algorithms/],
        ['no jwk for a public key recipient', [memberHeader, recoveryHeader], details(memberDetails, { alg: 'ECDH-ES+A256KW' }), /jwk must be present exactly for public key algorithms/],
        ['jwk committed to another alg', [memberHeader, recoveryHeader], details(memberDetails, { alg: 'ECDH-ES+A256KW', jwk: { ...alicePublic, alg: 'ECDH-ES' } }), /jwk alg differs from recipientDetails alg/],
        ['unsupported alg of a known recipient', [{ ...memberHeader, alg: 'PBES2-HS512+A256KW' }, recoveryHeader], details({ alg: 'PBES2-HS512+A256KW' }), /org\.cryptomator\.hub\.memberkey: unsupported alg/],
        ['unknown recipient', [{ kid: 'com.example.other', alg: 'A256KW' }, recoveryHeader], { 'com.example.other': memberDetails, 'org.cryptomator.recoverykey': recoveryDetails }, /Unsupported recipient com\.example\.other/],
        ['member key as the only recipient', [memberHeader], { 'org.cryptomator.hub.memberkey': memberDetails }, /Expected a member key and a recovery key recipient/]
      ])('rejects %s', (_, headers, recipientDetails, expectedError) => {
        expect(() => validateRecipients(headers, recipientDetails)).to.throw(expectedError);
      });
    });

    describe('instance methods', () => {
      let original: VaultMetadata;

      beforeEach(async () => {
        // prepare some test metadata:
        original = await VaultMetadata.create({ enabled: true, trustThreshold: 1 });
      });

      it('decrypt(encrypt(orig)) == orig', async () => {
        const dto: VaultDto = { id: '123', name: 'test', archived: false, creationTime: new Date(), requiredEmergencyKeyShares: 0, emergencyKeyShares: {}, format: 'UVF' };
        const vaultMemberKey = await MemberKey.create();
        const recoveryKey = await RecoveryKey.create();

        const uvfFile: string = await original.encrypt('https://example.com/api/', dto, vaultMemberKey, recoveryKey);
        expect(uvfFile).to.not.be.undefined;
        const json = JSON.parse(uvfFile);
        expect(json).to.have.property('protected');
        expect(json).to.have.property('recipients');
        expect(json).to.have.property('iv');
        expect(json).to.have.property('ciphertext');
        expect(json).to.have.property('tag');

        const decrypted: VaultMetadata = await VaultMetadata.decryptWithMemberKey(uvfFile, vaultMemberKey);
        expect(decrypted.seeds).to.deep.eq(original.seeds);
        expect(decrypted.initialSeedId).to.eq(original.initialSeedId);
        expect(decrypted.latestSeedId).to.eq(original.latestSeedId);
        expect(decrypted.automaticAccessGrant).to.deep.eq(original.automaticAccessGrant);
        expect(decrypted.recipientDetails).to.deep.eq({
          'org.cryptomator.hub.memberkey': { alg: 'A256KW' },
          'org.cryptomator.recoverykey': { alg: 'ECDH-ES+A256KW', jwk: await recoveryKey.publicJwk() }
        });
        expect(Object.keys(decrypted.recipientDetails['org.cryptomator.recoverykey'].jwk!)).to.have.members(['kty', 'crv', 'x', 'y']); // in particular no private key material
        expect(decrypted.payload().fileFormat).to.eq('AES-256-GCM-32k');
        expect(decrypted.payload().nameFormat).to.eq('AES-SIV-512-B64URL');
        expect(decrypted.payload().kdf).to.eq('HKDF-SHA512');
      });

      it('encrypt() carries over what it does not interpret', async () => {
        const dto: VaultDto = { id: '123', name: 'test', archived: false, creationTime: new Date(), requiredEmergencyKeyShares: 0, emergencyKeyShares: {}, format: 'UVF' };
        const memberKey = await MemberKey.create();
        const recoveryKey = await RecoveryKey.create();
        const recipients = [Recipient.a256kw('org.cryptomator.hub.memberkey', memberKey.key), Recipient.ecdhEs('org.cryptomator.recoverykey', recoveryKey.publicKey)] as const;
        // a file as another application might have written it:
        const foreignPayload = {
          ...SPEC_PAYLOAD,
          nameShorteningThreshold: 100,
          recipientDetails: {
            'org.cryptomator.hub.memberkey': { alg: 'A256KW', 'com.example.note': 'vendor-specific member' },
            'org.cryptomator.recoverykey': { alg: 'ECDH-ES+A256KW', jwk: await recoveryKey.publicJwk() }
          }
        };
        const foreignHeader: JWEHeader = { cty: 'json', crit: ['uvf.spec.version'], 'uvf.spec.version': 1, 'com.example.customparam': 42, 'org.cryptomator.hub.canonical': 'https://old.example.com/api/vaults/123/uvf/vault.uvf' };
        const foreignFile = JSON.stringify(await JWE.build(foreignPayload, foreignHeader).withRecipients(...recipients).toJson());
        const metadata = await VaultMetadata.decryptWithMemberKey(foreignFile, memberKey);

        const rewritten = await metadata.encrypt('https://example.com/api', dto, memberKey, recoveryKey);

        expect(JSON.parse(UTF8.decode(base64urlnopad.decode((JSON.parse(rewritten) as JsonJWE).protected)))).to.eql({
          'com.example.customparam': 42,
          cty: 'json',
          crit: ['uvf.spec.version'],
          'uvf.spec.version': 1,
          'org.cryptomator.hub.canonical': 'https://example.com/api/vaults/123/uvf/vault.uvf',
          enc: 'A256GCM'
        });
        const reread = await VaultMetadata.decryptWithMemberKey(rewritten, memberKey);
        expect(JSON.parse(JSON.stringify(reread.payload()))).to.eql(foreignPayload);
      });
    });
  });

  describe('RecoveryKey', () => {
    it('create()', async () => {
      const recoveryKey = await RecoveryKey.create();
      expect(recoveryKey).to.not.be.undefined;
    });

    it('recover() succeeds for valid recovery key', async () => {
      const serialized = `cult hold all away buck do law relaxed other stimulus all bank fit indulge dad any ear grey cult golf
      all baby dig war linear tour sleep humanity threat question neglect stance radar bank coup misery painter tragedy buddy
      compare winter national approval budget deep screen outdoor audience tear stream cure type ugly chamber supporter franchise
      accept sexy ad imply being drug doctor regime where thick dam training grass chamber domestic dictator educate sigh music spoken
      connected measure voice lemon pig comprise disturb appear greatly satisfied heat news curiosity top impress nor method reflect
      lesson recommend dual revenge thorough bus count broadband living riot prejudice target blonde excess company thereby tribe
      respond horror mere way proud shopping wise liver mortgage plastic gentleman eighteen terms worry melt`;

      const recoveryKey = await RecoveryKey.recover(serialized);

      await Promise.all([
        expect(recoveryKey.publicJwk()).resolves.toEqual(alicePublic),
        expect(recoveryKey.serializePrivateKey()).resolves.toBe('MIG2AgEAMBAGByqGSM49AgEGBSuBBAAiBIGeMIGbAgEBBDDCi4K1Ts3DgTz/ufkLX7EGMHjGpJv+WJmFgyzLwwaDFSfLpDw0Kgf3FKK+LAsV8r+hZANiAARLOtFebIjxVYUmDV09Q1sVxz2Nm+NkR8fu6UojVSRcCW13tEZatx8XGrIY9zC7oBCEdRqDc68PMSvS5RA0Pg9cdBNc/kgMZ1iEmEv5YsqOcaNADDSs0bLlXb35pX7Kx5Y=')
      ]);
    });

    it('recover() fails for invalid recovery key', async () => {
      const notInDict = RecoveryKey.recover('hallo bonjour');
      const invalidPadding = RecoveryKey.recover('cult hold all away buck do law relaxed other stimulus');
      const invalidCrc = RecoveryKey.recover(`wrong hold all away buck do law relaxed other stimulus all bank fit indulge dad any ear grey cult golf
      all baby dig war linear tour sleep humanity threat question neglect stance radar bank coup misery painter tragedy buddy
      compare winter national approval budget deep screen outdoor audience tear stream cure type ugly chamber supporter franchise
      accept sexy ad imply being drug doctor regime where thick dam training grass chamber domestic dictator educate sigh music spoken
      connected measure voice lemon pig comprise disturb appear greatly satisfied heat news curiosity top impress nor method reflect
      lesson recommend dual revenge thorough bus count broadband living riot prejudice target blonde excess company thereby tribe
      respond horror mere way proud shopping wise liver mortgage plastic gentleman eighteen terms worry melt`);

      await Promise.all([
        expect(notInDict).rejects.toThrow(/Word not in dictionary/),
        expect(invalidPadding).rejects.toThrow(/Invalid padding/),
        expect(invalidCrc).rejects.toThrow(/Invalid recovery key checksum/),
      ]);
    });

    describe('instance methods', () => {
      let recoveryKey: RecoveryKey;

      beforeEach(async () => {
        // prepare some test key pairs:
        const alicePrv = await crypto.subtle.importKey('jwk', alicePrivate, RecoveryKey.KEY_DESIGNATION, true, RecoveryKey.KEY_USAGES);
        const alicePub = await crypto.subtle.importKey('jwk', alicePublic, RecoveryKey.KEY_DESIGNATION, true, []);
        recoveryKey = new TestRecoveryKey(alicePub, alicePrv);
      });

      it('verifyKeyPair() accepts a private key belonging to the public key', async () => {
        await expect(recoveryKey.verifyKeyPair()).resolves.toBeUndefined();
      });

      it('verifyKeyPair() rejects a private key belonging to another public key', async () => {
        const other = await RecoveryKey.create();
        const mixed = new TestRecoveryKey(other.publicKey, recoveryKey.privateKey);

        await expect(mixed.verifyKeyPair()).rejects.toThrow(/Recovery key pair mismatch/);
      });

      it('verifyKeyPair() rejects a missing private key', async () => {
        const publicOnly = new TestRecoveryKey(recoveryKey.publicKey);

        await expect(publicOnly.verifyKeyPair()).rejects.toThrow('Private key not available');
      });

      it('serializePrivateKey()', async () => {
        const serialized = await recoveryKey.serializePrivateKey();
        expect(serialized).to.eq('MIG2AgEAMBAGByqGSM49AgEGBSuBBAAiBIGeMIGbAgEBBDDCi4K1Ts3DgTz/ufkLX7EGMHjGpJv+WJmFgyzLwwaDFSfLpDw0Kgf3FKK+LAsV8r+hZANiAARLOtFebIjxVYUmDV09Q1sVxz2Nm+NkR8fu6UojVSRcCW13tEZatx8XGrIY9zC7oBCEdRqDc68PMSvS5RA0Pg9cdBNc/kgMZ1iEmEv5YsqOcaNADDSs0bLlXb35pX7Kx5Y=');
      });

      it('publicJwk() consists of nothing but key type, curve and coordinates', async () => {
        const jwk = await recoveryKey.publicJwk();
        expect(jwk).to.eql(alicePublic);
      });

      it('createRecoveryKey()', async () => {
        const result = await recoveryKey.createRecoveryKey();
        expect(result).to.eq('cult hold all away buck do law relaxed other stimulus all bank fit indulge dad any ear grey cult golf all baby dig war linear tour sleep humanity threat question neglect stance radar bank coup misery painter tragedy buddy compare winter national approval budget deep screen outdoor audience tear stream cure type ugly chamber supporter franchise accept sexy ad imply being drug doctor regime where thick dam training grass chamber domestic dictator educate sigh music spoken connected measure voice lemon pig comprise disturb appear greatly satisfied heat news curiosity top impress nor method reflect lesson recommend dual revenge thorough bus count broadband living riot prejudice target blonde excess company thereby tribe respond horror mere way proud shopping wise liver mortgage plastic gentleman eighteen terms worry melt');
      });
    });
  });

  describe('UniversalVaultFormat', () => {
    const dto: VaultDto = { id: '123', name: 'test', archived: false, creationTime: new Date(), requiredEmergencyKeyShares: 0, emergencyKeyShares: {}, format: 'UVF' };
    let uvf: UniversalVaultFormat; // the spec example vault with a random member key and recovery key
    let vaultUvfFileContents: string;

    beforeAll(async () => {
      const metadata = await VaultMetadata.createFromJson(SPEC_PAYLOAD);
      uvf = await UniversalVaultFormat.forTesting(metadata);
      vaultUvfFileContents = await uvf.createMetadataFile('https://example.com/api/', dto);
    });

    it('create()', async () => {
      const uvf = await UniversalVaultFormat.create({ enabled: true, trustThreshold: 1 });
      expect(uvf).to.not.be.undefined;
      expect(uvf.metadata).to.not.be.undefined;
      expect(uvf.memberKey).to.not.be.undefined;
      expect(uvf.recoveryKey).to.not.be.undefined;
    });

    it('works when held in a Vue ref, i.e. accessed through a reactive proxy', async () => {
      const uvfRef = ref(await UniversalVaultFormat.create({ enabled: true, trustThreshold: 1 }));

      await uvfRef.value.metadata.addSeed();
      const uvfFile = await uvfRef.value.createMetadataFile('https://example.com/api/', dto);
      await uvfRef.value.pinSeeds('reactive');

      const reread = await VaultMetadata.decryptWithMemberKey(uvfFile, uvfRef.value.memberKey);
      expect(reread.latestSeedId).to.eq(uvfRef.value.metadata.latestSeedId);
    });

    it('decrypt()', async () => {
      const vault: VaultDto = { ...dto, uvfMetadataFile: vaultUvfFileContents };
      const accessToken = await uvf.encryptForUser(alice.ecdhKeyPair.publicKey);

      const decrypted = await UniversalVaultFormat.decrypt(vault, accessToken, alice);

      expect(decrypted.metadata.initialSeedId).to.eq(SPEC_INITIAL_SEED_ID);
      expect(decrypted.metadata.latestSeedId).to.eq(SPEC_LATEST_SEED_ID);
      expect(base64urlnopad.encode(decrypted.metadata.kdfSalt)).to.eq('NIlr89R7FhochyP4yuXZmDqCnQ0dBB3UZ2D-6oiIjr8');
      expect(base64urlnopad.encode(decrypted.metadata.initialSeed)).to.eq('ypeBEsobvcr6wjGzmiPcTaeG7_gUfE5yuYB3ha_uSLs');
      expect(base64urlnopad.encode(decrypted.metadata.latestSeed)).to.eq('Ln0sA6lQeuJl7PW1NWiFpTOTogKdJBOUmXJloaJa78Y');
      await expect(decrypted.memberKey.serializeKey()).resolves.toBe(await uvf.memberKey.serializeKey());
      await expect(decrypted.recoveryKey.publicJwk()).resolves.toEqual(await uvf.recoveryKey.publicJwk());
      expect(decrypted.recoveryKey.privateKey).to.be.undefined;
    });

    it('decrypt() as owner yields the complete recovery key pair', async () => {
      const vault: VaultDto = { ...dto, uvfMetadataFile: vaultUvfFileContents };
      const accessToken = await uvf.encryptForUser(alice.ecdhKeyPair.publicKey, true);

      const decrypted = await UniversalVaultFormat.decrypt(vault, accessToken, alice);

      await expect(decrypted.recoveryKey.createRecoveryKey()).resolves.toBe(await uvf.recoveryKey.createRecoveryKey());
    });

    it('decrypt() as owner rejects a recovery key that is not the one of the vault', async () => {
      const vault: VaultDto = { ...dto, uvfMetadataFile: vaultUvfFileContents };
      const otherRecoveryKey = await RecoveryKey.create();
      const accessToken = await OtherVaultMember.withPublicKey(alice.ecdhKeyPair.publicKey).createAccessToken({ key: await uvf.memberKey.serializeKey(), recoveryKey: await otherRecoveryKey.serializePrivateKey() });

      await expect(UniversalVaultFormat.decrypt(vault, accessToken, alice)).rejects.toThrow(/Recovery key pair mismatch/);
    });

    it('recover() keeps all seeds and adds a new latest one', async () => {
      const recoveryKey = await uvf.recoveryKey.createRecoveryKey();
      const oldSeeds = new Map(uvf.metadata.seeds);

      const recovered = await UniversalVaultFormat.recover(vaultUvfFileContents, recoveryKey);

      expect(recovered.metadata.seeds.size).to.eq(oldSeeds.size + 1);
      for (const [seedId, seed] of oldSeeds) {
        expect(recovered.metadata.seeds.get(seedId)).to.eql(seed);
      }
      expect(oldSeeds.has(recovered.metadata.latestSeedId)).to.be.false;
      expect(recovered.metadata.initialSeedId).to.eq(SPEC_INITIAL_SEED_ID);
      expect(base64urlnopad.encode(recovered.metadata.kdfSalt)).to.eq('NIlr89R7FhochyP4yuXZmDqCnQ0dBB3UZ2D-6oiIjr8');
      await expect(recovered.memberKey.serializeKey()).resolves.not.toBe(await uvf.memberKey.serializeKey());
      expect(recovered.recoveryKey.privateKey).to.not.be.undefined;
    });

    it('recover() fails for a well-formed recovery key of another vault', async () => {
      const otherRecoveryKey = await (await RecoveryKey.create()).createRecoveryKey();

      await expect(UniversalVaultFormat.recover(vaultUvfFileContents, otherRecoveryKey)).rejects.toBeInstanceOf(UnwrapKeyError);
    });

    it('recover() rejects a file committing to another recovery public key than the one it is encrypted for', async () => {
      const otherRecoveryKey = await RecoveryKey.create();
      const payload = {
        ...SPEC_PAYLOAD,
        recipientDetails: {
          'org.cryptomator.hub.memberkey': { alg: 'A256KW' },
          'org.cryptomator.recoverykey': { alg: 'ECDH-ES+A256KW', jwk: await otherRecoveryKey.publicJwk() }
        }
      };
      const protectedHeader: JWEHeader = { cty: 'json', crit: ['uvf.spec.version'], 'uvf.spec.version': 1 };
      const recipients = [Recipient.a256kw('org.cryptomator.hub.memberkey', uvf.memberKey.key), Recipient.ecdhEs('org.cryptomator.recoverykey', uvf.recoveryKey.publicKey)] as const;
      const uvfFile = JSON.stringify(await JWE.build(payload, protectedHeader).withRecipients(...recipients).toJson());
      const recoveryKey = await uvf.recoveryKey.createRecoveryKey();

      await expect(UniversalVaultFormat.recover(uvfFile, recoveryKey)).rejects.toThrow(/Recovery key pair mismatch/);
    });

    it('a recovered vault is encrypted anew for its new member key', async () => {
      const recovered = await UniversalVaultFormat.recover(vaultUvfFileContents, await uvf.recoveryKey.createRecoveryKey());

      const uvfFile = await recovered.createMetadataFile('https://example.com/api/', dto);

      expect(uvfFile).to.not.eq(vaultUvfFileContents);
      const reread = await VaultMetadata.decryptWithMemberKey(uvfFile, recovered.memberKey);
      expect(reread.seeds).to.eql(recovered.metadata.seeds);
      expect(reread.latestSeedId).to.eq(recovered.metadata.latestSeedId);
      expect(reread.payload()['org.example.customfield']).to.eq(42);
      await expect(VaultMetadata.decryptWithMemberKey(uvfFile, uvf.memberKey)).rejects.toBeInstanceOf(UnwrapKeyError);
    });

    describe('seed pinning', () => {
      let vault: VaultDto;
      let accessToken: string;
      let recoveryKey: string;
      let seedDigests: string[];

      beforeAll(async () => {
        vault = { ...dto, uvfMetadataFile: vaultUvfFileContents };
        accessToken = await uvf.encryptForUser(alice.ecdhKeyPair.publicKey);
        recoveryKey = await uvf.recoveryKey.createRecoveryKey();
        seedDigests = [...await uvf.metadata.seedDigests()];
      });

      it('decrypt() pins the seeds of a vault seen for the first time', async () => {
        await UniversalVaultFormat.decrypt(vault, accessToken, alice);

        expect((await PinnedSeeds.load(vault.id))?.digests).to.eql(new Set(seedDigests));
      });

      it('decrypt() accepts metadata containing more seeds than pinned and pins the new ones', async () => {
        await PinnedSeeds.of(seedDigests.slice(0, 1)).store(vault.id); // as if this browser had only seen the vault before its keys were rotated

        await UniversalVaultFormat.decrypt(vault, accessToken, alice);

        expect((await PinnedSeeds.load(vault.id))?.digests).to.eql(new Set(seedDigests));
      });

      it('decrypt() rejects metadata lacking a pinned seed and leaves the pins untouched', async () => {
        const pinned = [...seedDigests, 'digestOfSeedMissingInThisVersion']; // as if this browser had seen a newer version of the metadata
        await PinnedSeeds.of(pinned).store(vault.id);

        await expect(UniversalVaultFormat.decrypt(vault, accessToken, alice)).rejects.toBeInstanceOf(VaultRollbackError);

        expect((await PinnedSeeds.load(vault.id))?.digests).to.eql(new Set(pinned));
      });

      it('decrypt() checks the pins of the given vault only', async () => {
        await PinnedSeeds.of(['digestOfSeedOfAnotherVault']).store('456');

        await expect(UniversalVaultFormat.decrypt(vault, accessToken, alice)).resolves.toBeDefined();
      });

      it('recoverVault() pins nothing, as its new seed is only pinned once stored by pinSeeds()', async () => {
        await PinnedSeeds.of(seedDigests).store(vault.id);

        const recovered = await UniversalVaultFormat.recoverVault({ ...dto, uvfMetadataFile: vaultUvfFileContents }, recoveryKey);

        expect((await PinnedSeeds.load(vault.id))?.digests).to.eql(new Set(seedDigests));
        await recovered.pinSeeds(vault.id);
        expect((await PinnedSeeds.load(vault.id))?.digests).to.eql(await recovered.metadata.seedDigests());
        expect((await recovered.metadata.seedDigests()).size).to.eq(seedDigests.length + 1);
      });

      it('recoverVault() rejects metadata lacking a pinned seed, whereas recover() does not consult the pins', async () => {
        await PinnedSeeds.of([...seedDigests, 'digestOfSeedMissingInThisVersion']).store(vault.id);

        await expect(UniversalVaultFormat.recoverVault({ ...dto, uvfMetadataFile: vaultUvfFileContents }, recoveryKey)).rejects.toBeInstanceOf(VaultRollbackError);
        await expect(UniversalVaultFormat.recover(vaultUvfFileContents, recoveryKey)).resolves.toBeDefined();
      });

      it('pinSeeds() pins the seeds of a newly created vault', async () => {
        const created = await UniversalVaultFormat.create({ enabled: false, trustThreshold: 1 });

        await created.pinSeeds('789');

        expect((await PinnedSeeds.load('789'))?.digests).to.eql(await created.metadata.seedDigests());
      });
    });

    it('a decrypted vault returns and exports the validated vault.uvf file verbatim', async () => {
      const vault: VaultDto = { ...dto, uvfMetadataFile: vaultUvfFileContents };
      const decrypted = await UniversalVaultFormat.decrypt(vault, await uvf.encryptForUser(alice.ecdhKeyPair.publicKey), alice);

      const uvfFile = await decrypted.createMetadataFile('https://other.example.com/api/', dto);
      const template = await JSZip.loadAsync(await (await decrypted.exportTemplate('https://other.example.com/api/', dto)).arrayBuffer());

      expect(uvfFile).to.eq(vaultUvfFileContents);
      await expect(template.file('vault.uvf')!.async('string')).resolves.toBe(vaultUvfFileContents);
      expect(template.file('d/RZ/K7ZH7KBXULNEKBMGX3CU42PGUIAIX4/dir.uvf')).to.not.be.null;
    });

    it('createMetadataFile() encrypts once and only anew after the metadata changed', async () => {
      const created = await UniversalVaultFormat.create({ enabled: false, trustThreshold: 1 });

      const first = await created.createMetadataFile('https://example.com/api/', dto);
      const second = await created.createMetadataFile('https://example.com/api/', dto);
      created.metadata.automaticAccessGrant = { enabled: true, trustThreshold: 2 };
      const afterChange = await created.createMetadataFile('https://example.com/api/', dto);

      expect(second).to.eq(first);
      expect(afterChange).to.not.eq(first);
      expect((await VaultMetadata.decryptWithMemberKey(afterChange, created.memberKey)).automaticAccessGrant).to.eql({ enabled: true, trustThreshold: 2 });
    });

    it('decrypting rejects a file with an invalid protected header before using any key', async () => {
      const jwe = JSON.parse(vaultUvfFileContents) as JsonJWE;
      const header = JSON.parse(UTF8.decode(base64urlnopad.decode(jwe.protected)));
      jwe.protected = base64urlnopad.encode(UTF8.encode(JSON.stringify({ ...header, zip: 'DEF' })));

      await expect(VaultMetadata.decryptWithMemberKey(JSON.stringify(jwe), uvf.memberKey)).rejects.toThrow('Compression is not allowed');
    });

    describe('tampered recipient headers', () => {
      // modifies the (unprotected, thus unauthenticated) recipients of the vault.uvf file
      const tampered = (modification: (recipients: JsonJWE['recipients']) => void) => {
        const jwe = JSON.parse(vaultUvfFileContents) as JsonJWE;
        modification(jwe.recipients);
        return JSON.stringify(jwe);
      };

      it.each<[string, (recipients: JsonJWE['recipients']) => void, RegExp]>([
        ['a renamed recipient', r => r[1].header.kid = 'com.example.other', /com\.example\.other has no recipientDetails entry/],
        ['an alg downgrade of another recipient', r => r[1].header.alg = 'ECDH-ES', /alg differs from recipientDetails/],
        ['an added recipient', r => r.push({ ...r[0], header: { ...r[0].header, kid: 'com.example.extra' } }), /com\.example\.extra has no recipientDetails entry/],
        ['a removed recipient', r => r.pop(), /recipients and recipientDetails disagree/]
      ])('decrypting with the member key rejects %s', async (_, modification, expectedError) => {
        const uvfFile = tampered(modification);

        await expect(VaultMetadata.decryptWithMemberKey(uvfFile, uvf.memberKey)).rejects.toThrow(expectedError);
      });
    });

    describe('instance methods', () => {
      it('encryptForUser() creates an access token', async () => {
        const token = await uvf.encryptForUser(alice.ecdhKeyPair.publicKey);
        expect(token).to.not.be.undefined;
      });

      it('create recovery key', async () => {
        const recoveryKey = await uvf.recoveryKey.createRecoveryKey();
        expect(recoveryKey).to.match(/^cult hold.+$/);
      });

      it('createMetadataFile() creates a vault.uvf file', async () => {
        const jwe = JSON.parse(vaultUvfFileContents) as JsonJWE;
        expect(JSON.parse(UTF8.decode(base64urlnopad.decode(jwe.protected)))).to.eql({
          cty: 'json',
          crit: ['uvf.spec.version'],
          'uvf.spec.version': 1,
          'org.cryptomator.hub.canonical': 'https://example.com/api/vaults/123/uvf/vault.uvf',
          enc: 'A256GCM'
        });
        expect(jwe.recipients).to.have.lengthOf(2);
        expect(jwe.recipients.map(r => r.header.kid)).to.eql(['org.cryptomator.hub.memberkey', 'org.cryptomator.recoverykey']);
        expect(jwe.iv).to.not.be.empty;
        expect(jwe.ciphertext).to.not.be.empty;
        expect(jwe.tag).to.not.be.empty;
      });

      it('computeRootDirId() deterministically creates a dir ID', async () => {
        const dirId = await uvf.computeRootDirId();
        expect(dirId).to.have.a.lengthOf(32);
        expect(base64.encode(dirId)).to.eq('5WEGzwKkAHPwVSjT2Brr3P3zLz7oMiNpMn/qBvht7eM=');
      });

      it('computeRootDirIdHash() creates a truncated hmac', async () => {
        const rootDirId = base64.decode('5WEGzwKkAHPwVSjT2Brr3P3zLz7oMiNpMn/qBvht7eM=') as Uint8Array<ArrayBuffer>;
        const hash = await uvf.computeRootDirIdHash(rootDirId);
        expect(hash).to.have.a.lengthOf(32);
        expect(hash).to.eq('RZK7ZH7KBXULNEKBMGX3CU42PGUIAIX4');
      });

      it('encryptFile() binds the header to the seed and the node type', async () => {
        const rootDirId = base64.decode('5WEGzwKkAHPwVSjT2Brr3P3zLz7oMiNpMn/qBvht7eM=') as Uint8Array<ArrayBuffer>;
        // decrypts the file key from the header, using a header key derived for the given node type:
        const decryptFileKey = async (file: Uint8Array, headerContext: string) => {
          const seed = await crypto.subtle.importKey('raw', uvf.metadata.initialSeed, { name: 'HKDF' }, false, ['deriveKey']);
          const headerKey = await crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-512', salt: uvf.metadata.kdfSalt, info: UTF8.encode(headerContext) }, seed, { name: 'AES-GCM', length: 256 }, false, ['decrypt']);
          return crypto.subtle.decrypt({ name: 'AES-GCM', iv: file.slice(8, 20), additionalData: file.slice(0, 8) }, headerKey, file.slice(20, 68));
        };

        const fileContent = await uvf.encryptFile(rootDirId, uvf.metadata.initialSeedId, 'dirHeader');

        expect(fileContent).to.have.a.lengthOf(128);
        expect(fileContent.slice(0, 4)).to.eql(new Uint8Array([0x75, 0x76, 0x66, 0x01])); // magic bytes
        expect(new DataView(fileContent.buffer, fileContent.byteOffset).getUint32(4, false)).to.eq(SPEC_INITIAL_SEED_ID);
        await Promise.all([
          expect(decryptFileKey(fileContent, 'dirHeader')).resolves.toHaveProperty('byteLength', 32),
          expect(decryptFileKey(fileContent, 'fileHeader')).rejects.toThrow()
        ]);
      });
    });
  });
});

// #region Mocks

class TestMemberKey extends MemberKey {

  private constructor(key: CryptoKey) {
    super(key);
  }

  static async create() {
    const raw = new Uint8Array(32);
    raw.fill(0x55);
    const key = await crypto.subtle.importKey('raw', raw, MemberKey.KEY_DESIGNATION, true, MemberKey.KEY_USAGE);
    return new TestMemberKey(key);
  }

}

class TestUserKeys extends UserKeys {

  public constructor(ecdhKeyPair: CryptoKeyPair, ecdsaKeyPair: CryptoKeyPair) {
    super(ecdhKeyPair, ecdsaKeyPair);
  }

}

class TestRecoveryKey extends RecoveryKey {

  public constructor(readonly publicKey: CryptoKey, readonly privateKey?: CryptoKey) {
    super(publicKey, privateKey);
  }

}

// #endregion
