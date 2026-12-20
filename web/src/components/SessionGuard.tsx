'use client';

import { useEffect, useState, type ReactNode } from 'react';
import { usePathname, useRouter } from 'next/navigation';
import { useQueryClient } from '@tanstack/react-query';
import { Loader2 } from 'lucide-react';
import { fetchMe, setAccessToken, toApiError } from '@/lib/http';
import { destination, getCurrentUser, SESSION_SIGNAL, sessionChanged, setCurrentUser, subscribeAuth } from '@/lib/auth';
import { DEFAULT_TENANT, resolveTenant, setTenant } from '@/lib/tenant';

export function SessionGuard({ children }: { children: ReactNode }) {
  const pathname = usePathname();
  const router = useRouter();
  const cache = useQueryClient();
  const [verified, setVerified] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let generation = 0;
    const reset = () => {
      setVerified(null);
      setAccessToken(null);
      cache.clear();
      setCurrentUser(null);
      setTenant(DEFAULT_TENANT);
    };
    const check = async () => {
      const ticket = ++generation;
      setFailed(false);
      try {
        const me = await fetchMe();
        if (ticket !== generation) return;
        const next = destination(pathname, me);
        if (next === '/login') {
          reset();
          router.replace(next);
          return;
        }
        if (sessionChanged(getCurrentUser(), me)) cache.clear();
        setTenant(resolveTenant(me.tenantId));
        setCurrentUser(me);
        if (next) router.replace(next);
        else setVerified(pathname);
      } catch (error) {
        if (ticket !== generation) return;
        const status = toApiError(error).httpStatus;
        reset();
        if (status === 401 || status === 403) router.replace('/login');
        else setFailed(true);
      }
    };
    const stop = subscribeAuth((user) => {
      if (user === null) {
        ++generation;
        setVerified(null);
        cache.clear();
      }
    });
    const onStorage = (event: StorageEvent) => {
      if (event.key !== SESSION_SIGNAL && event.key !== null) return;
      reset();
      void check();
    };
    const onShow = (event: PageTransitionEvent) => {
      if (event.persisted) {
        reset();
        void check();
      }
    };
    window.addEventListener('storage', onStorage);
    window.addEventListener('pageshow', onShow);
    void check();
    return () => {
      ++generation;
      stop();
      window.removeEventListener('storage', onStorage);
      window.removeEventListener('pageshow', onShow);
    };
  }, [pathname, router, cache, attempt]);

  if (verified === pathname) return <>{children}</>;
  return (
    <div className="flex h-dvh items-center justify-center gap-3 text-slate-600" role="status">
      {failed ? (
        <>
          暂时无法核验登录状态
          <button className="text-brand-700 underline" onClick={() => setAttempt((n) => n + 1)}>重试</button>
        </>
      ) : (
        <>
          <Loader2 size={22} className="animate-spin text-brand-500" />
          <span className="text-sm">正在校验登录状态…</span>
        </>
      )}
    </div>
  );
}
