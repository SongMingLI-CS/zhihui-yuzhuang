import { pagesForRole, resolveRoleHome } from './access';
import type { UserInfo } from './types';

/** Display state comes exclusively from a successful login or /auth/me. */
export const SESSION_SIGNAL = 'yuzhuang.session.changed';
type StorageSignal = Pick<Storage, 'setItem' | 'removeItem'>;

export function signalSessionChange(storage?: StorageSignal): void {
  try {
    const target = storage ?? window.localStorage;
    target.removeItem('yuzhuang.user');
    // Other tabs must discard all cached state, even on same-account sign-in.
    target.setItem(SESSION_SIGNAL, String(Date.now()) + '-' + Math.random().toString(36).slice(2));
  } catch {
    // This tab still has an in-memory identity. The guard revalidates on navigation.
  }
}

export function sessionChanged(a: UserInfo | null, b: UserInfo | null): boolean {
  return a?.userId !== b?.userId || a?.username !== b?.username || a?.role !== b?.role
    || a?.tenantId !== b?.tenantId || a?.mustChangePassword !== b?.mustChangePassword;
}

/** A malformed /me must not render protected content. Server-side checks remain authoritative. */
export function destination(path: string, user: UserInfo | null): string | null {
  if (!user || !Number.isSafeInteger(user.userId) || user.userId < 1
    || [user.username, user.tenantId, user.role].some((x) => typeof x !== 'string' || !x.trim())
    || typeof user.mustChangePassword !== 'boolean') return '/login';
  const screen = path.replace(/\/+$/, '') || '/';
  if (screen === '/change-password') return null;
  if (user.mustChangePassword) return '/change-password';
  const home = resolveRoleHome(user.role);
  if (home === '/login') return home;
  return screen === '/' || pagesForRole(user.role).includes(screen) ? null : home;
}

let current: UserInfo | null = null;
const listeners = new Set<(u: UserInfo | null) => void>();

export function getCurrentUser(): UserInfo | null {
  return current;
}

export function setCurrentUser(user: UserInfo | null): void {
  current = user;
  listeners.forEach((fn) => fn(user));
}

export function subscribeAuth(fn: (u: UserInfo | null) => void): () => void {
  listeners.add(fn);
  return () => {
    listeners.delete(fn);
  };
}
