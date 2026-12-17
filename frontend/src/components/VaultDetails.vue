<template>
  <div v-if="vault === undefined">
    <div v-if="!onFetchError">
      {{ t('common.loading') }}
    </div>
    <div v-else>
      <FetchError :error="onFetchError" :retry="allowRetryFetch ? fetchData : undefined" />
    </div>
  </div>

  <div v-else class="flex-1 flex flex-col space-y-8">
    <div>
      <p v-if="vault.description && vault.description.length > 0" class="text-sm text-gray-500">{{ vault.description }}</p>
      <p v-else class="text-sm text-gray-500 italic">{{ t('vaultDetails.description.empty') }}</p>
      <p class="mt-1 text-sm text-gray-500">{{ t('vaultDetails.information.createdOn', [d(vault.creationTime, 'short')]) }}</p>
    </div>

    <div v-if="vault.archived" class="rounded-md bg-yellow-50 p-4">
      <div class="flex">
        <div class="shrink-0">
          <ExclamationTriangleIcon class="h-5 w-5 text-yellow-400" aria-hidden="true" />
        </div>
        <p class="ml-3 text-sm text-yellow-700">{{ t('vaultDetails.warning.archived') }}</p>
      </div>
    </div>

    <!-- One flex column for both member sections (which are `contents`): everything but the two lists keeps its size. A list of two or more rows takes an equal share of the free height
         (at most its own height, at least 100px) and scrolls if it does not fit. It spans the full panel width, which keeps the scrollbar at the edge. A shorter list keeps its size. -->
    <div v-if="vaultRole == 'OWNER' && !vaultRecoveryRequired" class="flex-1 flex flex-col">
      <!-- the vault itself loaded, but (some of) the owner data did not -->
      <FetchError v-if="onFetchError" class="mb-8" :error="onFetchError" :retry="allowRetryFetch ? fetchData : undefined" />

      <!-- the vault's metadata lacks key material this browser has seen before -->
      <div v-if="vaultRollbackDetected" class="mb-8 rounded-md bg-red-50 p-4" role="alert">
        <div class="flex">
          <div class="shrink-0">
            <ExclamationTriangleIcon class="h-5 w-5 text-red-400" aria-hidden="true" />
          </div>
          <div class="ml-3">
            <h3 class="text-sm font-medium text-red-800">{{ t('vaultRollbackWarning.title') }}</h3>
            <p class="mt-2 text-sm text-red-700">{{ t('vaultRollbackWarning.description') }}</p>
          </div>
        </div>
      </div>

      <!-- Confirmed Members Section -->
      <section class="contents">
        <h3 class="font-medium text-gray-900">{{ t('vaultDetails.confirmedMembers.title') }}</h3>
        <!-- rows present when the list appears stay still; rows added later (just granted) play animate-granted (1800 ms incl. delay); removed rows leave at once -->
        <TransitionGroup v-if="confirmedMembers.length > 0" tag="ul" class="mt-2" :class="{ 'grow basis-0 min-h-25 max-h-max overflow-y-auto -mx-4 px-4 sm:-mx-6 sm:px-6': confirmedMembers.length > 1 }" enter-active-class="[&>div]:animate-granted motion-reduce:[&>div]:animate-none" :duration="{ enter: 1800, leave: 0 }">
          <li v-for="member in confirmedMembers" :key="member.id" class="py-3 flex flex-col not-first:border-t border-gray-100">
            <div class="-mx-2 px-2 flex items-center gap-4 rounded-md" :title="member.name">
              <img :src="member.pictureUrl" alt="" class="w-8 h-8 shrink-0 rounded-full" />
              <div class="min-w-0 flex-1">
                <p class="truncate text-sm font-medium text-gray-900">{{ member.name }}</p>
                <p v-if="member.type === 'GROUP' && groupConfirmationText(member)" class="text-xs text-gray-500">{{ groupConfirmationText(member) }}</p>
              </div>
              <TrustDetails v-if="member.type === 'USER'" :trusted-user="member" :trusts="trusts" @trust-changed="refreshTrusts()" />
              <VaultMemberActions :member="member" :editable="member.id != me?.id" @update-role="(role: VaultRole) => requestUpdateMemberRole(member, role)" @remove="removeMember(member.id)" />
            </div>
            <p v-if="onUpdateVaultMembershipError[member.id]" class="text-sm text-red-900 text-right mt-1">
              {{ t('common.unexpectedError', [onUpdateVaultMembershipError[member.id].message]) }}
            </p>
          </li>
        </TransitionGroup>
      </section>

      <!-- Unconfirmed Members Section -->
      <section v-if="canAddMembers" class="contents">
        <h3 v-if="hasUnconfirmed" class="mt-8 mb-2 font-medium text-gray-900">{{ t('vaultDetails.unconfirmedMembers.title') }}</h3>
        <ul v-if="unconfirmedRowCount > 0" :class="{ 'grow basis-0 min-h-25 max-h-max overflow-y-auto -mx-4 px-4 sm:-mx-6 sm:px-6': unconfirmedRowCount > 1 }">
          <li v-for="unconfirmed in unconfirmedMembers" :key="unconfirmed.member.id" class="py-3 flex flex-col not-first:border-t border-gray-100">
            <div class="flex items-center gap-4">
              <img :src="unconfirmed.member.pictureUrl" alt="" class="w-8 h-8 shrink-0 rounded-full" :class="{ 'opacity-60': unconfirmed.waitingForSetup }" />
              <div class="min-w-0 flex-1">
                <p class="truncate text-sm font-medium" :class="unconfirmed.waitingForSetup ? 'text-gray-500' : 'text-gray-900'" :title="unconfirmed.member.name">{{ unconfirmed.member.name }}</p>
                <p class="text-xs text-gray-500">{{ unconfirmed.waitingForSetup ? t('vaultDetails.unconfirmedMembers.needsSignIn') : t('vaultDetails.unconfirmedMembers.notConfirmed') }}</p>
              </div>
              <TrustDetails v-if="!unconfirmed.waitingForSetup && unconfirmed.member.type === 'USER'" :trusted-user="unconfirmed.member" :trusts="trusts" @trust-changed="refreshTrusts()" />
              <!-- the role must be changeable before confirming, e.g. to demote an owner who reset their account instead of re-sharing the owner keys -->
              <VaultMemberActions v-if="!unconfirmed.waitingForSetup" :member="unconfirmed.member" :editable="unconfirmed.member.id != me?.id" @update-role="(role: VaultRole) => requestUpdateMemberRole(unconfirmed.member, role)" @remove="removeMember(unconfirmed.member.id)" />
              <div v-else class="flex w-24 shrink-0 items-center justify-end">
                <button type="button" class="relative -mr-2 inline-flex size-8 shrink-0 items-center justify-center rounded-md text-gray-400 hover:bg-gray-100 hover:text-gray-500 focus:outline-hidden focus-visible:ring-2 focus-visible:ring-primary before:absolute before:-inset-1.5" :title="t('common.remove')" @click="removeMember(unconfirmed.member.id)">
                  <span class="sr-only">{{ t('common.remove') }} {{ unconfirmed.member.name }}</span>
                  <XMarkIcon class="h-5 w-5" aria-hidden="true" />
                </button>
              </div>
            </div>
            <p v-if="onUpdateVaultMembershipError[unconfirmed.member.id]" class="text-sm text-red-900 text-right mt-1">
              {{ t('common.unexpectedError', [onUpdateVaultMembershipError[unconfirmed.member.id].message]) }}
            </p>
          </li>
          <li v-for="group in unconfirmedGroups" :key="group.id" class="py-3 flex flex-col not-first:border-t border-gray-100">
            <div class="flex items-center gap-4">
              <img :src="group.pictureUrl" alt="" class="w-8 h-8 shrink-0 rounded-full" />
              <div class="min-w-0 flex-1">
                <p class="truncate text-sm font-medium text-gray-900" :title="group.name">{{ group.name }}</p>
                <p class="text-xs text-gray-500">{{ t('vaultDetails.unconfirmedMembers.groupNotConfirmed', [unconfirmedCountByGroup[group.id]]) }}</p>
              </div>
              <!-- a group also listed as confirmed is managed through its confirmed row -->
              <VaultMemberActions v-if="onlyUnconfirmedGroupIds.has(group.id)" :member="group" :editable="true" @update-role="(role: VaultRole) => requestUpdateMemberRole(group, role)" @remove="removeMember(group.id)" />
              <div v-else class="w-24 shrink-0" />
            </div>
            <p v-if="onlyUnconfirmedGroupIds.has(group.id) && onUpdateVaultMembershipError[group.id]" class="text-sm text-red-900 text-right mt-1">
              {{ t('common.unexpectedError', [onUpdateVaultMembershipError[group.id].message]) }}
            </p>
          </li>
        </ul>
        <div class="py-3 flex flex-col border-t border-gray-100">
          <div class="flex items-center gap-4">
            <label :for="addMemberInputId" class="shrink-0">
              <img v-if="addPreview?.pictureUrl" :src="addPreview.pictureUrl" alt="" class="w-8 h-8 rounded-full" />
              <span v-else class="w-8 h-8 rounded-full border-2 border-dashed border-gray-300 flex items-center justify-center text-gray-400">
                <PlusIcon class="h-4 w-4" aria-hidden="true" />
              </span>
              <span class="sr-only">{{ t('vaultDetails.unconfirmedMembers.searchLabel') }}</span>
            </label>
            <div class="min-w-0 flex-1">
              <SearchInputGroup :place-holder="t('vaultDetails.unconfirmedMembers.searchLabel')" :auto-focus="false" :show-icon="false" :input-id="addMemberInputId" :on-search="searchAuthority" @action="addAuthority" @highlight="item => addPreview = item" />
            </div>
          </div>
          <div v-if="onAddUserError">
            <p v-if="onAddUserError instanceof PaymentRequiredError" class="text-sm text-red-900 text-right mt-1">
              {{ t('vaultDetails.error.licenseViolated') }}
            </p>
            <p v-else class="text-sm text-red-900 text-right mt-1">
              {{ t('common.unexpectedError', [onAddUserError.message]) }}
            </p>
          </div>
        </div>
        <div v-if="canConfirm" class="mt-3 flex sm:justify-end">
          <button type="button" class="w-full shrink-0 bg-primary py-2 px-3 border border-transparent rounded-md shadow-xs text-sm font-medium text-white tabular-nums hover:bg-primary-d1 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-primary sm:w-auto sm:py-1.5" @click="showGrantPermissionDialog()">
            {{ t('vaultDetails.unconfirmedMembers.confirm', [membersRequiringAccessGrant.length]) }}
          </button>
        </div>
      </section>
    </div>

    <!-- Actions Section -->
    <section v-if="hasActions" class="mt-auto">
      <h3 class="font-medium text-gray-900">{{ t('vaultDetails.actions.title') }}</h3>

      <!-- required legacy migration stuff, otherwise there is no owner -->
      <div v-if="isLegacyVault" class="mt-2 flex flex-col gap-2">
        <button type="button" class="bg-primary py-2 px-4 border border-transparent rounded-md shadow-xs text-sm font-medium text-white hover:bg-primary-d1 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-primary" @click="showClaimOwnershipDialog()">
          {{ t('vaultDetails.actions.claimOwnership') }}
        </button>
      </div>

      <!-- special owner reset stuff -->
      <div v-else-if="vaultRecoveryRequired && !licenseViolated" class="mt-2 flex flex-col gap-2">
        <div class="flex">
          <div class="shrink-0">
            <ExclamationTriangleIcon class="mt-1 h-5 w-5 text-yellow-400" aria-hidden="true" />
          </div>
          <h3 class="ml-3 font-medium text-gray-900">{{ t('vaultDetails.recoverVault.title') }}</h3>
        </div>
        <p class="text-sm text-gray-500">{{ t('vaultDetails.recoverVault.description') }}</p>
        <button type="button" class="bg-red-600 py-2 px-4 border border-transparent rounded-md shadow-xs text-sm font-medium text-white  hover:bg-red-700 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-red-500" @click="showRecoverVaultDialog()">
          {{ t('vaultDetails.actions.recoverVault') }}
        </button>
      </div>

      <ul v-if="hasActionRows" class="mt-2 divide-y divide-gray-100">
        <li v-if="canShowRecoveryKey" class="py-3 flex items-center gap-4">
          <span class="flex w-8 shrink-0 justify-center"><KeyIcon class="h-5 w-5 text-gray-400" aria-hidden="true" /></span>
          <div class="min-w-0 flex-1">
            <p class="text-sm font-medium text-gray-900">{{ t('vaultDetails.actions.recoveryKey') }}</p>
            <p class="text-sm text-gray-500">{{ t('vaultDetails.actions.recoveryKey.description') }}</p>
          </div>
          <button type="button" class="shrink-0 bg-white py-1.5 px-3 border border-gray-300 rounded-md shadow-xs text-sm font-medium text-gray-700 hover:bg-gray-50 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-primary" @click="showDisplayRecoveryKeyDialog()">
            {{ t('common.show') }}<span class="sr-only"> {{ t('vaultDetails.actions.recoveryKey') }}</span>
          </button>
        </li>
        <li v-if="emergencyAccessAction" class="py-3 flex items-center gap-4">
          <span class="flex w-8 shrink-0 justify-center"><ExclamationTriangleIcon class="h-5 w-5 text-yellow-500" aria-hidden="true" /></span>
          <div class="min-w-0 flex-1">
            <p class="text-sm font-medium text-gray-900">{{ t('vaultDetails.emergencyAccess') }}</p>
            <p class="text-sm text-gray-500">{{ emergencyAccessAction == 'setUp' ? t('vaultDetails.emergencyAccess.notSetUp') : t('vaultDetails.emergencyAccess.councilTooSmall') }}</p>
          </div>
          <button type="button" class="shrink-0 bg-white py-1.5 px-3 border border-gray-300 rounded-md shadow-xs text-sm font-medium text-gray-700 hover:bg-gray-50 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-primary" @click="showGrantEmergencyAccessDialog()">
            {{ emergencyAccessAction == 'setUp' ? t('vaultDetails.emergencyAccess.setUp') : t('vaultDetails.emergencyAccess.fix') }}<span class="sr-only"> {{ t('vaultDetails.emergencyAccess') }}</span>
          </button>
        </li>
        <li v-if="canToggleArchive" class="py-3 flex flex-col">
          <div class="flex items-center gap-4">
            <span class="flex w-8 shrink-0 justify-center"><ArchiveBoxIcon class="h-5 w-5 text-gray-400" aria-hidden="true" /></span>
            <div class="min-w-0 flex-1">
              <p class="text-sm font-medium text-gray-900">{{ vault.archived ? t('vaultDetails.actions.reactivate') : t('vaultDetails.actions.archive') }}</p>
              <p class="text-sm text-gray-500">{{ vault.archived ? t('vaultDetails.actions.reactivate.description') : t('vaultDetails.actions.archive.description') }}</p>
            </div>
            <button type="button" class="shrink-0 bg-white py-1.5 px-3 border border-gray-300 rounded-md shadow-xs text-sm font-medium text-gray-700 hover:bg-gray-50 focus:outline-hidden focus:ring-2 focus:ring-offset-2 focus:ring-primary" @click="vault.archived ? reactivateVault() : showArchiveVaultDialog()">
              {{ vault.archived ? t('vaultDetails.actions.reactivate') : t('vaultDetails.actions.archive') }}
            </button>
          </div>
          <div v-if="onReactivateError">
            <p v-if="onReactivateError instanceof PaymentRequiredError" class="text-sm text-red-900 text-right mt-1">
              {{ t('vaultDetails.error.reactivateFailed') }}
            </p>
            <p v-else class="text-sm text-red-900 text-right mt-1">
              {{ t('common.unexpectedError', [onReactivateError.message]) }}
            </p>
          </div>
        </li>
      </ul>
    </section>

    <p v-if="onClaimOwnershipError" class="text-sm text-red-900 text-right mt-1">
      {{ t('common.unexpectedError', [onClaimOwnershipError.message]) }}
    </p>
  </div>

  <ClaimVaultOwnershipDialog v-if="claimingVaultOwnership && vault" ref="claimVaultOwnershipDialog" :vault="vault" @action="provedOwnership" @close="claimingVaultOwnership = false" />
  <GrantPermissionDialog v-if="grantingPermission && vault && (vaultFormat8 || uvfVault)" ref="grantPermissionDialog" :vault="vault" :users="membersRequiringAccessGrant" :vault-keys="(vaultFormat8 || uvfVault)!" @close="grantingPermission = false" @permission-granted="permissionGranted()" />
  <ConfirmDialog
    v-if="pendingRoleUpdate"
    ref="roleUpdateConfirmDialog"
    :title="t(pendingRoleUpdate.role === 'OWNER' ? 'vaultDetails.confirmRoleUpdate.grantOwnershipTitle' : 'vaultDetails.confirmRoleUpdate.revokeOwnershipTitle', [pendingRoleUpdate.member.name])"
    :description="t(pendingRoleUpdate.role === 'OWNER' ? 'vaultDetails.confirmRoleUpdate.grantOwnershipDescription' : 'vaultDetails.confirmRoleUpdate.revokeOwnershipDescription', [pendingRoleUpdate.member.name])"
    :confirm-label="t(pendingRoleUpdate.role === 'OWNER' ? 'vaultDetails.sharedWith.grantOwnership' : 'vaultDetails.sharedWith.revokeOwnership')"
    :tone="pendingRoleUpdate.untrusted ? 'danger' : 'neutral'"
    :icon="pendingRoleUpdate.untrusted ? undefined : KeyIcon"
    @confirmed="confirmPendingRoleUpdate()"
    @close="pendingRoleUpdate = undefined"
  >
    <UntrustedRecipientsWarning v-if="pendingRoleUpdate.untrusted">
      <p>{{ t('untrustedRecipientsWarning.untrustedUsers', [pendingRoleUpdate.member.name]) }}</p>
    </UntrustedRecipientsWarning>
  </ConfirmDialog>
  <EditVaultMetadataDialog v-if="editingVaultMetadata && vault" ref="editVaultMetadataDialog" :vault="vault" @close="editingVaultMetadata = false" @updated="refreshVault" />
  <DownloadVaultTemplateDialog v-if="downloadingVaultTemplate && vault && (vaultFormat8 || uvfVault)" ref="downloadVaultTemplateDialog" :vault="vault" :vault-keys="(vaultFormat8 || uvfVault)!" @close="downloadingVaultTemplate = false" />
  <DisplayRecoveryKeyDialog v-if="displayingRecoveryKey && vault && (vaultFormat8 || uvfVault?.recoveryKey.privateKey)" ref="displayRecoveryKeyDialog" :vault="vault" @close="displayingRecoveryKey = false" />
  <ArchiveVaultDialog v-if="archivingVault && vault" ref="archiveVaultDialog" :vault="vault" @close="archivingVault = false" @archived="refreshVault" />
  <RecoverVaultDialog v-if="recoveringVault && vault" ref="recoverVaultDialog" :vault="vault" @close="recoveringVault = false" @recovered="onClaimOwnershipError = undefined; fetchData()" />
  <GrantEmergencyAccessDialog v-if="grantingEmergencyAccess && vault && (vaultFormat8 || uvfVault) && settings" ref="grantEmergencyAccessDialog" :vault="vault" :vault-keys="(vaultFormat8 || uvfVault)!" :settings="settings" @close="grantingEmergencyAccess = false" @updated="refreshVault" />
</template>

<script setup lang="ts">
import { ExclamationTriangleIcon, PlusIcon, XMarkIcon } from '@heroicons/vue/20/solid';
import { ArchiveBoxIcon, KeyIcon } from '@heroicons/vue/24/outline';
import { base64 } from '@scure/base';
import * as R from 'remeda';
import { computed, nextTick, onMounted, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import backend, { AuthorityDto, GroupDto, ConflictError, EntitlementsDto, ForbiddenError, LicenseUserInfoDto, MemberDto, NotFoundError, PaymentRequiredError, SettingsDto, TrustDto, UserDto, VaultDto, VaultRole } from '../common/backend';
import licenseEntitlements from '../common/entitlements';
import { JWT, JWTHeader } from '../common/jwt';
import { UniversalVaultFormat, UnsupportedVaultFormatError, VaultRollbackError } from '../common/universalVaultFormat';
import userdata from '../common/userdata';
import { VaultFormat8 } from '../common/vaultFormat8';
import { unwrapVaultKeys } from '../common/vaultKeys';
import wot from '../common/wot';
import ArchiveVaultDialog from './ArchiveVaultDialog.vue';
import ClaimVaultOwnershipDialog from './ClaimVaultOwnershipDialog.vue';
import ConfirmDialog from './ConfirmDialog.vue';
import DisplayRecoveryKeyDialog from './DisplayRecoveryKeyDialog.vue';
import DownloadVaultTemplateDialog from './DownloadVaultTemplateDialog.vue';
import EditVaultMetadataDialog from './EditVaultMetadataDialog.vue';
import FetchError from './FetchError.vue';
import GrantPermissionDialog from './GrantPermissionDialog.vue';
import RecoverVaultDialog from './RecoverVaultDialog.vue';
import SearchInputGroup from './SearchInputGroup.vue';
import TrustDetails from './TrustDetails.vue';
import UntrustedRecipientsWarning from './UntrustedRecipientsWarning.vue';
import VaultMemberActions from './VaultMemberActions.vue';
import GrantEmergencyAccessDialog from './emergencyaccess/GrantEmergencyAccessDialog.vue';

const { t, d } = useI18n({ useScope: 'global' });

const props = defineProps<{
  vaultId: string,
  vaultRole: VaultRole | 'NONE',
  isAdmin: boolean,
}>();

const emit = defineEmits<{
  vaultUpdated: [updatedVault: VaultDto]
  licenseStatusUpdated: [license: LicenseUserInfoDto]
}>();

const onFetchError = ref<Error>();
const allowRetryFetch = computed(() => onFetchError.value && !(onFetchError.value instanceof NotFoundError) && !(onFetchError.value instanceof UnsupportedVaultFormatError));  //fetch requests either list something, or query from th vault. In the latter, a 404 indicates the vault does not exists anymore. An unsupported vault format does not change by retrying either.

const onUpdateVaultMembershipError = ref< { [id: string]: Error } >({});
const onAddUserError = ref<Error>();
const onReactivateError = ref<Error>();
const onClaimOwnershipError = ref<Error>();

const entitlements = ref<EntitlementsDto>();
const settings = ref<SettingsDto>();
const license = ref<LicenseUserInfoDto>();
const grantingPermission = ref(false);
const grantPermissionDialog = ref<typeof GrantPermissionDialog>();
const editingVaultMetadata = ref(false);
const editVaultMetadataDialog = ref<typeof EditVaultMetadataDialog>();
const downloadingVaultTemplate = ref(false);
const downloadVaultTemplateDialog = ref<typeof DownloadVaultTemplateDialog>();
const displayingRecoveryKey = ref(false);
const displayRecoveryKeyDialog = ref<typeof DisplayRecoveryKeyDialog>();
const archivingVault = ref(false);
const archiveVaultDialog = ref<typeof ArchiveVaultDialog>();
const recoveringVault = ref(false);
const recoverVaultDialog = ref<typeof RecoverVaultDialog>();
const vault = ref<VaultDto>();
const vaultFormat8 = ref<VaultFormat8>();
const uvfVault = ref<UniversalVaultFormat>();
const members = ref<Record<string, MemberDto>>({});
const membersRequiringAccessGrant = ref<(MemberDto & UserDto)[]>([]);
const trusts = ref<TrustDto[]>([]);
const pendingRoleUpdate = ref<{ member: MemberDto, role: VaultRole, rewrapsKeys: boolean, untrusted: boolean }>();
const roleUpdateConfirmDialog = ref<typeof ConfirmDialog>();
const claimVaultOwnershipDialog = ref<typeof ClaimVaultOwnershipDialog>();
const claimingVaultOwnership = ref(false);
const me = ref<UserDto>();
const grantingEmergencyAccess = ref(false);
const grantEmergencyAccessDialog = ref<typeof GrantEmergencyAccessDialog>();

const vaultRecoveryRequired = ref<boolean>(false);
const vaultRollbackDetected = ref<boolean>(false);

const isLegacyVault = computed(() => vault.value?.authPublicKey !== undefined);
const licenseViolated = computed(() => license.value?.isViolated() ?? false);
const canToggleArchive = computed(() => (props.vaultRole === 'OWNER' || props.isAdmin) && !isLegacyVault.value);
const ownsVault = computed(() => vault.value !== undefined && props.vaultRole === 'OWNER' && !isLegacyVault.value);
const canManageVault = computed(() => ownsVault.value && !licenseViolated.value && !vaultRecoveryRequired.value && (vaultFormat8.value !== undefined || uvfVault.value !== undefined));
const canEditVaultMetadata = computed(() => ownsVault.value && (licenseViolated.value || (!vaultRecoveryRequired.value && !vault.value?.archived)));
const canDownloadVaultTemplate = computed(() => canManageVault.value);
const canUpdatePermissions = computed(() => canManageVault.value && !vault.value?.archived);
const canShowRecoveryKey = computed(() => canManageVault.value && (vaultFormat8.value !== undefined || (!vault.value?.archived && !!uvfVault.value?.recoveryKey.privateKey)));
const canAddMembers = computed(() => !vault.value?.archived && !licenseViolated.value);
const requiringAccessGrantIds = computed(() => new Set(membersRequiringAccessGrant.value.map(m => m.id)));
// members is loaded once; someone who completed setup since then already shows up in the requiring list
const membersWaitingForSetup = computed(() => Object.values(members.value).filter(m => m.type === 'USER' && !m.ecdhPublicKey && m.id !== me.value?.id && !requiringAccessGrantIds.value.has(m.id)));
const showsUnconfirmedMembers = computed(() => ownsVault.value && !licenseViolated.value && !vaultRecoveryRequired.value && !vault.value?.archived);
// the grant list carries the effective role (e.g. owner via a group); the role menu shows and changes the direct one, like for confirmed members
const unconfirmedMembers = computed(() => showsUnconfirmedMembers.value ? [
  ...membersRequiringAccessGrant.value.filter(member => members.value[member.id] !== undefined).map(member => ({ member: { ...member, vaultRole: members.value[member.id].vaultRole }, waitingForSetup: false })),
  ...membersWaitingForSetup.value.map(member => ({ member, waitingForSetup: true })),
] : []);
const groupUserIds = ref<Record<string, string[]>>({});
const unconfirmedCountByGroup = computed(() => R.mapValues(groupUserIds.value, ids => ids.filter(id => requiringAccessGrantIds.value.has(id)).length));
// users without keys cannot be confirmed yet, so only users with keys that need no grant count as confirmed
const confirmedCountByGroup = computed(() => R.mapValues(groupUserIds.value, (ids, groupId) => ids.length - (unconfirmedCountByGroup.value[groupId] ?? 0)));
// a group is listed as unconfirmed as long as some of its members can be confirmed; members who still need to sign in are left out, as the owner cannot act on them
const unconfirmedGroups = computed(() => showsUnconfirmedMembers.value
  ? Object.values(members.value).filter((m): m is GroupDto & MemberDto => m.type === 'GROUP').filter(g => (unconfirmedCountByGroup.value[g.id] ?? 0) > 0)
  : []);
// ...and as confirmed unless none of its members is confirmed yet; then its unconfirmed row carries the remove button
const onlyUnconfirmedGroupIds = computed(() => new Set(unconfirmedGroups.value.filter(g => confirmedCountByGroup.value[g.id] === 0).map(g => g.id)));
const confirmedMembers = computed(() => {
  const unconfirmedIds = new Set(unconfirmedMembers.value.map(u => u.member.id));
  return Object.values(members.value).filter(m => !unconfirmedIds.has(m.id) && !onlyUnconfirmedGroupIds.value.has(m.id));
});
const canConfirm = computed(() => canUpdatePermissions.value && membersRequiringAccessGrant.value.length > 0);
const unconfirmedRowCount = computed(() => unconfirmedMembers.value.length + unconfirmedGroups.value.length);
// the confirm button may also cover users not listed, e.g. group members who completed setup after the group counts were loaded
const hasUnconfirmed = computed(() => unconfirmedRowCount.value > 0 || canConfirm.value);
const addPreview = ref<AuthorityDto>();
const addMemberInputId = useId();

defineExpose({
  canEditVaultMetadata,
  canDownloadVaultTemplate,
  showEditVaultMetadataDialog,
  showDownloadVaultTemplateDialog
});

const emergencyKeyShareAuthorities = ref<Record<string, AuthorityDto>>({});

const hasEmergencyKeys = computed(() => Object.keys(vault.value?.emergencyKeyShares ?? {}).length > 0 );

onMounted(fetchData);

async function fetchData() {
  onFetchError.value = undefined;
  try {
    // only assign the vault once all succeeded, as the template shows fetch errors only while it is undefined
    [vault.value, settings.value, entitlements.value] = await Promise.all([backend.vaults.get(props.vaultId), backend.settings.get(), licenseEntitlements.get()]);

    if (vault.value && Object.keys(vault.value.emergencyKeyShares).length > 0) {
      const authorities = await backend.authorities.listSome(Object.keys(vault.value.emergencyKeyShares));
      emergencyKeyShareAuthorities.value = R.indexBy(authorities, a => a.id);
    }

    me.value = await userdata.me;
    license.value = await backend.license.getUserInfo();
    if (props.vaultRole == 'OWNER') {
      await fetchOwnerData();
    }
  } catch (error) {
    console.error('Fetching data failed.', error);
    onFetchError.value = error instanceof Error ? error : new Error('Unknown Error');
  }
}

async function fetchOwnerData() {
  if (!vault.value) {
    throw new Error('Vault not initialized.');
  }
  // also called after claiming ownership or recovering the vault, so a previous failure must not stay visible
  onFetchError.value = undefined;
  vaultRollbackDetected.value = false;
  try {
    const loadedMembers = await backend.vaults.getMembers(props.vaultId);
    await refreshTrusts();
    // load the requiring list first, otherwise members still waiting for access would briefly show up as having access
    await refreshUsersRequiringAccessGrant();
    members.value = R.indexBy(loadedMembers, m => m.id);
    void refreshGroupUsers(Object.values(members.value).filter(m => m.type === 'GROUP').map(m => m.id));
    vaultRecoveryRequired.value = false;
    const vaultKeys = await unwrapVaultKeys(vault.value);
    if (vaultKeys instanceof UniversalVaultFormat) {
      uvfVault.value = vaultKeys;
    } else if (vaultKeys instanceof VaultFormat8) {
      vaultFormat8.value = vaultKeys;
    }
  } catch (error) {
    if (error instanceof ForbiddenError) {
      vaultRecoveryRequired.value = true;
    } else if (error instanceof PaymentRequiredError) {
      //refetch license
      await refreshLicense();
    } else if (error instanceof UnsupportedVaultFormatError) {
      console.error('Vault format not supported.', error);
      onFetchError.value = new UnsupportedVaultFormatError(t('vaultDetails.error.unsupportedVaultFormat'));
    } else if (error instanceof VaultRollbackError) {
      console.error('Vault metadata rejected.', error);
      vaultRollbackDetected.value = true;
    } else {
      console.error('Retrieving ownership failed.', error);
      onFetchError.value = error instanceof Error ? error : new Error('Unknown Error');
    }
  }
}
const emergencyAccessMembers = computed(() =>
  Object.keys(vault.value?.emergencyKeyShares ?? {})
);
const emergencyAccessAction = computed(() => {
  if (!canUpdatePermissions.value || !entitlements.value?.emergencyAccessEnabled || !settings.value?.enableEmergencyAccess) {
    return undefined;
  } else if (!hasEmergencyKeys.value) {
    return 'setUp';
  } else if (emergencyAccessMembers.value.length < (vault.value?.requiredEmergencyKeyShares ?? 0)) {
    return 'fix';
  } else {
    return undefined;
  }
});
const hasActionRows = computed(() => canShowRecoveryKey.value || emergencyAccessAction.value !== undefined || canToggleArchive.value);
const hasActions = computed(() => isLegacyVault.value || (vaultRecoveryRequired.value && !licenseViolated.value) || hasActionRows.value);

async function provedOwnership(keys: VaultFormat8, ownerKeyPair: CryptoKeyPair) {
  onClaimOwnershipError.value = undefined;
  if (!me.value) {
    throw new Error('illegal state.');
  }

  const header: JWTHeader = { alg: 'ES384', typ: 'JWT', b64: true };
  const now = Math.floor(Date.now() / 1000); // seconds since epoch in UTC
  const expire = now + 10;
  const payload = { sub: me.value.id, vaultId: props.vaultId.toLocaleLowerCase(), iat: now, nbf: now, exp: expire };
  const proof = await JWT.build(header, payload, ownerKeyPair.privateKey);
  try {
    vault.value = await backend.vaults.claimOwnership(props.vaultId, proof);
  } catch (error) {
    console.error('Failed to claim ownership of vault.', error);
    onClaimOwnershipError.value = error instanceof Error ? error : new Error('Unknown Error');
    return;
  }

  const myPublicKey = await userdata.ecdhPublicKey;
  const vaultKeyJwe = keys.encryptForUser(myPublicKey);
  try {
    await backend.vaults.grantAccess(props.vaultId, { userId: me.value.id, token: await vaultKeyJwe });
  } catch (error) {
    if (error instanceof ConflictError) {
      console.debug('User already member of this vault.');
    } else {
      console.error('Failed to grant access to self.', error);
      onClaimOwnershipError.value = error instanceof Error ? error : new Error('Unknown Error');
    }
  }

  refreshVault(vault.value);
  await fetchOwnerData();
}

// only shown while some members can be confirmed; members who still need to sign in count in neither number
function groupConfirmationText(group: GroupDto & MemberDto) {
  const usersWithKeys = groupUserIds.value[group.id];
  const unconfirmedUsers = unconfirmedCountByGroup.value[group.id] ?? 0;
  if (!showsUnconfirmedMembers.value || usersWithKeys === undefined || unconfirmedUsers === 0) {
    return '';
  }
  return t('vaultDetails.confirmedMembers.groupConfirmed', [usersWithKeys.length - unconfirmedUsers, usersWithKeys.length]);
}

// concurrent adds and removes may answer out of order; only the latest request may update the list
let requiringAccessGrantSeq = 0;
async function refreshUsersRequiringAccessGrant() {
  const seq = ++requiringAccessGrantSeq;
  const users = await backend.vaults.getUsersRequiringAccessGrant(props.vaultId);
  if (seq === requiringAccessGrantSeq) {
    membersRequiringAccessGrant.value = users;
  }
}

// the group counts are a hint only: callers don't await them, so they load next to the vault keys; never rejects, a failed group just shows no counts
async function refreshGroupUsers(groupIds: string[]) {
  const results = await Promise.allSettled(groupIds.map(async groupId => {
    const group = members.value[groupId];
    const users = await backend.vaults.previewEffectiveUsers(props.vaultId, { [groupId]: group.vaultRole }, false);
    return [groupId, users.map(u => u.id)] as const;
  }));
  for (const result of results) {
    if (result.status === 'rejected') {
      console.error('Resolving group members failed.', result.reason);
    } else {
      const [groupId, userIds] = result.value;
      if (members.value[groupId] !== undefined) {
        groupUserIds.value = { ...groupUserIds.value, [groupId]: userIds };
      }
    }
  }
}

async function addAuthority(authority: AuthorityDto) {
  onAddUserError.value = undefined;

  try {
    await addAuthorityBackend(authority);
    try {
      // load the requiring list first, otherwise a user with keys would briefly show up as having access
      await refreshUsersRequiringAccessGrant();
    } finally {
      // the member exists on the server now, so list it even if the refresh failed
      const addedMember: MemberDto = {
        ...authority,
        vaultRole: 'MEMBER'
      };
      members.value[authority.id] = addedMember;
      if (authority.type === 'GROUP') {
        void refreshGroupUsers([authority.id]);
      }
    }
  } catch (error) {
    //even if error instanceof NotFoundError, it is not expected from user perspective
    console.error('Adding member failed.', error);
    onAddUserError.value = error instanceof Error ? error : new Error('Unknown Error');
  }
}

async function addAuthorityBackend(authority: AuthorityDto) {
  try {
    switch (authority.type) {
      case 'USER':
        await backend.vaults.addUser(props.vaultId, authority.id);
        break;
      case 'GROUP':
        await backend.vaults.addGroup(props.vaultId, authority.id);
        break;
    }
  } catch (error) {
    if (! (error instanceof ConflictError)) {
      //backend is already up to date
      throw error;
    }
  }
}

async function showClaimOwnershipDialog() {
  claimingVaultOwnership.value = true;
  nextTick(() => claimVaultOwnershipDialog.value?.show());
}

function showGrantPermissionDialog() {
  grantingPermission.value = true;
  nextTick(() => grantPermissionDialog.value?.show());
}

function showEditVaultMetadataDialog() {
  editingVaultMetadata.value = true;
  nextTick(() => editVaultMetadataDialog.value?.show());
}

function showDownloadVaultTemplateDialog() {
  downloadingVaultTemplate.value = true;
  nextTick(() => downloadVaultTemplateDialog.value?.show());
}

function showDisplayRecoveryKeyDialog() {
  displayingRecoveryKey.value = true;
  const recoveryKey: Promise<string> = uvfVault.value?.recoveryKey.createRecoveryKey()
    ?? vaultFormat8.value?.createRecoveryKey()
    ?? Promise.reject('No private key material present');
  nextTick(() => displayRecoveryKeyDialog.value?.show(recoveryKey));
}

function showGrantEmergencyAccessDialog() {
  grantingEmergencyAccess.value = true;
  nextTick(() => grantEmergencyAccessDialog.value?.show?.());
}

function showArchiveVaultDialog() {
  archivingVault.value = true;
  nextTick(() => archiveVaultDialog.value?.show());
}

async function reactivateVault() {
  onReactivateError.value = undefined;
  try {
    const vaultDto = await backend.vaults.setArchived(props.vaultId, false);
    refreshVault(vaultDto);
  } catch (error) {
    console.error('Reactivating vault failed.', error);
    onReactivateError.value = error instanceof Error ? error : new Error('Unknown Error');
    return;
  }
  await refreshLicense();
}

function showRecoverVaultDialog() {
  recoveringVault.value = true;
  nextTick(() => recoverVaultDialog.value?.show());
}

function permissionGranted() {
  for (const user of membersRequiringAccessGrant.value) {
    const member = members.value[user.id];
    if (member?.type === 'USER') {
      members.value[user.id] = { ...member, ecdhPublicKey: user.ecdhPublicKey, ecdsaPublicKey: user.ecdsaPublicKey };
    }
  }
  membersRequiringAccessGrant.value = [];
  // members added while the dialog was open are not covered by the grant
  refreshUsersRequiringAccessGrant().catch(error => console.error('Refreshing members requiring access grant failed.', error));
}

async function refreshTrusts() {
  trusts.value = await backend.trust.listTrusted();
}

async function refreshLicense() {
  license.value = await backend.license.getUserInfo();
  emit('licenseStatusUpdated', license.value);
}

function refreshVault(updatedVault: VaultDto) {
  vault.value = updatedVault;
  emit('vaultUpdated', updatedVault);
}

async function searchAuthority(query: string): Promise<AuthorityDto[]> {
  return (await backend.authorities.search(query, true))
    .filter(authority => !members.value[authority.id])
    .sort((a, b) => a.name.localeCompare(b.name));
}

// unconfirmed members get their keys only through the confirm step, which then applies their new role
function roleUpdateRewrapsKeys(member: MemberDto) {
  return !!uvfVault.value && member.type == 'USER' && !!member.ecdhPublicKey && !requiringAccessGrantIds.value.has(member.id);
}

async function requestUpdateMemberRole(member: MemberDto, role: VaultRole) {
  // changing the role of a confirmed UVF vault member re-wraps the vault key (and, for owners, the recovery key) to their
  // current public key, so additionally warn if their identity has not been verified. The update applies this very
  // decision, as a list refresh while the dialog is open may change whether the member counts as confirmed:
  const rewrapsKeys = roleUpdateRewrapsKeys(member);
  const untrusted = rewrapsKeys && member.type == 'USER' && await wot.computeTrustLevel(member, trusts.value) === -1;
  pendingRoleUpdate.value = { member, role, rewrapsKeys, untrusted };
  nextTick(() => roleUpdateConfirmDialog.value?.show());
}

async function confirmPendingRoleUpdate() {
  if (pendingRoleUpdate.value) {
    await updateMemberRole(pendingRoleUpdate.value.member, pendingRoleUpdate.value.role, pendingRoleUpdate.value.rewrapsKeys);
  }
}

async function updateMemberRole(member: MemberDto, role: VaultRole, rewrapsKeys: boolean) {
  delete onUpdateVaultMembershipError.value[member.id];
  try {
    switch (member.type) {
      case 'USER':
        await backend.vaults.addUser(props.vaultId, member.id, role);    
        break;
      case 'GROUP':
        await backend.vaults.addGroup(props.vaultId, member.id, role);
        break;
    }
    const updatedMember = members.value[member.id];
    if (updatedMember) {
      updatedMember.vaultRole = role;
    }
    if (rewrapsKeys && uvfVault.value && member.type == 'USER' && member.ecdhPublicKey) {
      const includeOwnerKeys = role == 'OWNER';
      const updatedAccessToken = await uvfVault.value.encryptForUser(base64.decode(member.ecdhPublicKey) as Uint8Array<ArrayBuffer>, includeOwnerKeys);
      await backend.vaults.grantAccess(props.vaultId, { userId: member.id, token: updatedAccessToken });
    }
    // the confirm step wraps the keys according to the (effective) roles in this list, which the update may have changed, also for group members
    await refreshUsersRequiringAccessGrant();
  } catch (error) {
    console.error('Updating member role failed.', error);
    //404 not expected from user perspective
    onUpdateVaultMembershipError.value[member.id] = error instanceof Error ? error : new Error('Unknown Error');
  }
}

async function removeMember(memberId: string) {
  delete onUpdateVaultMembershipError.value[memberId];
  try {
    await backend.vaults.removeAuthority(props.vaultId, memberId);
    delete members.value[memberId];
    delete groupUserIds.value[memberId];
    if (!licenseViolated.value) {
      await refreshUsersRequiringAccessGrant();
    } else {
      await refreshLicense();
    }
  } catch (error) {
    console.error('Removing member access failed.', error);
    //404 not expected from user perspective
    onUpdateVaultMembershipError.value[memberId] = error instanceof Error ? error : new Error('Unknown Error');
  }
}

</script>
