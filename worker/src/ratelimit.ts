import { sha256Hex } from "./auth";
import { fsGetDoc, fsPatchDoc, fsCreateDoc } from "./firestore";
import { Env } from "./types";

interface RateRecord {
  failures: number;
  blockedUntilMs: number;
  windowStartMs: number;
  requestsInWindow: number;
}

const memoryCache = new Map<string, RateRecord>();
const MAX_CACHE_ENTRIES = 200;
const REQUEST_WINDOW_MS = 60_000;
const MAX_REQUESTS_PER_WINDOW = 30;
const MAX_AUTH_FAILURES = 8;
const BLOCK_DURATION_MS = 15 * 60_000;

function trimCache(): void {
  if (memoryCache.size <= MAX_CACHE_ENTRIES) return;
  const firstKey = memoryCache.keys().next().value;
  if (firstKey) memoryCache.delete(firstKey);
}

export async function checkRateLimit(env: Env, clientIp: string): Promise<{ allowed: boolean; retryAfterSec?: number }> {
  const ipHash = await sha256Hex(`ip:${clientIp}`);
  const now = Date.now();
  let rec = memoryCache.get(ipHash);

  if (!rec) {
    const doc = await fsGetDoc<{
      failures?: number;
      blockedUntilMs?: number;
      windowStartMs?: number;
      requestsInWindow?: number;
    }>(env, `serverSecurity/rl_${ipHash.slice(0, 32)}`).catch(() => null);
    rec = {
      failures: doc?.data.failures ?? 0,
      blockedUntilMs: doc?.data.blockedUntilMs ?? 0,
      windowStartMs: doc?.data.windowStartMs ?? now,
      requestsInWindow: doc?.data.requestsInWindow ?? 0,
    };
  }

  if (rec.blockedUntilMs > now) {
    memoryCache.set(ipHash, rec);
    return { allowed: false, retryAfterSec: Math.ceil((rec.blockedUntilMs - now) / 1000) };
  }

  if (now - rec.windowStartMs > REQUEST_WINDOW_MS) {
    rec.windowStartMs = now;
    rec.requestsInWindow = 0;
  }

  rec.requestsInWindow += 1;
  memoryCache.set(ipHash, rec);
  trimCache();

  if (rec.requestsInWindow > MAX_REQUESTS_PER_WINDOW) {
    return { allowed: false, retryAfterSec: Math.ceil((REQUEST_WINDOW_MS - (now - rec.windowStartMs)) / 1000) };
  }
  return { allowed: true };
}

export async function recordAuthFailure(env: Env, clientIp: string): Promise<void> {
  const ipHash = await sha256Hex(`ip:${clientIp}`);
  const docId = `rl_${ipHash.slice(0, 32)}`;
  const now = Date.now();
  const current = memoryCache.get(ipHash) ?? {
    failures: 0,
    blockedUntilMs: 0,
    windowStartMs: now,
    requestsInWindow: 1,
  };
  current.failures += 1;
  if (current.failures >= MAX_AUTH_FAILURES) {
    current.blockedUntilMs = now + BLOCK_DURATION_MS;
    current.failures = 0;
  }
  memoryCache.set(ipHash, current);
  trimCache();

  const payload = {
    failures: current.failures,
    blockedUntilMs: current.blockedUntilMs,
    windowStartMs: current.windowStartMs,
    requestsInWindow: current.requestsInWindow,
    updatedAt: new Date(now),
  };
  try {
    await fsPatchDoc(env, `serverSecurity/${docId}`, payload);
  } catch {
    await fsCreateDoc(env, "serverSecurity", docId, payload).catch(() => {});
  }
}

export async function resetAuthFailures(env: Env, clientIp: string): Promise<void> {
  const ipHash = await sha256Hex(`ip:${clientIp}`);
  const current = memoryCache.get(ipHash);
  if (!current || current.failures === 0) return;
  current.failures = 0;
  memoryCache.set(ipHash, current);
  const docId = `rl_${ipHash.slice(0, 32)}`;
  await fsPatchDoc(env, `serverSecurity/${docId}`, {
    failures: 0,
    blockedUntilMs: 0,
    updatedAt: new Date(),
  }).catch(() => {});
}
