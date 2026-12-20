/** Workbench navigation and deep links share a policy. API permissions are checked by the server. */
const screens = {
  COOPERATIVE: ['/merchant', '/products', '/orders', '/knowledge', '/agents'],
  VILLAGE: ['/dashboard', '/merchant', '/products', '/orders', '/knowledge', '/agents'],
  GOVERNMENT: ['/gov', '/knowledge'],
  PLATFORM_ADMIN: ['/platform', '/dashboard', '/merchant', '/products', '/orders', '/knowledge', '/agents', '/gov'],
};

export function pagesForRole(role?: string | null): readonly string[] {
  return role && Object.prototype.hasOwnProperty.call(screens, role)
    ? screens[role as keyof typeof screens] : [];
}

export function resolveRoleHome(role?: string | null): string {
  return pagesForRole(role)[0] ?? '/login';
}
