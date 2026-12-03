import { AxiosError, AxiosResponse } from 'axios';
import { afterEach, describe, expect, it, vi } from 'vitest';
import backend, { asError, axiosAuth, ConflictError, ForbiddenError, LicenseUserInfoDto, NotFoundError, PaymentRequiredError } from '../../src/common/backend';

vi.mock('../../src/common/auth', () => ({ default: Promise.resolve({}) }));
vi.mock('../../src/common/config', () => ({ default: {}, backendBaseURL: '/api/' }));

function axiosError(data: unknown, status = 500): AxiosError {
  const response = { data: data, status } as AxiosResponse;
  return new AxiosError(`Request failed with status code ${status}`, AxiosError.ERR_BAD_RESPONSE, undefined, undefined, response);
}

describe('EmergencyAccessService', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  describe('completePermissionChange()', () => {
    it('sends the approval, the access tokens by user and the digest of the previous vault.uvf', async () => {
      const post = vi.spyOn(axiosAuth, 'post').mockResolvedValue({ data: undefined });

      await backend.emergencyAccess.completePermissionChange('process1', 'signed.process.info', [{ userId: 'user1', token: 'jwe1' }, { userId: 'user2', token: 'jwe2' }], { previousUvfMetadataFile: 'abc', uvfMetadataFile: 'new' });

      expect(post).toHaveBeenCalledExactlyOnceWith('/emergency-access/process1/complete-permission-change', {
        signedProcessInfo: 'signed.process.info',
        accessTokens: { user1: 'jwe1', user2: 'jwe2' },
        uvfMetadata: { previousUvfMetadataFileDigest: 'ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0', uvfMetadataFile: 'new' } // SHA-256 test vector for "abc"
      });
    });

    it('sends no UVF metadata for a vault without a vault.uvf', async () => {
      const post = vi.spyOn(axiosAuth, 'post').mockResolvedValue({ data: undefined });

      await backend.emergencyAccess.completePermissionChange('process1', 'signed.process.info', []);

      expect(post).toHaveBeenCalledExactlyOnceWith('/emergency-access/process1/complete-permission-change', { signedProcessInfo: 'signed.process.info', accessTokens: {}, uvfMetadata: undefined });
    });

    it.each([
      [402, PaymentRequiredError],
      [403, ForbiddenError],
      [404, NotFoundError],
      [409, ConflictError]
    ])('maps status %i to a specific error', async (status, expectedError) => {
      vi.spyOn(axiosAuth, 'post').mockRejectedValue(axiosError('', status));

      await expect(backend.emergencyAccess.completePermissionChange('process1', 'signed.process.info', [])).rejects.toBeInstanceOf(expectedError);
    });
  });

  describe('completeCouncilChange()', () => {
    it('sends the approval and the key shares by council member', async () => {
      const post = vi.spyOn(axiosAuth, 'post').mockResolvedValue({ data: undefined });

      await backend.emergencyAccess.completeCouncilChange('process1', 'signed.process.info', { user1: 'share1', user2: 'share2' });

      expect(post).toHaveBeenCalledExactlyOnceWith('/emergency-access/process1/complete-council-change', { signedProcessInfo: 'signed.process.info', emergencyKeyShares: { user1: 'share1', user2: 'share2' } });
    });

    it.each([
      [403, ForbiddenError],
      [404, NotFoundError],
      [409, ConflictError]
    ])('maps status %i to a specific error', async (status, expectedError) => {
      vi.spyOn(axiosAuth, 'post').mockRejectedValue(axiosError('', status));

      await expect(backend.emergencyAccess.completeCouncilChange('process1', 'signed.process.info', { user1: 'share1' })).rejects.toBeInstanceOf(expectedError);
    });
  });
});

describe('asError', () => {
  it('maps empty-body 404 to NotFoundError', () => {
    const error = axiosError('', 404);

    expect(asError(error)).toBeInstanceOf(NotFoundError);
  });

  it('falls back to the axios error for non-404 status codes', () => {
    const error = axiosError('');

    expect(asError(error)).toBe(error);
  });

  it('returns errors as-is', () => {
    const error = new Error('boom');

    expect(asError(error)).toBe(error);
  });

  it('wraps non-error values', () => {
    expect(asError('boom').message).toEqual('Unknown Error');
  });
});

describe('LicenseUserInfoDto', () => {
  const hour = 60 * 60 * 1000;
  const gracePeriod = 3 * 24 * hour; // arbitrary — the actual grace period is determined server-side

  function licenseExpiringAt(expiresAt: Date | undefined): LicenseUserInfoDto {
    const gracePeriodEndsAt = expiresAt !== undefined ? new Date(expiresAt.getTime() + gracePeriod) : undefined;
    return new LicenseUserInfoDto(5, 3, expiresAt, gracePeriodEndsAt);
  }

  it('license expiring in the future is not expired', () => {
    const license = licenseExpiringAt(new Date(Date.now() + hour));

    expect(license.isExpired()).toBe(false);
  });

  it('license past its expiration date is expired', () => {
    const license = licenseExpiringAt(new Date(Date.now() - hour));

    expect(license.isExpired()).toBe(true);
  });

  it('license without expiration date cannot expire', () => {
    const license = licenseExpiringAt(undefined);

    expect(license.isExpired()).toBe(false);
  });

  it('license expiring in the future is not expired when allowing the grace period', () => {
    const license = licenseExpiringAt(new Date(Date.now() + hour));

    expect(license.isExpired('allowGracePeriod')).toBe(false);
  });

  it('license expired within the grace period is not expired when allowing the grace period', () => {
    const license = licenseExpiringAt(new Date(Date.now() - hour));

    expect(license.isExpired('allowGracePeriod')).toBe(false);
  });

  it('license expired almost beyond the grace period is not expired when allowing the grace period', () => {
    const license = licenseExpiringAt(new Date(Date.now() - gracePeriod + hour));

    expect(license.isExpired('allowGracePeriod')).toBe(false);
  });

  it('license expired beyond the grace period is expired even when allowing the grace period', () => {
    const license = licenseExpiringAt(new Date(Date.now() - gracePeriod - hour));

    expect(license.isExpired('allowGracePeriod')).toBe(true);
  });

  it('license without expiration date cannot expire even when allowing the grace period', () => {
    const license = licenseExpiringAt(undefined);

    expect(license.isExpired('allowGracePeriod')).toBe(false);
  });

  it('license expired beyond the grace period is violated', () => {
    const license = licenseExpiringAt(new Date(Date.now() - gracePeriod - hour));

    expect(license.isViolated()).toBe(true);
  });

  it('license with more used than licensed seats is violated', () => {
    const license = new LicenseUserInfoDto(5, 6, new Date(Date.now() + hour), new Date(Date.now() + gracePeriod + hour));

    expect(license.isViolated()).toBe(true);
  });

  it('license expired within the grace period is not violated', () => {
    const license = licenseExpiringAt(new Date(Date.now() - hour));

    expect(license.isViolated()).toBe(false);
  });
});
