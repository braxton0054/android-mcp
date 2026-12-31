import { getGoogleAccessToken } from "./auth";
import { Env } from "./types";

type FirestoreValue =
  | { nullValue: null }
  | { booleanValue: boolean }
  | { integerValue: string }
  | { doubleValue: number }
  | { timestampValue: string }
  | { stringValue: string }
  | { arrayValue: { values?: FirestoreValue[] } }
  | { mapValue: { fields?: Record<string, FirestoreValue> } };

export interface FirestoreDoc<T = Record<string, unknown>> {
  name: string;
  id: string;
  data: T;
}

function docsBaseUrl(env: Env): string {
  return `https://firestore.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/databases/${env.FIRESTORE_DATABASE_ID}/documents`;
}

function encodeValue(value: unknown): FirestoreValue {
  if (value === null || value === undefined) return { nullValue: null };
  if (value instanceof Date) return { timestampValue: value.toISOString() };
  if (typeof value === "boolean") return { booleanValue: value };
  if (typeof value === "number") {
    return Number.isInteger(value) ? { integerValue: String(value) } : { doubleValue: value };
  }
  if (typeof value === "string") return { stringValue: value };
  if (Array.isArray(value)) return { arrayValue: { values: value.map(encodeValue) } };
  if (typeof value === "object") {
    const fields: Record<string, FirestoreValue> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (v !== undefined) fields[k] = encodeValue(v);
    }
    return { mapValue: { fields } };
  }
  return { stringValue: String(value) };
}

function decodeValue(v: FirestoreValue | undefined): unknown {
  if (!v) return undefined;
  if ("nullValue" in v) return null;
  if ("booleanValue" in v) return v.booleanValue;
  if ("integerValue" in v) return parseInt(v.integerValue, 10);
  if ("doubleValue" in v) return v.doubleValue;
  if ("timestampValue" in v) return v.timestampValue;
  if ("stringValue" in v) return v.stringValue;
  if ("arrayValue" in v) return (v.arrayValue.values ?? []).map(decodeValue);
  if ("mapValue" in v) {
    const out: Record<string, unknown> = {};
    for (const [k, val] of Object.entries(v.mapValue.fields ?? {})) {
      out[k] = decodeValue(val);
    }
    return out;
  }
  return null;
}

function toDoc<T>(raw: { name: string; fields?: Record<string, FirestoreValue> }): FirestoreDoc<T> {
  const data: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(raw.fields ?? {})) {
    data[k] = decodeValue(v);
  }
  const id = raw.name.split("/").pop() ?? "";
  return { name: raw.name, id, data: data as T };
}

function encodeFields(obj: Record<string, unknown>): Record<string, FirestoreValue> {
  const fields: Record<string, FirestoreValue> = {};
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined) fields[k] = encodeValue(v);
  }
  return fields;
}

export async function fsGetDoc<T = Record<string, unknown>>(env: Env, path: string): Promise<FirestoreDoc<T> | null> {
  const token = await getGoogleAccessToken(env);
  const res = await fetch(`${docsBaseUrl(env)}/${path}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (res.status === 404) return null;
  if (!res.ok) throw new Error(`Firestore GET failed (${res.status}) for ${path}`);
  return toDoc<T>(await res.json());
}

export async function fsCreateDoc(env: Env, collectionPath: string, docId: string, data: Record<string, unknown>): Promise<void> {
  const token = await getGoogleAccessToken(env);
  const res = await fetch(`${docsBaseUrl(env)}/${collectionPath}?documentId=${encodeURIComponent(docId)}`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ fields: encodeFields(data) }),
  });
  if (!res.ok) throw new Error(`Firestore CREATE failed (${res.status}) for ${collectionPath}/${docId}`);
}

export async function fsPatchDoc(env: Env, path: string, data: Record<string, unknown>): Promise<void> {
  const token = await getGoogleAccessToken(env);
  const maskParams = Object.keys(data)
    .map((k) => `updateMask.fieldPaths=${encodeURIComponent(k)}`)
    .join("&");
  const res = await fetch(`${docsBaseUrl(env)}/${path}?${maskParams}`, {
    method: "PATCH",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ fields: encodeFields(data) }),
  });
  if (!res.ok) throw new Error(`Firestore PATCH failed (${res.status}) for ${path}`);
}

export async function fsDeleteDoc(env: Env, path: string): Promise<void> {
  const token = await getGoogleAccessToken(env);
  const res = await fetch(`${docsBaseUrl(env)}/${path}`, {
    method: "DELETE",
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!res.ok && res.status !== 404) {
    throw new Error(`Firestore DELETE failed (${res.status}) for ${path}`);
  }
}

export async function fsListCollection<T = Record<string, unknown>>(
  env: Env,
  collectionPath: string,
  pageSize = 50
): Promise<FirestoreDoc<T>[]> {
  const token = await getGoogleAccessToken(env);
  const res = await fetch(`${docsBaseUrl(env)}/${collectionPath}?pageSize=${pageSize}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (res.status === 404) return [];
  if (!res.ok) throw new Error(`Firestore LIST failed (${res.status}) for ${collectionPath}`);
  const body = (await res.json()) as { documents?: Array<{ name: string; fields?: Record<string, FirestoreValue> }> };
  return (body.documents ?? []).map((d) => toDoc<T>(d));
}

export async function fsFindApiKeyByHash<T = Record<string, unknown>>(
  env: Env,
  keyHash: string
): Promise<FirestoreDoc<T> | null> {
  const token = await getGoogleAccessToken(env);
  const res = await fetch(`${docsBaseUrl(env)}:runQuery`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      structuredQuery: {
        from: [{ collectionId: "apiKeys", allDescendants: true }],
        where: {
          fieldFilter: {
            field: { fieldPath: "keyHash" },
            op: "EQUAL",
            value: { stringValue: keyHash },
          },
        },
        limit: 1,
      },
    }),
  });
  if (!res.ok) throw new Error(`Firestore key lookup failed (${res.status}).`);
  const rows = (await res.json()) as Array<{ document?: { name: string; fields?: Record<string, FirestoreValue> } }>;
  const match = rows.find((r) => r.document)?.document;
  return match ? toDoc<T>(match) : null;
}

export async function sendFcmDataMessage(
  env: Env,
  fcmToken: string,
  data: Record<string, string>
): Promise<boolean> {
  if (!fcmToken) return false;
  const token = await getGoogleAccessToken(env);
  const url = `https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT_ID}/messages:send`;
  const res = await fetch(url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      message: {
        token: fcmToken,
        android: {
          priority: "HIGH",
          ttl: "60s",
        },
        data,
      },
    }),
  });
  return res.ok;
}
