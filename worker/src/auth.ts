import { Env } from "./types";

interface ServiceAccount {
  client_email: string;
  private_key: string;
  project_id?: string;
  token_uri?: string;
}

interface JwkCert {
  kid: string;
  kty: string;
  alg?: string;
  n: string;
  e: string;
}

let cachedServiceToken: { token: string; expiresAtMs: number; clientEmail: string } | null = null;
let cachedFirebaseJwks: { keys: Map<string, CryptoKey>; expiresAtMs: number } | null = null;

function base64UrlEncode(input: Uint8Array | string): string {
  const bytes = typeof input === "string" ? new TextEncoder().encode(input) : input;
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function base64UrlDecode(str: string): Uint8Array {
  const padded = str.replace(/-/g, "+").replace(/_/g, "/").padEnd(Math.ceil(str.length / 4) * 4, "=");
  const binary = atob(padded);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

function pemToArrayBuffer(pem: string): ArrayBuffer {
  const stripped = pem
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(stripped);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

export async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

export async function hashApiKey(rawKey: string, env: Env): Promise<string> {
  const pepper = env.KEY_PEPPER?.trim() ?? "";
  return sha256Hex(pepper ? `${pepper}:${rawKey}` : rawKey);
}

export function generateApiKey(): { rawKey: string; keyPrefix: string } {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  const rawKey = `pmcp_${base64UrlEncode(bytes)}`;
  return { rawKey, keyPrefix: rawKey.slice(0, 12) };
}

export function constantTimeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function parseServiceAccount(env: Env): ServiceAccount {
  if (!env.FIREBASE_SERVICE_ACCOUNT_JSON?.trim()) {
    throw new Error("Missing Worker secret FIREBASE_SERVICE_ACCOUNT_JSON.");
  }
  const parsed = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON) as ServiceAccount;
  if (!parsed.client_email || !parsed.private_key) {
    throw new Error("FIREBASE_SERVICE_ACCOUNT_JSON is missing client_email or private_key.");
  }
  return parsed;
}

/**
 * Exchanges a cached RS256 service account JWT for a Google OAuth2 access token
 * scoped to Firestore and Firebase Cloud Messaging HTTP v1.
 */
export async function getGoogleAccessToken(env: Env): Promise<string> {
  const sa = parseServiceAccount(env);
  const now = Date.now();
  if (cachedServiceToken && cachedServiceToken.clientEmail === sa.client_email && now < cachedServiceToken.expiresAtMs - 300_000) {
    return cachedServiceToken.token;
  }

  const iat = Math.floor(now / 1000);
  const exp = iat + 3600;
  const header = base64UrlEncode(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const payload = base64UrlEncode(
    JSON.stringify({
      iss: sa.client_email,
      sub: sa.client_email,
      aud: sa.token_uri || "https://oauth2.googleapis.com/token",
      iat,
      exp,
      scope: "https://www.googleapis.com/auth/datastore https://www.googleapis.com/auth/firebase.messaging",
    })
  );

  const unsignedJwt = `${header}.${payload}`;
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToArrayBuffer(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    key,
    new TextEncoder().encode(unsignedJwt)
  );
  const assertion = `${unsignedJwt}.${base64UrlEncode(new Uint8Array(signature))}`;

  const res = await fetch(sa.token_uri || "https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });

  if (!res.ok) {
    throw new Error(`Service account token exchange failed (${res.status}).`);
  }
  const data = (await res.json()) as { access_token: string; expires_in: number };
  cachedServiceToken = {
    token: data.access_token,
    expiresAtMs: now + data.expires_in * 1000,
    clientEmail: sa.client_email,
  };
  return data.access_token;
}

async function getFirebasePublicKeys(): Promise<Map<string, CryptoKey>> {
  const now = Date.now();
  if (cachedFirebaseJwks && now < cachedFirebaseJwks.expiresAtMs) {
    return cachedFirebaseJwks.keys;
  }
  const res = await fetch("https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com");
  if (!res.ok) {
    throw new Error(`Failed to fetch Firebase signing keys (${res.status}).`);
  }
  const cacheControl = res.headers.get("Cache-Control") || "";
  const maxAgeMatch = cacheControl.match(/max-age=(\d+)/);
  const maxAgeSec = maxAgeMatch ? Math.min(parseInt(maxAgeMatch[1], 10), 21600) : 3600;
  const body = (await res.json()) as { keys: JwkCert[] };

  const keyMap = new Map<string, CryptoKey>();
  for (const jwk of body.keys) {
    if (jwk.kty === "RSA" && jwk.kid) {
      const cryptoKey = await crypto.subtle.importKey(
        "jwk",
        jwk,
        { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
        false,
        ["verify"]
      );
      keyMap.set(jwk.kid, cryptoKey);
    }
  }
  cachedFirebaseJwks = { keys: keyMap, expiresAtMs: now + maxAgeSec * 1000 };
  return keyMap;
}

export interface VerifiedFirebaseUser {
  uid: string;
  email?: string;
}

/**
 * Verifies a Firebase Auth ID token RS256 signature and claims using cached Google JWKs.
 */
export async function verifyFirebaseIdToken(token: string, env: Env): Promise<VerifiedFirebaseUser> {
  const parts = token.split(".");
  if (parts.length !== 3) {
    throw new Error("Malformed Firebase ID token.");
  }
  const [headerB64, payloadB64, sigB64] = parts;
  const header = JSON.parse(new TextDecoder().decode(base64UrlDecode(headerB64))) as { alg?: string; kid?: string };
  if (header.alg !== "RS256" || !header.kid) {
    throw new Error("Unsupported Firebase ID token header.");
  }
  const keys = await getFirebasePublicKeys();
  const key = keys.get(header.kid);
  if (!key) {
    throw new Error("Unknown Firebase signing key.");
  }

  const valid = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    key,
    base64UrlDecode(sigB64),
    new TextEncoder().encode(`${headerB64}.${payloadB64}`)
  );
  if (!valid) {
    throw new Error("Invalid Firebase ID token signature.");
  }

  const claims = JSON.parse(new TextDecoder().decode(base64UrlDecode(payloadB64))) as {
    iss?: string;
    aud?: string;
    sub?: string;
    exp?: number;
    iat?: number;
    email?: string;
  };
  const nowSec = Math.floor(Date.now() / 1000);
  const projectId = env.FIREBASE_PROJECT_ID;
  if (claims.iss !== `https://securetoken.google.com/${projectId}`) {
    throw new Error("Firebase ID token issuer mismatch.");
  }
  if (claims.aud !== projectId) {
    throw new Error("Firebase ID token audience mismatch.");
  }
  if (!claims.sub || claims.sub.length > 128) {
    throw new Error("Firebase ID token missing subject UID.");
  }
  if (!claims.exp || claims.exp <= nowSec || !claims.iat || claims.iat > nowSec + 60) {
    throw new Error("Firebase ID token expired or not yet valid.");
  }
  if (env.OWNER_UID?.trim() && claims.sub !== env.OWNER_UID.trim()) {
    throw new Error("Authenticated user is not the configured owner.");
  }
  return { uid: claims.sub, email: claims.email };
}
