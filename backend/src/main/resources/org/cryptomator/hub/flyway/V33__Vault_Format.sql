-- So far, the format of a vault was implied by the presence of its UVF metadata file. Make it explicit:
ALTER TABLE "vault" ADD COLUMN "format" VARCHAR(20);
UPDATE "vault" SET "format" = CASE WHEN "uvf_metadata_file" IS NULL THEN 'VAULT_FORMAT_8' ELSE 'UVF' END;
ALTER TABLE "vault" ALTER COLUMN "format" SET NOT NULL;
ALTER TABLE "vault" ADD CONSTRAINT "VAULT_CHK_FORMAT" CHECK ("format" = 'VAULT_FORMAT_8' OR "format" = 'UVF');
ALTER TABLE "vault" ADD CONSTRAINT "VAULT_CHK_UVF_METADATA_FILE" CHECK (("format" = 'UVF') = ("uvf_metadata_file" IS NOT NULL));

-- The public recovery key of a UVF vault is part of its (encrypted and thereby authenticated) metadata file. A copy vouched for by nothing but
-- the server must not be used to encrypt for, and recipients' public keys are confidential to the vault's members. Therefore it is no longer stored:
ALTER TABLE "vault" DROP COLUMN "uvf_jwks";
