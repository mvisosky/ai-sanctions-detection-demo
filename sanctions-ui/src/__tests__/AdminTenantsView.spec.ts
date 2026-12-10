import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createRouter, createMemoryHistory } from 'vue-router';
import AdminTenantsView from '@/views/admin/AdminTenantsView.vue';

function createTestRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/admin/tenants', component: AdminTenantsView },
      { path: '/admin/tenants/:id/sso', component: { template: '<div>SSO</div>' } },
    ],
  });
}

describe('AdminTenantsView — Directory & Enterprise Tenant Onboarding Wizard', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
  });

  it('lists all 3 onboarding sources and provisions a new enterprise tenant via the modal wizard', async () => {
    const router = createTestRouter();
    await router.push('/admin/tenants');
    await router.isReady();

    const wrapper = mount(AdminTenantsView, {
      global: { plugins: [createPinia(), router] },
    });
    await flushPromises();

    const initialRows = wrapper.findAll('[data-testid="tenant-row"]');
    expect(initialRows.length).toBeGreaterThanOrEqual(3);
    expect(wrapper.text()).toContain('SHOPIFY INSTALL');
    expect(wrapper.text()).toContain('SELF SIGNUP');
    expect(wrapper.text()).toContain('ADMIN PROVISIONED');

    // Open Enterprise Tenant Onboarding Wizard modal
    await wrapper.get('[data-testid="open-wizard-btn"]').trigger('click');
    expect(wrapper.find('[data-testid="onboarding-wizard-modal"]').exists()).toBe(true);

    await wrapper.get('#wiz-name').setValue('Oceanic Heavy Freight AG');
    await wrapper.get('#wiz-slug').setValue('oceanic-freight');
    await wrapper.get('#wiz-email').setValue('compliance@oceanicfreight.com');
    await wrapper.get('#wiz-domain').setValue('oceanicfreight.com');
    await wrapper.get('form').trigger('submit.prevent');
    await flushPromises();

    // Modal closed, success banner shown, new tenant rendered in directory
    expect(wrapper.find('[data-testid="onboarding-wizard-modal"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="wizard-success-banner"]').text()).toContain('Oceanic Heavy Freight AG');
    expect(wrapper.findAll('[data-testid="tenant-row"]').length).toBe(initialRows.length + 1);
    expect(wrapper.text()).toContain('oceanicfreight.com');
  });
});
