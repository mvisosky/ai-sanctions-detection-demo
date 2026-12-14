import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createRouter, createMemoryHistory } from 'vue-router';
import CaseDetailView from '@/views/merchant/CaseDetailView.vue';

function createTestRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/cases', component: { template: '<div>Queue</div>' } },
      { path: '/cases/:id', component: CaseDetailView },
    ],
  });
}

describe('CaseDetailView — Citation Rendering & Mandatory Rationale Enforcement', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
  });

  it('renders verified citation pills, toolCallId, sourceJsonPath, verbatim excerpt, hardExclusion badge, and Shadow Mode notice', async () => {
    const router = createTestRouter();
    await router.push('/cases/CASE-2026-9041');
    await router.isReady();

    const wrapper = mount(CaseDetailView, {
      global: { plugins: [createPinia(), router] },
    });
    await flushPromises();

    expect(wrapper.find('[data-testid="shadow-mode-notice"]').exists()).toBe(true);
    expect(wrapper.get('[data-testid="citation-verifier-status"]').text()).toContain('CITATIONS VERIFIED');

    const citations = wrapper.findAll('[data-testid="citation-pill"]');
    expect(citations.length).toBeGreaterThanOrEqual(2);
    expect(wrapper.findAll('[data-testid="hard-exclusion-badge"]').length).toBeGreaterThanOrEqual(1);
    expect(wrapper.get('[data-testid="citation-tool-call-id"]').text()).toBe('tc_sanction_01');
    expect(wrapper.get('[data-testid="citation-json-path"]').text()).toBe('$.birthDates[0]');
    expect(wrapper.get('[data-testid="citation-excerpt"]').text()).toContain('1954-11-02');
  });

  it('renders name match evidence rows with the matched words, channel label and similarity', async () => {
    const router = createTestRouter();
    await router.push('/cases/CASE-2026-9041');
    await router.isReady();

    const wrapper = mount(CaseDetailView, {
      global: { plugins: [createPinia(), router] },
    });
    await flushPromises();

    const rows = wrapper.findAll('[data-testid="name-evidence-row"]');
    expect(rows).toHaveLength(3);
    expect(rows[0].text()).toContain('viktor');
    expect(rows[0].text()).toContain('Exact');
    expect(rows[0].text()).toContain('1.00');
  });

  it('enforces mandatory >= 10 character rationale before enabling disposition buttons', async () => {
    const router = createTestRouter();
    await router.push('/cases/CASE-2026-9041');
    await router.isReady();

    const wrapper = mount(CaseDetailView, {
      global: { plugins: [createPinia(), router] },
    });
    await flushPromises();

    const releaseBtn = wrapper.get('[data-testid="btn-release-fp"]');
    const blockBtn = wrapper.get('[data-testid="btn-confirm-block"]');

    // Initially empty -> disabled
    expect((releaseBtn.element as HTMLButtonElement).disabled).toBe(true);
    expect((blockBtn.element as HTMLButtonElement).disabled).toBe(true);

    // 9 characters -> still disabled
    await wrapper.get('[data-testid="rationale-input"]').setValue('Too short');
    expect((releaseBtn.element as HTMLButtonElement).disabled).toBe(true);
    expect(wrapper.get('[data-testid="rationale-counter"]').text()).toContain('9 / 10');

    // >= 10 characters -> enabled and submits immutably
    await wrapper
      .get('[data-testid="rationale-input"]')
      .setValue('Confirmed 34-year DOB discrepancy against Handelsregister DE-HRB-291044.');
    expect((releaseBtn.element as HTMLButtonElement).disabled).toBe(false);

    await releaseBtn.trigger('click');
    await flushPromises();

    expect(wrapper.find('[data-testid="disposition-success"]').exists()).toBe(true);
    expect(wrapper.findAll('[data-testid="disposition-entry"]').length).toBe(1);
  });
});
