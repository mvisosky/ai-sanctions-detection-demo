<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ArrowLeft, KeyRound, Globe, Save, Plus, CheckCircle2 } from 'lucide-vue-next';
import { useAdminStore } from '@/stores/adminStore';
import type { TenantRole } from '@/types/compliance';

const route = useRoute();
const router = useRouter();
const adminStore = useAdminStore();

const tenantId = String(route.params.id || '');

const displayName = ref('');
const issuerUri = ref('');
const clientId = ref('');
const clientSecret = ref('');
const groupClaimName = ref('groups');
const groupRoleJson = ref('{}');
const ssoEnforced = ref(false);
const enabled = ref(true);

const newDomain = ref('');
const saveMessage = ref<string | null>(null);
const jsonError = ref<string | null>(null);

onMounted(async () => {
  const cfg = await adminStore.fetchTenantOidc(tenantId);
  displayName.value = cfg.displayName;
  issuerUri.value = cfg.issuerUri;
  clientId.value = cfg.clientId;
  groupClaimName.value = cfg.groupClaimName;
  groupRoleJson.value = JSON.stringify(cfg.groupRoleMap, null, 2);
  ssoEnforced.value = cfg.ssoEnforced;
  enabled.value = cfg.enabled;
});

async function handleSaveOidc() {
  saveMessage.value = null;
  jsonError.value = null;

  let parsedMap: Record<string, TenantRole>;
  try {
    parsedMap = JSON.parse(groupRoleJson.value) as Record<string, TenantRole>;
  } catch {
    jsonError.value = 'Group-to-Role mapping must be valid JSON (e.g. { "compliance-admins": "TENANT_ADMIN" }).';
    return;
  }

  await adminStore.saveTenantOidc(tenantId, {
    displayName: displayName.value.trim(),
    issuerUri: issuerUri.value.trim(),
    clientId: clientId.value.trim(),
    clientSecret: clientSecret.value.trim() || undefined,
    groupClaimName: groupClaimName.value.trim(),
    groupRoleMap: parsedMap,
    ssoEnforced: ssoEnforced.value,
    enabled: enabled.value,
  });

  clientSecret.value = '';
  saveMessage.value = 'Per-tenant OIDC configuration saved (client secret envelope-encrypted via KMS).';
}

async function handleAddDomain() {
  if (!newDomain.value.trim()) return;
  await adminStore.addDomain(tenantId, newDomain.value.trim());
  newDomain.value = '';
}
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <button type="button" class="btn btn-ghost btn-sm" style="margin-bottom: 6px; padding-left: 0" @click="router.push('/admin/tenants')">
          <ArrowLeft :size="14" />
          <span>Back to Tenants</span>
        </button>
        <h1 class="page-title">Tenant OIDC SSO & Verified Corporate Domains</h1>
        <p class="page-subtitle mono">Tenant ID: {{ tenantId }}</p>
      </div>
    </div>

    <div v-if="saveMessage" class="banner banner-success">
      <CheckCircle2 :size="16" />
      <span>{{ saveMessage }}</span>
    </div>

    <div class="grid-2">
      <!-- Per-Tenant OIDC Provider Configuration Form -->
      <div class="card">
        <div class="card-header">
          <h2 class="card-title flex-row"><KeyRound :size="17" /> OIDC Identity Provider Settings</h2>
          <span class="pill" :class="ssoEnforced ? 'pill-auto-cleared' : 'pill-neutral'">
            {{ ssoEnforced ? 'SSO ENFORCED' : 'OPTIONAL' }}
          </span>
        </div>

        <form class="stack-sm" @submit.prevent="handleSaveOidc">
          <div class="field">
            <label class="field-label" for="oidc-display">Provider Display Name</label>
            <input id="oidc-display" v-model="displayName" class="input" placeholder="Okta Enterprise OIDC" required />
          </div>

          <div class="field">
            <label class="field-label" for="oidc-issuer">OIDC Issuer URI</label>
            <input
              id="oidc-issuer"
              v-model="issuerUri"
              class="input mono"
              placeholder="https://corp.okta.com/oauth2/default"
              required
            />
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="oidc-client-id">Client ID</label>
              <input id="oidc-client-id" v-model="clientId" class="input mono" required />
            </div>
            <div class="field">
              <label class="field-label" for="oidc-secret">Client Secret (KMS Envelope Encrypted)</label>
              <input
                id="oidc-secret"
                v-model="clientSecret"
                type="password"
                class="input mono"
                :placeholder="adminStore.activeOidcConfig?.clientSecretMasked || 'Enter new secret'"
              />
            </div>
          </div>

          <div class="field">
            <label class="field-label" for="oidc-claim">Groups Claim Name</label>
            <input id="oidc-claim" v-model="groupClaimName" class="input mono" placeholder="groups" />
          </div>

          <div class="field">
            <label class="field-label" for="oidc-map">Group-to-Role JSON Mapping</label>
            <textarea id="oidc-map" v-model="groupRoleJson" class="textarea mono" rows="6"></textarea>
            <span class="field-hint">
              Supported roles: <code>TENANT_ADMIN</code>, <code>COMPLIANCE_LEAD</code>, <code>ANALYST</code>, <code>READ_ONLY</code>.
            </span>
          </div>

          <div v-if="jsonError" class="banner banner-danger">{{ jsonError }}</div>

          <div class="flex-row flex-wrap" style="gap: 18px; margin-bottom: 10px">
            <label class="flex-row" style="cursor: pointer">
              <input v-model="ssoEnforced" type="checkbox" />
              <span class="text-sm font-semibold">Enforce SSO (`ssoEnforced`)</span>
            </label>
            <label class="flex-row" style="cursor: pointer">
              <input v-model="enabled" type="checkbox" />
              <span class="text-sm font-semibold">Provider Enabled</span>
            </label>
          </div>

          <button type="submit" class="btn btn-primary">
            <Save :size="15" />
            <span>Save OIDC Configuration</span>
          </button>
        </form>
      </div>

      <!-- Verified Corporate Domains Manager (Home Realm Discovery) -->
      <div class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><Globe :size="17" /> Verified Domains (Home Realm Discovery)</h2>
        </div>

        <p class="text-sm text-secondary" style="margin: 0">
          Emails matching verified domains automatically route to this tenant's OIDC provider on <code>/login</code> and trigger corporate domain-collision protection on <code>/signup</code>.
        </p>

        <form class="flex-row" @submit.prevent="handleAddDomain">
          <input
            v-model="newDomain"
            type="text"
            class="input mono"
            placeholder="e.g. subsid.acmeglobal.com"
            required
          />
          <button type="submit" class="btn btn-primary">
            <Plus :size="15" />
            <span>Add Domain</span>
          </button>
        </form>

        <div class="stack-sm">
          <div
            v-for="d in adminStore.activeOidcConfig?.verifiedDomains || []"
            :key="d.domain"
            class="domain-row"
          >
            <div class="flex-between">
              <span class="font-bold mono">{{ d.domain }}</span>
              <span class="pill" :class="d.verified ? 'pill-auto-cleared' : 'pill-warning'">
                {{ d.verified ? 'DNS VERIFIED' : 'PENDING TXT' }}
              </span>
            </div>
            <div class="text-xs mono text-muted" style="margin-top: 4px">
              TXT Record: {{ d.dnsTxtToken }}
            </div>
          </div>
          <div v-if="(adminStore.activeOidcConfig?.verifiedDomains || []).length === 0" class="text-sm text-muted">
            No corporate domains registered yet.
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.domain-row {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}
</style>
