import { defineStore } from 'pinia';
import { ref } from 'vue';
import { authApi } from '@/lib/api';
import type { UserInfo } from '@/lib/types';

export const useAuthStore = defineStore('auth', () => {
  const user = ref<UserInfo | null>(null);
  const loaded = ref(false);

  async function fetchMe() {
    try {
      user.value = await authApi.me();
    } catch {
      user.value = null;
    } finally {
      loaded.value = true;
    }
  }

  async function login(username: string, password: string) {
    user.value = await authApi.login(username, password);
    loaded.value = true;
  }

  async function logout() {
    try {
      await authApi.logout();
    } finally {
      user.value = null;
    }
  }

  return { user, loaded, fetchMe, login, logout };
});
