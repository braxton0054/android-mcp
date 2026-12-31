import {
  generateApiKey,
  hashApiKey,
  verifyFirebaseIdToken,
} from "./auth";
import {
  fsCreateDoc,
  fsFindApiKeyByHash,
  fsGetDoc,
  fsListCollection,
  fsPatchDoc,
} from "./firestore";
import { handleMcpRequest } from "./mcp";
import { checkRateLimit, recordAuthFailure, resetAuthFailures } from "./ratelimit";
import {
  ALLOWED_TOOL_NAMES,
  ApiKeyContext,
  Env,
  SUPPORTED_TOOLS,
  isValidFirestoreId,
  isoNow,
  jsonResponse,
  randomId,
} from "./types";

interface StoredKeyDoc {
  userId?: string;
  name?: string;
  keyPrefix?: string;
  keyHash?: string;
  allowedTools?: string[];
  revoked?: boolean;
  expiresAt?: string;
  lastUsedAt?: string;
  createdAt?: string;
}

function getBearerToken(request: Request): string | null {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return null;
  const token = header.slice(7).trim();
  return token.length > 0 ? token : null;
}

function getClientIp(request: Request): string {
  return request.headers.get("CF-Connecting-IP") || request.headers.get("X-Forwarded-For") || "unknown";
}

async function handleCreateKey(request: Request, env: Env): Promise<Response> {
  const idToken = getBearerToken(request);
  if (!idToken) return jsonResponse({ error: "Missing Firebase ID token." }, 401);

  let user;
  try {
    user = await verifyFirebaseIdToken(idToken, env);
  } catch (err) {
    return jsonResponse({ error: err instanceof Error ? err.message : "Unauthorized." }, 401);
  }

  let body: { name?: unknown; allowedTools?: unknown; expiresInDays?: unknown };
  try {
    body = (await request.json()) as typeof body;
  } catch {
    return jsonResponse({ error: "Invalid JSON request body." }, 400);
  }

  const name = typeof body.name === "string" ? body.name.trim() : "";
  if (name.length < 1 || name.length > 60) {
    return jsonResponse({ error: "Key name must be 1 to 60 characters." }, 400);
  }

  const requestedTools = Array.isArray(body.allowedTools)
    ? Array.from(new Set(body.allowedTools.filter((t): t is string => typeof t === "string" && ALLOWED_TOOL_NAMES.has(t))))
    : [];
  if (requestedTools.length === 0) {
    return jsonResponse({ error: "Select at least one valid allowed tool." }, 400);
  }

  const daysRaw = typeof body.expiresInDays === "number" ? body.expiresInDays : 30;
  const expiresInDays = Math.min(Math.max(Math.floor(daysRaw), 1), 365);

  const { rawKey, keyPrefix } = generateApiKey();
  const keyHash = await hashApiKey(rawKey, env);
  const keyId = randomId("key");
  const now = new Date();
  const expiresAt = new Date(now.getTime() + expiresInDays * 86_400_000);

  await fsCreateDoc(env, `users/${user.uid}/apiKeys`, keyId, {
    userId: user.uid,
    name,
    keyPrefix,
    keyHash,
    allowedTools: requestedTools,
    revoked: false,
    expiresAt,
    createdAt: now,
    updatedAt: now,
  });

  // Raw key is returned once and never stored.
  return jsonResponse({
    keyId,
    name,
    keyPrefix,
    apiKey: rawKey,
    allowedTools: requestedTools,
    expiresAt: expiresAt.toISOString(),
    createdAt: now.toISOString(),
  }, 201);
}

async function handleRevokeKey(request: Request, env: Env, keyId: string): Promise<Response> {
  if (!isValidFirestoreId(keyId)) return jsonResponse({ error: "Invalid key ID." }, 400);
  const idToken = getBearerToken(request);
  if (!idToken) return jsonResponse({ error: "Missing Firebase ID token." }, 401);

  let user;
  try {
    user = await verifyFirebaseIdToken(idToken, env);
  } catch (err) {
    return jsonResponse({ error: err instanceof Error ? err.message : "Unauthorized." }, 401);
  }

  const path = `users/${user.uid}/apiKeys/${keyId}`;
  const existing = await fsGetDoc<StoredKeyDoc>(env, path);
  if (!existing) return jsonResponse({ error: "API key not found." }, 404);

  await fsPatchDoc(env, path, {
    revoked: true,
    updatedAt: new Date(),
  });
  return jsonResponse({ ok: true, keyId, revoked: true, timestamp: isoNow() });
}

async function handleListKeys(request: Request, env: Env): Promise<Response> {
  const idToken = getBearerToken(request);
  if (!idToken) return jsonResponse({ error: "Missing Firebase ID token." }, 401);

  let user;
  try {
    user = await verifyFirebaseIdToken(idToken, env);
  } catch (err) {
    return jsonResponse({ error: err instanceof Error ? err.message : "Unauthorized." }, 401);
  }

  const docs = await fsListCollection<StoredKeyDoc>(env, `users/${user.uid}/apiKeys`, 50);
  return jsonResponse({
    keys: docs.map((d) => ({
      keyId: d.id,
      name: d.data.name ?? "",
      keyPrefix: d.data.keyPrefix ?? "",
      allowedTools: d.data.allowedTools ?? [],
      revoked: d.data.revoked === true,
      expiresAt: d.data.expiresAt ?? null,
      lastUsedAt: d.data.lastUsedAt ?? null,
      createdAt: d.data.createdAt ?? null,
    })),
  });
}

async function handleMcpEndpoint(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  const clientIp = getClientIp(request);
  const limit = await checkRateLimit(env, clientIp);
  if (!limit.allowed) {
    return jsonResponse(
      { error: "RATE_LIMITED", message: "Too many requests. Try again later." },
      429,
      limit.retryAfterSec ? { "Retry-After": String(limit.retryAfterSec) } : {}
    );
  }

  const rawKey = getBearerToken(request);
  if (!rawKey || !rawKey.startsWith("pmcp_")) {
    await recordAuthFailure(env, clientIp);
    return jsonResponse({ error: "UNAUTHORIZED", message: "Valid Authorization: Bearer <key> required." }, 401);
  }

  const keyHash = await hashApiKey(rawKey, env);
  const keyDoc = await fsFindApiKeyByHash<StoredKeyDoc>(env, keyHash);
  if (!keyDoc || !keyDoc.data.userId) {
    await recordAuthFailure(env, clientIp);
    return jsonResponse({ error: "UNAUTHORIZED", message: "Invalid API key." }, 401);
  }

  if (env.OWNER_UID?.trim() && keyDoc.data.userId !== env.OWNER_UID.trim()) {
    await recordAuthFailure(env, clientIp);
    return jsonResponse({ error: "FORBIDDEN", message: "Key owner does not match configured owner." }, 403);
  }

  if (keyDoc.data.revoked === true) {
    await recordAuthFailure(env, clientIp);
    return jsonResponse({ error: "KEY_REVOKED", message: "This API key has been revoked." }, 401);
  }

  const expiresAtMs = keyDoc.data.expiresAt ? Date.parse(keyDoc.data.expiresAt) : 0;
  if (!expiresAtMs || expiresAtMs <= Date.now()) {
    await recordAuthFailure(env, clientIp);
    return jsonResponse({ error: "KEY_EXPIRED", message: "This API key has expired." }, 401);
  }

  ctx.waitUntil(resetAuthFailures(env, clientIp));
  ctx.waitUntil(
    fsPatchDoc(env, `users/${keyDoc.data.userId}/apiKeys/${keyDoc.id}`, {
      lastUsedAt: new Date(),
    }).catch(() => {})
  );

  const keyCtx: ApiKeyContext = {
    userId: keyDoc.data.userId,
    keyId: keyDoc.id,
    keyName: keyDoc.data.name || "Agent",
    allowedTools: Array.isArray(keyDoc.data.allowedTools) ? keyDoc.data.allowedTools : [],
    expiresAtMs,
    revoked: false,
  };

  return handleMcpRequest(request, env, keyCtx);
}

async function handleStopEverything(request: Request, env: Env): Promise<Response> {
  const idToken = getBearerToken(request);
  if (!idToken) return jsonResponse({ error: "Missing Firebase ID token." }, 401);

  let user;
  try {
    user = await verifyFirebaseIdToken(idToken, env);
  } catch (err) {
    return jsonResponse({ error: err instanceof Error ? err.message : "Unauthorized." }, 401);
  }

  const now = new Date();
  let devicesDisabled = 0;
  let keysRevoked = 0;
  let commandsCancelled = 0;
  let approvalsDenied = 0;

  const devices = await fsListCollection<{ accessEnabled?: boolean }>(env, `users/${user.uid}/devices`, 20);
  for (const d of devices) {
    if (d.data.accessEnabled === true) {
      await fsPatchDoc(env, `users/${user.uid}/devices/${d.id}`, {
        accessEnabled: false,
        updatedAt: now,
      }).catch(() => {});
      devicesDisabled += 1;
    }
  }

  const keys = await fsListCollection<StoredKeyDoc>(env, `users/${user.uid}/apiKeys`, 50);
  for (const k of keys) {
    if (k.data.revoked !== true) {
      await fsPatchDoc(env, `users/${user.uid}/apiKeys/${k.id}`, {
        revoked: true,
        updatedAt: now,
      }).catch(() => {});
      keysRevoked += 1;
    }
  }

  const commands = await fsListCollection<{ status?: string }>(env, `users/${user.uid}/commands`, 50);
  for (const c of commands) {
    if (c.data.status === "PENDING" || c.data.status === "RUNNING" || c.data.status === "AWAITING_APPROVAL") {
      await fsPatchDoc(env, `users/${user.uid}/commands/${c.id}`, {
        status: "CANCELLED",
        errorCode: "STOP_EVERYTHING",
        errorMessage: "Cancelled by emergency Stop everything action.",
        updatedAt: now,
      }).catch(() => {});
      commandsCancelled += 1;
    }
  }

  const approvals = await fsListCollection<{ status?: string }>(env, `users/${user.uid}/approvals`, 50);
  for (const a of approvals) {
    if (a.data.status === "PENDING") {
      await fsPatchDoc(env, `users/${user.uid}/approvals/${a.id}`, {
        status: "DENIED",
        decidedAt: now,
        updatedAt: now,
      }).catch(() => {});
      approvalsDenied += 1;
    }
  }

  return jsonResponse({
    ok: true,
    devicesDisabled,
    keysRevoked,
    commandsCancelled,
    approvalsDenied,
    timestamp: isoNow(),
  });
}

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (request.method === "OPTIONS") {
      return jsonResponse({ ok: true }, 204);
    }

    const url = new URL(request.url);
    const path = url.pathname;

    try {
      if (path === "/health" && request.method === "GET") {
        return jsonResponse({
          ok: true,
          service: "phone-mcp-worker",
          version: "1.0.0",
          tools: SUPPORTED_TOOLS.map((t) => t.name),
          timestamp: isoNow(),
        });
      }

      if (path === "/api/keys" && request.method === "GET") {
        return await handleListKeys(request, env);
      }

      if (path === "/api/keys" && request.method === "POST") {
        return await handleCreateKey(request, env);
      }

      const revokeMatch = path.match(/^\/api\/keys\/([a-zA-Z0-9_-]+)\/revoke$/);
      if (revokeMatch && request.method === "POST") {
        return await handleRevokeKey(request, env, revokeMatch[1]);
      }

      if (path === "/api/stop-everything" && request.method === "POST") {
        return await handleStopEverything(request, env);
      }

      if (path === "/mcp") {
        return await handleMcpEndpoint(request, env, ctx);
      }

      return jsonResponse({ error: "Not found." }, 404);
    } catch (err) {
      return jsonResponse(
        {
          error: "INTERNAL_ERROR",
          message: err instanceof Error ? err.message : "Unexpected server error.",
          timestamp: isoNow(),
        },
        500
      );
    }
  },
};
