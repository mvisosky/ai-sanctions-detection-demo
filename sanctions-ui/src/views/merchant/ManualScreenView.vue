<script setup lang="ts">
import { ref } from 'vue';
import { useRouter } from 'vue-router';
import { ScanSearch, UploadCloud, Ship, FileText, ShieldAlert, CheckCircle2 } from 'lucide-vue-next';
import { apiClient } from '@/api/client';
import type { DocumentScreeningResult, ManualScreeningResult } from '@/types/compliance';
import StatusPill from '@/components/StatusPill.vue';

const router = useRouter();

const partyName = ref('');
const entityType = ref<'PERSON' | 'ORGANIZATION' | 'VESSEL'>('ORGANIZATION');
const countryCode = ref('AE');
const city = ref('Dubai');
const dateOfBirth = ref('');
const idNumber = ref('');
const vesselImo = ref('');
const orderValueUsd = ref<number>(15000);

const screeningLoading = ref(false);
const manualResult = ref<ManualScreeningResult | null>(null);

const docLoading = ref(false);
const docResult = ref<DocumentScreeningResult | null>(null);
const selectedFileName = ref<string>('');

async function handleManualScreen() {
  if (!partyName.value.trim()) return;
  screeningLoading.value = true;
  try {
    manualResult.value = await apiClient.runManualScreen({
      partyName: partyName.value.trim(),
      entityType: entityType.value,
      countryCode: countryCode.value,
      city: city.value,
      dateOfBirth: dateOfBirth.value || undefined,
      idNumber: idNumber.value || undefined,
      vesselImo: vesselImo.value || undefined,
      orderValueUsd: orderValueUsd.value,
    });
  } finally {
    screeningLoading.value = false;
  }
}

function loadPreset(preset: 'horizon' | 'crimea' | 'vessel') {
  if (preset === 'horizon') {
    partyName.value = 'Al-Noor Horizon Trading FZE';
    entityType.value = 'ORGANIZATION';
    countryCode.value = 'AE';
    city.value = 'Dubai';
    vesselImo.value = '';
  } else if (preset === 'crimea') {
    partyName.value = 'Black Sea Marine Logistics';
    entityType.value = 'ORGANIZATION';
    countryCode.value = 'UA';
    city.value = 'Sevastopol';
    vesselImo.value = '';
  } else {
    partyName.value = 'M/V BALTIC STAR';
    entityType.value = 'VESSEL';
    countryCode.value = 'PA';
    city.value = 'Panama City';
    vesselImo.value = 'IMO 9321483';
  }
}

async function handleFileUpload(event: Event) {
  const target = event.target as HTMLInputElement;
  const file = target.files?.[0];
  if (!file) return;
  selectedFileName.value = file.name;
  docLoading.value = true;
  try {
    docResult.value = await apiClient.screenTradeDocument(file);
  } finally {
    docLoading.value = false;
  }
}

async function runSamplePdfDemo() {
  const sampleFile = new File(['sample pdf content'], 'Commercial_Invoice_BoL_9042.pdf', {
    type: 'application/pdf',
  });
  selectedFileName.value = sampleFile.name;
  docLoading.value = true;
  try {
    docResult.value = await apiClient.screenTradeDocument(sampleFile);
  } finally {
    docLoading.value = false;
  }
}
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Ad-Hoc Party, Vessel IMO & Trade Document Screening</h1>
        <p class="page-subtitle">
          Run instant deterministic Stage 0–2 checks (including OFAC 50% ownership & IMO checksum) or extract & batch-screen PDF Commercial Invoices and Bills of Lading.
        </p>
      </div>
    </div>

    <div class="grid-2">
      <!-- Ad-Hoc Party / Vessel IMO Screening -->
      <div class="card">
        <div class="card-header">
          <h2 class="card-title flex-row"><ScanSearch :size="17" /> Ad-Hoc Party / Vessel Screen</h2>
          <div class="flex-row">
            <button type="button" class="btn btn-sm btn-secondary" @click="loadPreset('horizon')">Dubai Hub Preset</button>
            <button type="button" class="btn btn-sm btn-secondary" @click="loadPreset('crimea')">Crimea Block</button>
            <button type="button" class="btn btn-sm btn-secondary" @click="loadPreset('vessel')">Vessel IMO</button>
          </div>
        </div>

        <form class="stack-sm" @submit.prevent="handleManualScreen">
          <div class="field">
            <label class="field-label" for="party-name">Party / Entity / Vessel Name</label>
            <input id="party-name" v-model="partyName" class="input" placeholder="e.g. Al-Noor Horizon Trading FZE" required />
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="entity-type">Entity Schema</label>
              <select id="entity-type" v-model="entityType" class="select">
                <option value="ORGANIZATION">Organization / Company</option>
                <option value="PERSON">Individual Person</option>
                <option value="VESSEL">Maritime Vessel</option>
              </select>
            </div>
            <div class="field">
              <label class="field-label" for="country-code">ISO-2 Country Code</label>
              <input id="country-code" v-model="countryCode" class="input mono" maxlength="2" placeholder="AE" required />
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="city">City / Port / Region</label>
              <input id="city" v-model="city" class="input" placeholder="Dubai / Sevastopol" />
            </div>
            <div class="field">
              <label class="field-label" for="vessel-imo">Vessel IMO (7-digit checksum)</label>
              <input id="vessel-imo" v-model="vesselImo" class="input mono" placeholder="IMO 9321483" />
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="dob">Date of Birth (Optional)</label>
              <input id="dob" v-model="dateOfBirth" class="input mono" placeholder="YYYY-MM-DD" />
            </div>
            <div class="field">
              <label class="field-label" for="id-num">Tax / Passport / LEI</label>
              <input id="id-num" v-model="idNumber" class="input mono" placeholder="Optional unique identifier" />
            </div>
          </div>

          <button type="submit" class="btn btn-primary" :disabled="screeningLoading">
            <ScanSearch :size="15" />
            <span>{{ screeningLoading ? 'Screening...' : 'Run Two-Stage Screen' }}</span>
          </button>
        </form>

        <!-- Ad-Hoc Screening Result -->
        <div v-if="manualResult" class="result-panel stack-sm">
          <div class="flex-between flex-wrap">
            <div class="flex-row">
              <StatusPill :value="manualResult.status" />
              <StatusPill :value="manualResult.transshipmentRisk" :label="`Transshipment: ${manualResult.transshipmentRisk}`" />
              <span v-if="manualResult.imoChecksumValid !== undefined" class="pill" :class="manualResult.imoChecksumValid ? 'pill-auto-cleared' : 'pill-danger'">
                <Ship :size="12" />
                IMO Checksum: {{ manualResult.imoChecksumValid ? 'VALID' : 'INVALID' }}
              </span>
            </div>
            <span class="text-xs mono text-muted">{{ manualResult.durationMs }}ms · {{ manualResult.datasetVersionId }}</span>
          </div>

          <div v-if="manualResult.territoryBlocked" class="banner banner-danger">
            <ShieldAlert :size="16" />
            <span><strong>Stage 0 Territory Block:</strong> {{ manualResult.territoryBlocked }}</span>
          </div>

          <div v-if="manualResult.fiftyPercentAggregateOwnershipPct" class="banner banner-warning">
            <ShieldAlert :size="16" />
            <span>
              <strong>OFAC 50% Rule Alert:</strong> Aggregate sanctioned ownership is
              <strong>{{ manualResult.fiftyPercentAggregateOwnershipPct }}%</strong> (&ge; 50% blocked by operation of law).
            </span>
          </div>

          <div v-if="manualResult.topMatches.length > 0" class="stack-sm">
            <div v-for="m in manualResult.topMatches" :key="m.canonicalId" class="match-box">
              <div class="flex-between">
                <span class="font-bold">{{ m.caption }}</span>
                <span class="pill pill-danger mono">{{ m.finalScore.toFixed(2) }}</span>
              </div>
              <div class="flex-row flex-wrap text-xs text-muted" style="margin-top: 4px">
                <StatusPill :value="m.programTier" />
                <span class="mono">{{ m.canonicalId }}</span>
                <span>{{ m.datasets.join(', ') }}</span>
              </div>
              <div
                v-if="m.matchReasons.length > 0"
                class="text-xs text-muted"
                style="margin-top: 4px"
                data-testid="match-reasons"
              >
                Matched "{{ m.matchedAlias }}": {{ m.matchReasons.join(' · ') }}
              </div>
            </div>
          </div>
          <div v-if="manualResult.status === 'HELD' || manualResult.status === 'BLOCKED_TERRITORY'" class="flex-between" style="margin-top: 6px">
            <span class="text-xs text-muted">Flagged hit recorded in immutable audit log & added to Held Orders Queue.</span>
            <button type="button" class="btn btn-sm btn-secondary" @click="router.push('/cases')">
              View in Held Orders Queue →
            </button>
          </div>
          <div v-else-if="manualResult.status === 'CLEAR'" class="banner banner-success">
            <CheckCircle2 :size="16" />
            <span>No sanctions hits above threshold. Recorded to immutable audit log.</span>
          </div>
        </div>
      </div>

      <!-- PDF Commercial Invoice / Bill of Lading Upload Panel -->
      <div class="card">
        <div class="card-header">
          <h2 class="card-title flex-row"><FileText :size="17" /> Trade Document PDF Screening</h2>
          <button type="button" class="btn btn-sm btn-secondary" @click="runSamplePdfDemo">
            Test Sample Invoice PDF
          </button>
        </div>

        <label class="dropzone">
          <UploadCloud :size="28" style="color: var(--brand-primary)" />
          <div class="font-semibold">Upload Commercial Invoice or Bill of Lading (PDF)</div>
          <div class="text-xs text-muted">
            Extracts Shipper, Consignee, Notify Party & Vessel IMO with page-level citations via PDFBox.
          </div>
          <input type="file" accept=".pdf,application/pdf" style="display: none" @change="handleFileUpload" />
          <span v-if="selectedFileName" class="pill pill-info" style="margin-top: 6px">{{ selectedFileName }}</span>
        </label>

        <div v-if="docLoading" class="text-sm text-muted" style="margin-top: 14px">
          Extracting trade parties & running batch screening...
        </div>

        <div v-if="docResult" class="stack-sm" style="margin-top: 16px">
          <div class="flex-between">
            <span class="font-semibold text-sm">{{ docResult.fileName }}</span>
            <span class="pill pill-neutral mono text-xs">
              {{ docResult.documentType }} · {{ docResult.pageCount }} pages
            </span>
          </div>

          <div v-for="(party, idx) in docResult.extractedParties" :key="idx" class="match-box">
            <div class="flex-between flex-wrap">
              <div class="flex-row">
                <span class="pill pill-neutral text-xs">{{ party.role }}</span>
                <span class="font-semibold">{{ party.name }}</span>
                <span class="mono text-xs text-muted">({{ party.countryCode }})</span>
              </div>
              <div class="flex-row">
                <span class="mono text-xs">{{ party.score.toFixed(2) }}</span>
                <StatusPill :value="party.screeningStatus" />
              </div>
            </div>
            <div v-if="party.matchedEntity" class="text-xs" style="color: var(--danger); margin-top: 4px; font-weight: 600">
              Match: {{ party.matchedEntity }}
            </div>
            <div class="text-xs mono text-muted" style="margin-top: 6px">
              Page {{ party.pageNumber }} citation: "{{ party.excerpt }}"
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.result-panel {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid var(--border-subtle);
}

.match-box {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}

.dropzone {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  gap: 6px;
  padding: 28px 18px;
  border: 2px dashed var(--border-strong);
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.dropzone:hover {
  border-color: var(--brand-primary);
  background: var(--brand-soft);
}
</style>
