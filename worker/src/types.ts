export interface Env {
  FIREBASE_PROJECT_ID: string;
  FIRESTORE_DATABASE_ID: string;
  OWNER_UID?: string;
  DEFAULT_COMMAND_TIMEOUT_MS?: string;
  FIREBASE_SERVICE_ACCOUNT_JSON: string;
  KEY_PEPPER?: string;
}

export interface ApiKeyContext {
  userId: string;
  keyId: string;
  keyName: string;
  allowedTools: string[];
  expiresAtMs: number;
  revoked: boolean;
}

export interface ToolInfo {
  name: string;
  description: string;
}

export const SUPPORTED_TOOLS: readonly ToolInfo[] = [
  {
    name: "device_status",
    description: "Battery, network, storage, Android version, and device model.",
  },
  {
    name: "search_contacts",
    description: "Search contacts by name, phone number, or email.",
  },
  {
    name: "get_contact",
    description: "Get phone numbers, emails, and notes for a contact.",
  },
  {
    name: "list_calendar_events",
    description: "List calendar events within a time window.",
  },
  {
    name: "create_calendar_event",
    description: "Add a calendar event.",
  },
  {
    name: "get_location",
    description: "Get the current device location and accuracy.",
  },
  {
    name: "compose_sms",
    description: "Open Messages pre-filled with a draft SMS.",
  },
  {
    name: "list_app_notifications",
    description: "List Phone MCP active notifications.",
  },
  {
    name: "list_sms_threads",
    description: "List SMS conversation threads.",
  },
  {
    name: "read_sms",
    description: "Read SMS messages in a thread or for an address.",
  },
  {
    name: "search_sms",
    description: "Search non-sensitive SMS messages by keyword.",
  },
  {
    name: "send_sms",
    description: "Send an SMS with optional dual-SIM selection.",
  },
  {
    name: "list_notifications",
    description: "List notifications from allow-listed apps.",
  },
  {
    name: "search_notifications",
    description: "Search notifications from allow-listed apps.",
  },
  {
    name: "list_call_log",
    description: "List recent call history.",
  },
  {
    name: "make_call",
    description: "Place a phone call with optional dual-SIM selection.",
  },
  {
    name: "list_files",
    description: "List files in picked folders.",
  },
  {
    name: "search_files",
    description: "Search files inside picked folders.",
  },
  {
    name: "read_file_chunk",
    description: "Read a file chunk (up to 256 KB) from a picked folder.",
  },
  {
    name: "write_file_chunk",
    description: "Write a file chunk (up to 256 KB) into a picked folder.",
  },
  {
    name: "delete_file",
    description: "Delete a file inside a picked folder.",
  },
  {
    name: "list_cameras",
    description: "List available cameras and capabilities.",
  },
  {
    name: "take_photo",
    description: "Capture a JPEG photo from the selected camera.",
  },
];

export const ALLOWED_TOOL_NAMES = new Set(SUPPORTED_TOOLS.map((t) => t.name));

export function jsonResponse(body: unknown, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "Authorization, Content-Type, Accept, Mcp-Session-Id",
      "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
      ...extraHeaders,
    },
  });
}

export function isoNow(): string {
  return new Date().toISOString();
}

export function isValidFirestoreId(id: string): boolean {
  return /^[a-zA-Z0-9_-]{1,128}$/.test(id);
}

export function randomId(prefix: string): string {
  const bytes = new Uint8Array(12);
  crypto.getRandomValues(bytes);
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  return `${prefix}_${hex}`;
}
