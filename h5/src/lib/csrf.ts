/** Never forward a same-origin browser proof to a separately configured host. */
export function csrfForGateway(
  url: string, method: string, origin: string, cookies: string,
): string | null {
  if (['GET', 'HEAD', 'OPTIONS'].includes(method.toUpperCase())) return null;
  try {
    if (new URL(url, origin).origin !== origin) return null;
    const matches = cookies.split(';').map((s) => s.trim()).filter((s) => s.startsWith('yz_csrf='));
    if (matches.length !== 1) return null;
    const proof = decodeURIComponent(matches[0].slice('yz_csrf='.length));
    return /^[\x21-\x7E]+$/.test(proof) ? proof : null;
  } catch {
    return null;
  }
}
