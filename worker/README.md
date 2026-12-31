# Phone MCP Cloudflare Worker

Stateless Streamable HTTP MCP server built on the official `@modelcontextprotocol/sdk` for the **Cloudflare Workers Free** plan.

## 1. Prerequisites (Free Tier)

1. Firebase project on the **Spark (free)** plan with:
   - **Authentication** → Google provider enabled
   - **Firestore** database: `ai-studio-android-phonemcp-2ff6d4de-38df-42cc-aa9b-bcaa4718efd8`
   - **Cloud Messaging (FCM)** enabled (Firebase Console → Project Settings → Cloud Messaging)
2. Service Account JSON key (Firebase Console → Project Settings → Service accounts → Generate new private key).
   - **Keep this secret.** Never put it in the Android app or git.
3. Cloudflare account on the **Workers Free** plan.

## 2. Install & Deploy

```bash
cd worker
npm install
npm run typecheck
npx wrangler login
npx wrangler secret put FIREBASE_SERVICE_ACCOUNT_JSON   # paste the entire JSON key
npx wrangler secret put KEY_PEPPER                      # optional random string for extra key hash defense
npm run deploy
```

Copy the deployed URL (e.g., `https://phone-mcp-worker.<your-subdomain>.workers.dev`) and paste it into the **Phone MCP** Android app under **Server URL**.

## 3. Optional Single-Owner Lock

Find your Firebase Auth UID (shown on the Android app Home screen header after Google Sign-In) and set `OWNER_UID` in `wrangler.toml`, then redeploy.

## 4. Connect an MCP Client

Endpoint: `POST https://<your-worker-url>/mcp`  
Header: `Authorization: Bearer <key-created-in-app>`

Quick test with `curl`:

```bash
curl https://<your-worker-url>/health

curl -X POST https://<your-worker-url>/mcp \
  -H "Authorization: Bearer pmcp_YOUR_KEY" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"device_status","arguments":{}}}'
```

## 5. Free-Tier Guardrails

- Stateless transport (no Durable Objects, no billing required).
- Cached RS256 service account OAuth token and Google JWK signing keys.
- Exponential backoff polling stays comfortably under 50 subrequests per request.
- Delivered command results are deleted immediately from Firestore (and swept after 10 minutes on the phone).
- Brute-force protection locks IPs after 8 failed key checks for 15 minutes.
