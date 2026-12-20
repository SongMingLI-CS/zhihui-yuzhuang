import { describe, expect, it } from 'vitest';
import { destination, getCurrentUser, sessionChanged, setCurrentUser, signalSessionChange } from './auth';

const user = { userId: 2, username: 'fixture', tenantId: 'shop', role: 'VILLAGE', displayName: '合成',
  mustChangePassword: false };

describe('verified session', () => {
  it('requires authenticated state, including on the password route', () => {
    expect(destination('/change-password', null)).toBe('/login');
    expect(destination('/orders', { ...user, mustChangePassword: true })).toBe('/change-password');
    expect(destination('/change-password', { ...user, mustChangePassword: true })).toBe(null);
    expect(destination('/orders', user)).toBe(null);
    expect(destination('/orders', { ...user, tenantId: '' })).toBe('/login');
    expect(destination('/orders', { ...user, userId: 0 })).toBe('/login');
    expect(destination('/orders', { ...user, mustChangePassword: undefined } as unknown as typeof user)).toBe('/login');
  });
  it('keeps each role home reachable and reroutes out-of-scope deep links', () => {
    for (const [role, home, allowed, denied] of [
      ['COOPERATIVE', '/merchant', '/orders', '/gov'],
      ['VILLAGE', '/dashboard', '/agents', '/platform'],
      ['GOVERNMENT', '/gov', '/knowledge', '/orders'],
      ['PLATFORM_ADMIN', '/platform', '/gov', '/unknown'],
    ]) {
      const account = { ...user, role };
      expect(destination(home, account)).toBe(null);
      expect(destination(allowed, account)).toBe(null);
      expect(destination(denied, account)).toBe(home);
      expect(destination('/change-password', account)).toBe(null);
      expect(destination('/', account)).toBe(null);
      expect(destination(denied, { ...account, mustChangePassword: true })).toBe('/change-password');
    }
  });
  it('never sends non-operator accounts to the dashboard', () => {
    for (const role of ['FARMER', 'CONSUMER', 'other', 'constructor', '__proto__']) {
      expect(destination('/dashboard', { ...user, role })).toBe('/login');
      expect(destination('/', { ...user, role })).toBe('/login');
      expect(destination('/change-password', { ...user, role, mustChangePassword: true })).toBe(null);
    }
  });
  it('does not carry query results across identities, roles or mandatory resets', () => {
    expect(sessionChanged(user, { ...user })).toBe(false);
    for (const change of [{ userId: 3 }, { role: 'GOVERNMENT' }, { tenantId: 'shop2' },
      { username: 'new' }, { mustChangePassword: true }]) {
      expect(sessionChanged(user, { ...user, ...change })).toBe(true);
    }
    expect(sessionChanged(user, null)).toBe(true);
  });
  it('only announces an opaque change and can work without storage access', () => {
    const values: string[] = [];
    setCurrentUser(user);
    signalSessionChange({ removeItem: () => {}, setItem: (_, value) => { values.push(value); } });
    expect(values.length).toBe(1);
    expect(values[0].includes(user.username)).toBe(false);
    signalSessionChange({ removeItem: () => { throw new Error('blocked'); }, setItem: () => {} });
    expect(getCurrentUser()).toEqual(user);
    setCurrentUser(null);
  });
});
