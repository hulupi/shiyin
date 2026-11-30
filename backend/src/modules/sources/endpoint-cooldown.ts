const cooldownMs = 5 * 60 * 1000;
const blockedUntil = new Map<string, number>();

export function endpointKey(sourceId: string, method: string, input: string, originOnly = false) {
  const url = URL.parse(input);
  if (!url || !['http:', 'https:'].includes(url.protocol) || url.username || url.password) return;
  return JSON.stringify([sourceId, method, url.origin, originOnly ? "" : url.pathname]);
}

export function checkEndpoint(key: string | undefined) {
  if (!key) return;
  const until = blockedUntil.get(key);
  if (until === undefined) return;
  if (until > Date.now()) throw new Error('该接口暂时跳过（此前返回 404 或请求超时）');
  blockedUntil.delete(key);
}

export function coolDownEndpoint(key: string | undefined) {
  if (!key) return;
  blockedUntil.delete(key);
  blockedUntil.set(key, Date.now() + cooldownMs);
  if (blockedUntil.size > 500) blockedUntil.delete(blockedUntil.keys().next().value!);
}

export function endpointTimedOut(error: unknown) {
  return error instanceof Error && (
    error.name === 'TimeoutError' || (error as NodeJS.ErrnoException).code === 'ETIMEDOUT'
    || error.message === '外部请求超时'
  );
}
