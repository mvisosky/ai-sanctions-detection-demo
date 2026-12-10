<script setup lang="ts">
import { computed, onMounted } from 'vue';
import { useRoute, RouterView } from 'vue-router';
import AppShell from '@/components/AppShell.vue';
import { useAuthStore } from '@/stores/authStore';

const route = useRoute();
const authStore = useAuthStore();
const isAuthLayout = computed(() => route.meta.layout === 'auth');

onMounted(() => {
  authStore.hydrateSession();
});
</script>

<template>
  <RouterView v-if="isAuthLayout" />
  <AppShell v-else>
    <RouterView />
  </AppShell>
</template>
