import { useSyncExternalStore } from 'react';

function serviceWorkers() {
  try {
    return typeof navigator === 'undefined' ? undefined : navigator.serviceWorker;
  } catch {
    return undefined; // Restricted browser context.
  }
}

const workers = serviceWorkers();
let original = workers?.controller ?? null;

// A replacement can use the same /h5/sw.js URL. Compare the actual controller objects.
export function shellChanged() {
  return original !== null && original !== workers?.controller;
}

function subscribe(notify: () => void) {
  if (!workers) return () => {};
  const check = () => {
    // The first install claims the page that registered it. Only a later takeover is an update.
    original ??= workers.controller;
    notify();
  };
  workers.addEventListener('controllerchange', check);
  window.addEventListener('pageshow', check);
  check();
  return () => {
    workers.removeEventListener('controllerchange', check);
    window.removeEventListener('pageshow', check);
  };
}

// Each tab preserves its own form state until the user chooses to reload.
export function useShellUpdate() {
  return useSyncExternalStore(subscribe, shellChanged);
}
