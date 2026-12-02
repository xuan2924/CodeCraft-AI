import { createRouter, createWebHistory } from 'vue-router';
import { useAuthStore } from '@/stores/auth';

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('@/views/LoginView.vue'), meta: { public: true } },
    { path: '/', name: 'dashboard', component: () => import('@/views/DashboardView.vue') },
    { path: '/settings', name: 'settings', component: () => import('@/views/SettingsView.vue') },
    { path: '/exercises/:id', name: 'workspace', component: () => import('@/views/WorkspaceView.vue') },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
});

router.beforeEach(async (to) => {
  const auth = useAuthStore();
  const user = await auth.ensureSession();
  if (!to.meta.public && !user) {
    return { name: 'login', query: { redirect: to.fullPath } };
  }
  if (to.name === 'login' && user) {
    return { name: 'dashboard' };
  }
  return true;
});
