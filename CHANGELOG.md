# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased](https://github.com/cryptomator/hub/compare/2.2.1...HEAD)

### Fixed

- Fixed `/api/config` failing permanently with HTTP 500 when Keycloak was not reachable while Hub started ([#527](https://github.com/cryptomator/hub/issues/527))

## [2.2.1](https://github.com/cryptomator/hub/compare/2.2.0...2.2.1) (2026-12-17)

### Security

- Emergency access council members were able to add/remove vault members and change vault settings ([GHSA-j7xr-f636-9g3j](https://github.com/cryptomator/hub/security/advisories/GHSA-j7xr-f636-9g3j))

### Added

- Add `.env` file template for Docker Compose ([#518](https://github.com/cryptomator/hub/pull/518))

### Changed

- Updated scroll behaviour of vault details panel

### Fixed

- UVF: `vault.uvf` not updated during key rotation

## [2.2.0](https://github.com/cryptomator/hub/compare/2.1.5...2.2.0) (2026-12-01)

### Added

- Show a short onboarding tour to newly created users, remembered across browsers and devices and replayable from the profile menu ([#495](https://github.com/cryptomator/hub/pull/495))
- Helm chart: `hub.extraArgs` passes additional runtime arguments to the Hub binary, e.g. to limit heap and off-heap memory ([93ed1176](https://github.com/cryptomator/hub/commit/93ed1176f7a47e8eb96198c833291bcfb4fdbd1f))

### Changed

- Updated Keycloak to 26.8.2-3 (published as `26.8.2.3`) and disabled the deprecated "Full scope allowed" switch on Hub's Keycloak clients in favor of explicit role scope mappings. Existing realms are not migrated automatically: assign the [`kc-admin-api` client scope](https://www.keycloak.org/docs/latest/upgrading/index.html#admin-rest-api-now-enforces-an-audience-check) as a default client scope to `cryptomatorhub-system` and, if present, `cryptomatorhub-cli`, otherwise Hub's requests to Keycloak fail with `401 Unauthorized`. Also [disable the switch](https://www.keycloak.org/docs/latest/upgrading/index.html#full-scope-allowed-switch-on-clients-is-deprecated) on each client and map its roles, otherwise Keycloak keeps logging a deprecation warning: realm roles `user`, `create-vaults`, `admin` for `cryptomatorhub`, realm role `user` for `cryptomator`, `realm-management` role `realm-admin` for `cryptomatorhub-system`, and, if present, realm roles `user`, `create-vaults` plus `realm-management` role `manage-users` for `cryptomatorhub-cli`. ([#512](https://github.com/cryptomator/hub/pull/512), [ace94566](https://github.com/cryptomator/hub/commit/ace94566d55c6702497a12f80fa3309c5072f120))
- License entitlements are no longer part of the public `/api/config` response and are now served to authenticated users via `/api/license/entitlements` ([#513](https://github.com/cryptomator/hub/pull/513))
- Redesigned all dialogs ([#507](https://github.com/cryptomator/hub/pull/507))
- Redesigned the vault details panel ([#514](https://github.com/cryptomator/hub/pull/514))
- Updated to Quarkus 3.39.5 ([#502](https://github.com/cryptomator/hub/pull/502))
- Updated `com.auth0:java-jwt` from 4.6.1 to 4.6.2
- Updated frontend dependencies, including vue-router 5.5 and altcha 3.7 ([4517c6f6](https://github.com/cryptomator/hub/commit/4517c6f6d2674b86eaf0f9aaa84be57c4ff92983), [914c443e](https://github.com/cryptomator/hub/commit/914c443edbc95cad70d425b6c82b4762607a3b5b), [deb4a535](https://github.com/cryptomator/hub/commit/deb4a535bfeb91d5b0cdf3b9db50b613afd1b4e1))

### Fixed

- Fixed automatic access grants leaving vault owners without the vault's recovery key: owners now always need to be granted access manually ([#511](https://github.com/cryptomator/hub/pull/511))
- Automatic access grants now respect the license's seat limit, like manual grants do ([#509](https://github.com/cryptomator/hub/pull/509))
- Fixed access tokens being accepted for vaults the user has no access to ([#509](https://github.com/cryptomator/hub/pull/509))
- Failed unlock attempts with a legacy device no longer show up as that device's last access ([#510](https://github.com/cryptomator/hub/pull/510))
- Fixed device registration when the device ID belongs to another user's legacy device ([#508](https://github.com/cryptomator/hub/pull/508))
- Completing an emergency access recovery now checks the identities of all future members before changing the vault's membership, so cancelling the trust warning no longer leaves the membership changed without access granted ([#507](https://github.com/cryptomator/hub/pull/507))
- The emergency access dialog now reports a recovery process whose signatures don't verify right away and no longer counts its approvals ([#507](https://github.com/cryptomator/hub/pull/507))
- Browsers whose stored user keys predate Hub 1.4.0 no longer generate a signing key that doesn't match the user's published one; they now need to be set up again with the Account Key ([fa240e14](https://github.com/cryptomator/hub/commit/fa240e1474c4e8cc55c6db087ba3a42ec49d14f4))
- The API now responds with `400 Bad Request` instead of `500 Internal Server Error` when a vault is created without `emergencyKeyShares` or vault members are set with a `null` role ([d7e72f38](https://github.com/cryptomator/hub/commit/d7e72f3894aef462f453751748de9d53a88ff7bd), [7b23d65e](https://github.com/cryptomator/hub/commit/7b23d65ec7cc5cae97c81d3ee3dee580a10da436))
- Helm chart: the default Content Security Policy now allows the license API configured via `hub.license.apiUrl` ([b0c59957](https://github.com/cryptomator/hub/commit/b0c59957b902aeee61d5042eb5102ac1f36c9e8e))

### Security

- Mitigated CVE-2026-114938 in the Keycloak image by updating to 26.8.2-3 ([ace94566](https://github.com/cryptomator/hub/commit/ace94566d55c6702497a12f80fa3309c5072f120))

## [2.1.5](https://github.com/cryptomator/hub/compare/2.1.4...2.1.5) (2026-10-29)

### Security

- Verify server-supplied public keys against own private key ([GHSA-whxx-r8gm-fpjq](https://github.com/cryptomator/hub/security/advisories/GHSA-whxx-r8gm-fpjq))
- Verify server-supplied user key pair against pinned public keys ([GHSA-hq35-2xmw-f8xp](https://github.com/cryptomator/hub/security/advisories/GHSA-hq35-2xmw-f8xp))

## [2.1.4](https://github.com/cryptomator/hub/compare/2.1.3...2.1.4) (2026-10-23)

### Fixed

- Fixed an error when loading the vault members that still need to be granted access

## [2.1.3](https://github.com/cryptomator/hub/compare/2.1.2...2.1.3) (2026-10-22)

### Changed

- Updated Keycloak to 26.7.5

### Security

Details on the vulnerabilities below will be published as GitHub security advisories once users had time to update. Please upgrade promptly.

- Fixed a vulnerability in the emergency access feature (GHSA-m34v-6wr7-hxpp)
- Fixed a vulnerability in Web of Trust signature verification (GHSA-6h99-f755-pjr7)
- Fixed a vulnerability affecting Web of Trust checks when granting vault access (GHSA-58gr-v8jr-2g56)
- Fixed a denial-of-service vulnerability in client-side key material parsing (GHSA-x8hg-xmc2-pvfq)
- Removed the CA root `emSign ECC Root CA - G3` from the trust stores of the Hub and Keycloak images (JDK `cacerts` and OS bundle) after the eMudhra intermediate CA key compromise of 2026-10-17, see [Mozilla bug 2083449](https://bugzilla.mozilla.org/show_bug.cgi?id=2083449). The Keycloak image is published as `26.7.5.1`.

## [2.1.2](https://github.com/cryptomator/hub/compare/2.1.1...2.1.2) (2026-10-12)

### Fixed

- Fixed licenses being rejected once the certificate that signed them was rotated out: the certificate chain is now required to be valid at the license's issue date instead of at verification time
- If the stored license fails verification during startup, Hub now requests a refreshed license from the license server once before falling back to setup mode
- The license setup page no longer offers trial and community edition licenses on managed instances

## [2.1.1](https://github.com/cryptomator/hub/compare/2.1.0...2.1.1) (2026-09-24)

### Fixed

- Fixed unhandled errors during license refresh that prevented Hub from starting when the license server is unreachable (#500)

## [2.1.0](https://github.com/cryptomator/hub/compare/2.0.1...2.1.0) (2026-09-23)

### Added

- Split info banners into global, always-shown ones(License, legacy device banners)and local, only-on-selected- pages ones (#494)

### Changed

- Updated Keycloak to 26.7.4
- Updated to Quarkus 3.39.4
- Updated frontend dependencies, including Vite 8.3, Vitest 5 and vue-router 5.3
- Updated translations (#492, #499)

### Fixed

- Fixed license refreshes of all instances of a version happening at the same time (bdc40758f0992b73cc86b2f1f19d7e194bb7cf69)
- Fixed log message about ignored device IDs during unlock reporting `null` instead of the actual ID (09dc989abd458ea57d460da6fc35dc8d3d599f77)

## [2.0.1](https://github.com/cryptomator/hub/compare/2.0.0...2.0.1) (2026-09-07)

### Fixed

- Fixed an issue that prevented unregistered iOS and Android devices from unlocking vaults since Hub 2.0.0 (#493)

## [2.0.0](https://github.com/cryptomator/hub/compare/1.4.7...2.0.0) (2026-09-07)

### Added

- User and group management (#376)
- Emergency Access: Allow a council to restore access to a orphaned vault (#390)
- Initial setup flow: fresh installations now show a setup screen on first start (#480)
- Admins can enter and update the license key directly in the UI (#479)
- Grace period of 9 days after license expiry: vaults stay accessible during this period and a banner prompts to renew the license (#485)
- Allow admins to archive and unarchive any vault (#283, #430)
- Disable users to exclude them from license seat count (#427, #428)
- Emergency Access warning badge in the vault list
- Archived badge for vaults in the user detail view
- Display a banner to indicate that legacy devices are still in use (#420)
- Show pictures of the groups in the Vaults member list (#375)
- Published Helm chart, including a values schema (`values.schema.json`) and Rancher app questions (#406, #456)
- Deployment examples for Docker Compose and Helm in `deploy/`
- Added `DELETE /api/vaults/{vaultId}` api endpoint
- Container image digests are published for reproducibility

### Changed

- Replaced the top navigation bar with a sidebar (#464)
- Updated logo and favicon to the new Hub branding
- Updated to Java 25 and Quarkus 3.33.2.1 LTS (#469)
- Updated Keycloak to 26.7.3 (including Helm chart)
- Helm chart now defaults to Postgres 18 (the new volume layout requires Postgres >= 18)
- Added OpenTelemetry support for metrics, traces and logs (#443)
- OpenTelemetry SDK is now disabled by default (set `QUARKUS_OTEL_SDK_DISABLED=false` to enable)
- Moved health check to separate service port (configurable via `QUARKUS_MANAGEMENT_PORT`) (#443)
- Migrated frontend package management from npm to pnpm (#446)
- Updated frontend toolchain to TypeScript 6, Vite 8 (Rolldown) and Node 26 (#482)
- New Flyway base migration B28 plus incremental migration to align existing databases, including a migration path for Hub 1.3.4 (#467, #468)
- Device "last access" is now stored as a column instead of being derived from audit log events (#466)
- Keycloak realm roles are no longer persisted in Hub's database (#465)
- Merged KeycloakAdminService into KeycloakAuthorityPuller (#463)
- Audit log events containing raw JSON are now rendered as prettified details (#484)
- Audit logs are now presented as a paid feature instead of an enterprise feature
- Setting the license via `?token=` callback URL is no longer supported, use the new license dialog instead
- License refresh is now session-based
- Improved browser locale detection (#371)
- Improved efficiency of keycloak-to-hub data sync (#377)
- Improved efficiency of group-based access permission checks (#372)
- Migrated aes-siv and base encoding libraries to [`@noble/ciphers`](https://github.com/paulmillr/noble-ciphers) and [`@scure/base`](https://github.com/paulmillr/scure-base/) (#373)
- Improved user search
- New users' initial passwords are now always temporary
- Added `@NotNull` annotations to improve the generated OpenAPI type definitions
- Updated translations

### Fixed

- Fixed "Claim Vault Ownership" failed for vaults created with Hub 1.4.x or older (#403)
- Check seat limit before unarchiving a vault, ensuring smooth operations without unexpectedly exceeding license limits (#431)
- Fixed "Last Access" field (user detail page or admin device listing) was last date of any unlock attempt (#466)
- Creating user with sole role `create-vault` was unable to login due to missing role `user`
- Fix disabling users via user and group management
- Admins can no longer delete or disable their own account or revoke their own `admin` role
- Fixed Web of Trust setup
- Fixed false "unsaved changes" indicator after saving Emergency Access settings (#425)
- Fixed misplaced validation tooltip in the Emergency Access settings (#439)
- Improved Emergency Access UX on mobile and touch devices (#424, #440, #442, #454)
- Truncate long names in detail cards and breadcrumbs (#437)
- Added client-side form validation during vault creation

### Security

- Fixed CVE-2026-64674: [Emergency Access Authorization Bypass](https://github.com/cryptomator/hub/security/advisories/GHSA-99p9-vhhj-2x98)
- Fixed CVE-2026-64681: [Unauthorized Read/Delete of Recovery Process State](https://github.com/cryptomator/hub/security/advisories/GHSA-p94x-9592-5r73)
- Fixed CVE-2026-64683: [Endpoints Accepts Invalid / non-JWE Key Material](https://github.com/cryptomator/hub/security/advisories/GHSA-hq3g-4c59-cgg7)
- CVE-2025-64756, CVE-2025-64118: removed `glob` and `tar` dependencies
- CVE-2025-64718, CVE-2025-62522: updated `js-yaml` and `vite`

## [2.0.0-rc3](https://github.com/cryptomator/hub/compare/2.0.0-rc2...2.0.0-rc3) (2026-08-29)

### Added

- Grace period of 9 days after license expiry: vaults stay accessible during this period and a banner prompts to renew the license (#485)
- Added `DELETE /api/vaults/{vaultId}` api endpoint
- Deployment examples for Docker Compose and Helm in `deploy/`
- Helm chart now ships a values schema (`values.schema.json`) and Rancher app questions

### Changed

- Updated Keycloak to 26.7.2 (including Helm chart)
- Helm chart now defaults to Postgres 18
- Added `@NotNull` annotations to improve the generated OpenAPI type definitions

### Fixed

- Fixed "Claim Vault Ownership" failed for vaults created with Hub 1.4.x or older (#403)

## [2.0.0-rc2](https://github.com/cryptomator/hub/compare/2.0.0-rc1...2.0.0-rc2) (2026-07-20)

### Added

- Initial setup flow: fresh installations now show a setup screen on first start (#480)
- Admins can enter and update the license key directly in the UI (#479)

### Changed

- Updated logo and favicon to the new Hub branding
- Audit log events containing raw JSON are now rendered as prettified details (#484)
- Audit logs are now presented as a paid feature instead of an enterprise feature
- OpenTelemetry SDK is now disabled by default (set `QUARKUS_OTEL_SDK_DISABLED=false` to enable)
- Setting the license via `?token=` callback URL is no longer supported, use the new license dialog instead
- Updated frontend toolchain to TypeScript 6, Vite 8 (Rolldown) and Node 26 (#482)

## [2.0.0-rc1](https://github.com/cryptomator/hub/compare/1.5.0-beta4...2.0.0-rc1) (2026-07-07)

### Added

- Emergency Access warning badge in the vault list
- Archived badge for vaults in the user detail view
- Container image digests are published for reproducibility

### Changed

- Updated to Java 25 and Quarkus 3.33.2.1 LTS (#469)
- Updated Keycloak to 26.6.4
- Replaced the top navigation bar with a sidebar (#464)
- Migrated from Micrometer to OpenTelemetry (#443)
- Moved health check to separate service port (configurable via `QUARKUS_MANAGEMENT_PORT`) (#443)
- Migrated frontend package management from npm to pnpm (#446)
- New Flyway base migration B28 plus incremental migration to align existing databases, including a migration path for Hub 1.3.4 (#467, #468)
- Device "last access" is now stored as a column instead of being derived from audit log events (#466)
- Keycloak realm roles are no longer persisted in Hub's database (#465)
- Merged KeycloakAdminService into KeycloakAuthorityPuller (#463)
- Improved Helm chart and CI publishing workflow (#456)
- License refresh is now session-based
- Improved user search
- New users' initial passwords are now always temporary
- Updated translations

### Fixed

- "Claim Vault Ownership" failed with `Unknown letter: "="` for vaults created with Hub 1.4.x or older (#403)
- Check seat limit before unarchiving a vault, ensuring smooth operations without unexpectedly exceeding license limits (#431)
- Creating user with sole role `create-vault` was unable to login due to missing role `user`
- Fix disabling users via user and group management
- Admins can no longer delete or disable their own account or revoke their own `admin` role
- Fixed Web of Trust setup
- Fixed false "unsaved changes" indicator after saving Emergency Access settings (#425)
- Fixed misplaced validation tooltip in the Emergency Access settings (#439)
- Improved Emergency Access UX on mobile and touch devices (#424, #440, #442, #454)
- Truncate long names in detail cards and breadcrumbs (#437)
- Added client-side form validation during vault creation

## [1.5.0-beta4](https://github.com/cryptomator/hub/compare/1.5.0-beta3...1.5.0-beta4) (2026-07-03)

### Security

- Fixed [Emergency Access Authorization Bypass](https://github.com/cryptomator/hub/security/advisories/GHSA-99p9-vhhj-2x98)
- Fixed [Unauthorized Read/Delete of Recovery Process State](https://github.com/cryptomator/hub/security/advisories/GHSA-p94x-9592-5r73)
- Fixed [Endpoints Accepts Invalid / non-JWE Key Material](https://github.com/cryptomator/hub/security/advisories/GHSA-hq3g-4c59-cgg7)

## [1.5.0-beta3](https://github.com/cryptomator/hub/compare/1.5.0-beta2...1.5.0-beta3) (2026-05-05)

### Fixed

- Update Quarkus to 3.27.3.1 to address the authentication and authorisation bypass vulnerability (CVE-2026-39852)

## [1.5.0-beta2](https://github.com/cryptomator/hub/compare/1.5.0-beta1...1.5.0-beta2) (2026-04-02)

### Added

- Allow admins to archive and unarchive any vault (#283, #430)
- Disable users to exclude them from license seat count (#427, #428)
- Display a banner to indicate that legacy devices are still in use, since these will be removed in the next major release (#420)

### Fixed

- Creating user with sole role `create-vault` was unable to login due to missing role `user`

## [1.5.0-beta1](https://github.com/cryptomator/hub/compare/1.4.6...1.5.0-beta1) (2026-03-09)

### Added

- User and group management (#376)
- Emergency Access: Allow a council to restore access to a orphaned vault (#390)
- Show pictures of the groups in the Vaults member list (#375)
- Published Helm chart (#406, #456)

### Changed

- Replace the top navigation bar with a sidebar
- Updated Keycloak to 26.7.2
- Updated to Java 25
- Update Quarkus to 3.33.2.1 LTS
- Improved browser locale detection (#371)
- Improved efficiency of keycloak-to-hub data sync (#377)
- Improved efficiency of group-based access permission checks (#372)
- Migrated aes-siv and base encoding libraries to [`@noble/ciphers`](https://github.com/paulmillr/noble-ciphers) and [`@scure/base`](https://github.com/paulmillr/scure-base/) (#373)
- Move health check to separate service port (configurable via `QUARKUS_MANAGEMENT_PORT`)
- New Flyway base migration B28 (https://github.com/cryptomator/hub/pull/467)

### Security

- CVE-2025-64756, CVE-2025-64118: removed `glob` and `tar` dependencies
- CVE-2025-64718, CVE-2025-62522: updated `js-yaml` and `vite`

### Fixed
- Check seat limit before unarchiving a vault, ensuring smooth operations without unexpectedly exceeding license limits (#431)
- Creating user with sole role `create-vault` was unable to login due to missing role `user`
- Fixed "Last Access" field (user detail page or admin device listing) was last date of any unlock attempt (https://github.com/cryptomator/hub/pull/466)

## [1.4.7](https://github.com/cryptomator/hub/compare/1.4.6...1.4.7) (2026-05-04)

### Fixed

- Update dependencies, primarily Quarkus, to version 3.20.6.1 to address the authentication and authorisation bypass vulnerability (CVE-2026-39852).

## [1.4.6](https://github.com/cryptomator/hub/compare/1.4.5...1.4.6) (2025-10-17)

### Changed

- Updated Keycloak to 26.4.1
- Update Quarkus to 3.20.3 LTS

### Fixed

- Show admin section of Hub when Keycloak version is not available (#361)

## [1.4.5](https://github.com/cryptomator/hub/compare/1.4.4...1.4.5) (2025-08-09)

### Fixed

- Fix Session Expiration Not Enforced in Cryptomator Hub Web Client (GHSA-69fp-wc9g-5778)

## [1.4.4](https://github.com/cryptomator/hub/compare/1.4.3...1.4.4) (2025-08-05)

### Added

- Breadcrumb Navigation
- Unsaved changes notice with undo in the WOT settings
- Support for regionalized translations
- Latvian, Portuguese (Brazil), Russian, Ukrainian and Chinese (Taiwan) translation

### Changed

- Updated Keycloak to 26.3.2
- Updated to Quarkus 3.20.2 LTS

### Fixed

- Bumped dependencies (fixes CVE-2025-7783, CVE-2025-53892, could not be exploited in Hub)

## [1.4.3](https://github.com/cryptomator/hub/compare/1.4.2...1.4.3) (2025-06-12)

### Changed

- Updated Keycloak to 26.2.5
- Updated to Quarkus 3.20.1 LTS

### Fixed

- Health check in Docker Compose not working due to curl missing from native images (#344, #249)
- Bumped build time dependencies (fixes CVE-2025-5889, CVE-2025-46565, neither affected any Hub release)


## [1.4.2](https://github.com/cryptomator/hub/compare/1.4.1...1.4.2) (2025-06-06)

### Fixed

- Fixed an issue where syncing of Keycloak users/groups would fail in very rare circumstances (#343)

## [1.4.1](https://github.com/cryptomator/hub/compare/1.4.0...1.4.1) (2025-05-12)

### Fixed

- Fixed licence refresh, which had not been executed since version 1.4.0 (#341)

## [1.4.0](https://github.com/cryptomator/hub/compare/1.3.4...1.4.0) (2025-04-14)

### Added

- This CHANGELOG file
- WoT: Users will now have an ECDH as well as ECDSA key (#282)
- WoT: Users can now mutually verify their identity, hardening Hub against injection of malicious public keys (#281)
- WoT: Admins can adjust WoT parameters (#297)
- Permission to create new vaults can now be controlled via the `create-vaults` role in Keycloak (#206)
- Preserver user locale setting (#313)
- New log event entries: UserAccountReset, UserKeysChange and UserSetupCodeChange (#310)
- Audit log filter by event type (#312)
- Show last IP address and last vault access timestamp of devices in user profile (#320)
- Dutch, French, Italian, Korean, Portuguese and Turkish translation
- Added provenance attestation for our container images (#322)
- Show legacy devices in user profile (#331)
- Show direct member count of groups in vault details (#329)

### Changed

- Updated Keycloak to 26.1.5
- Updated to Java 21 (#272)
- Updated to Quarkus 3.15.4 LTS
- Updated to Tailwind CSS 4
- Updated to Vite 6
- Reduced number of transitive dependencies
- Bumped build time dependencies
- Migrated remaining commonjs modules in frontend build to ESM (#291)
- Memoize infrequently changing data, reducing XHR roundtrips
- Switched to JWK thumbprint format in user profile
- Switched to Repository Pattern (#273)
- Redesigned Admin Panel (#308)
- Enhanced audit log VaultKeyRetrievedEvent, contains now IP address and device ID (#320)
- Migrate syncer user to cryptomatorhub-system client (#336)

### Fixed

- Fixed incorrect ARIA roles improving accessibility
- Fixed incorrect `Content-Type` header for `/api/vaults/{vaultId}/access-token` (#284)
- Show legacy device name in audit log (#331)
- Added "Browser Language" option to language selection dropdown, enabling users to revert to browser default language (#324)

### Security

- CVE-2023-45133: Babel vulnerable to arbitrary code execution when compiling specifically crafted malicious code 
- CVE-2024-4067: Regular Expression Denial of Service (ReDoS) in micromatch
- CVE-2024-4068: Uncontrolled resource consumption in braces
- CVE-2024-21538: Regular Expression Denial of Service (ReDoS) in cross-spawn
- CVE-2024-21539: Regular Expression Denial of Service (ReDoS) in @eslint/plugin-kit
- CVE-2024-39338: Server-Side Request Forgery in axios
- CVE-2024-45811: Vite's `server.fs.deny` is bypassed when using `?import&raw`
- CVE-2024-45812: Vite DOM Clobbering gadget found in vite bundled scripts that leads to XSS
- CVE-2024-47068: DOM Clobbering Gadget found in rollup bundled scripts that leads to XSS
- CVE-2024-52809: vue-i18n has cross-site scripting vulnerability with prototype pollution
- CVE-2024-52810: @intlify/shared Prototype Pollution vulnerability
- CVE-2024-55565: Predictable results in nanoid generation when given non-integer values
- CVE-2025-24010: Vite development server responded to arbitrary requests
- CVE-2025-27597: Vue I18n Allows Prototype Pollution in `handleFlatJson`
- CVE-2025-27152: axios Requests Vulnerable To Possible SSRF and Credential Leakage via Absolute URL

## [1.4.0-rc3](https://github.com/cryptomator/hub/compare/1.4.0-rc2...1.4.0-rc3) (2025-03-27)

### Changed

- Migrate syncer user to cryptomatorhub-system client (#336)
- Updated to Quarkus 3.15.4 LTS

## [1.4.0-rc2](https://github.com/cryptomator/hub/compare/1.4.0-rc1...1.4.0-rc2) (2025-03-17)

### Added

- Show direct member count of groups in vault details (#329)

### Fixed

- Added "Browser Language" option to language selection dropdown, enabling users to revert to browser default language (#324)
- Reload device lists upon device removal
- Added pointer cursor to device remove "button" text
- Show device only when available in audit log vault key retrieve event

## [1.4.0-rc1](https://github.com/cryptomator/hub/compare/1.4.0-beta3...1.4.0-rc1) (2025-03-14)

### Added

- Show legacy devices in user profile (#331)

### Changed

- Updated to Quarkus 3.15.3.1 LTS
- Updated Keycloak to 26.1.4

### Fixed

- Show legacy device name in audit log (#331)

### Security

- CVE-2025-27597: Vue I18n Allows Prototype Pollution in `handleFlatJson`
- CVE-2025-27152: axios Requests Vulnerable To Possible SSRF and Credential Leakage via Absolute URL

## [1.4.0-beta3](https://github.com/cryptomator/hub/compare/1.4.0-beta2...1.4.0-beta3) (2025-02-22)

### Added

- Audit log filter by event type (#312)
- Show last IP address and last vault access timestamp of devices in user profile (#320)
- Added provenance attestation for our container images (#322)

### Changed

- Updated to Quarkus 3.15.3 LTS
- Enhanced audit log VaultKeyRetrievedEvent, contains now IP address and device ID (#320)

## [1.4.0-beta2](https://github.com/cryptomator/hub/compare/1.4.0-beta1...1.4.0-beta2) (2025-02-13)

### Added

- New log event entries: UserAccountReset, UserKeysChange and UserSetupCodeChange (#310)
- WoT: Admins can adjust WoT parameters (#297)
- Preserver user locale setting (#313)
- Add Italian, Korean, Dutch and Portuguese translation

### Changed

- Updated Keycloak to 26.1.2
- Updated to Quarkus 3.15.2 LTS
- Updated to Tailwind CSS 4
- Updated to Vite 6
- Reduced number of transitive dependencies
- Bumped build time dependencies
- Redesigned Admin Panel (#308)

### Security

- CVE-2024-4067: Regular Expression Denial of Service (ReDoS) in micromatch
- CVE-2024-21538: Regular Expression Denial of Service (ReDoS) in cross-spawn
- CVE-2024-21539: Regular Expression Denial of Service (ReDoS) in @eslint/plugin-kit
- CVE-2024-45811: Vite's `server.fs.deny` is bypassed when using `?import&raw`
- CVE-2024-45812: Vite DOM Clobbering gadget found in vite bundled scripts that leads to XSS
- CVE-2024-47068: DOM Clobbering Gadget found in rollup bundled scripts that leads to XSS
- CVE-2024-52809: vue-i18n has cross-site scripting vulnerability with prototype pollution
- CVE-2024-52810: @intlify/shared Prototype Pollution vulnerability
- CVE-2024-55565: Predictable results in nanoid generation when given non-integer values
- CVE-2025-24010: Vite development server responded to arbitrary requests

## [1.4.0-beta1](https://github.com/cryptomator/hub/compare/1.3.4...1.4.0-beta1) (2024-10-31)

### Added

- This CHANGELOG file
- WoT: Users will now have an ECDH as well as ECDSA key (#282)
- WoT: Users can now mutually verify their identity, hardening Hub against injection of malicious public keys (#281)
- Permission to create new vaults can now be controlled via the `create-vaults` role in Keycloak (#206)

### Changed

- Updated Keycloak to 25.0.6
- Updated to Java 21 (#272)
- Updated to Quarkus 3.15.x LTS
- Bumped build time dependencies
- Migrated remaining commonjs modules in frontend build to ESM (#291)
- Memoize infrequently changing data, reducing XHR roundtrips
- Switched to JWK thumbprint format in user profile
- Switched to Repository Pattern (#273)

### Fixed

- Fixed incorrect ARIA roles improving accessibility
- Fixed incorrect `Content-Type` header for `/api/vaults/{vaultId}/access-token` (#284)

### Security

- CVE-2023-45133: Babel vulnerable to arbitrary code execution when compiling specifically crafted malicious code 
- CVE-2024-4068: Uncontrolled resource consumption in braces
- CVE-2024-39338: Server-Side Request Forgery in axios
