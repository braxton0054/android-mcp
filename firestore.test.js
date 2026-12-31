const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";
const DEVICE_ID = "dev_pixel_8";
const KEY_ID = "key_claude_01";
const CMD_ID = "cmd_001";
const VALID_HASH = "a".repeat(64);

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function nowMinus(ms = 2000) {
  return new Date(Date.now() - ms);
}

function nowPlus(ms = 60000) {
  return new Date(Date.now() + ms);
}

test("Global deny blocks unauthenticated access and serverSecurity collection", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("devices").get());
  await assertFails(unauthDb.collection("serverSecurity").doc("ratelimit_1").get());

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("serverSecurity").doc("ratelimit_1").get());
  await assertFails(aliceDb.collection("serverSecurity").doc("ratelimit_1").set({ count: 1 }));
});

test("Device registration: owner CRUD works, cross-user and invalid payloads fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = nowMinus(5000);

  const validDevice = {
    userId: ALICE_UID,
    deviceModel: "Pixel 8 Pro",
    manufacturer: "Google",
    androidVersion: "15",
    sdkInt: 35,
    accessEnabled: false,
    workerUrl: "https://phone-mcp.example.workers.dev",
    toolSwitches: { device_status: false },
    lastSeenAt: ts,
    createdAt: ts,
    updatedAt: ts,
  };

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("devices").doc(DEVICE_ID).set(validDevice)
  );
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("devices").get()
  );

  // Partial update flipping access & tool switch succeeds
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("devices").doc(DEVICE_ID).update({
      accessEnabled: true,
      toolSwitches: { device_status: true },
      lastSeenAt: nowMinus(1000),
      updatedAt: nowMinus(1000),
    })
  );

  // Immutable createdAt change fails
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("devices").doc(DEVICE_ID).update({
      createdAt: nowMinus(1000),
      updatedAt: nowMinus(1000),
    })
  );

  // Ghost field fails
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("devices").doc("dev_ghost").set({
      ...validDevice,
      isAdmin: true,
    })
  );

  // Cross-user read/write fails
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("devices").doc(DEVICE_ID).get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("devices").doc(DEVICE_ID).update({
      accessEnabled: false,
      updatedAt: nowMinus(1000),
    })
  );
});

test("API keys: client cannot create/delete/unrevoke, owner can read and revoke once", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = nowMinus(5000);

  // Client create forbidden (must go through Worker)
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).set({
      userId: ALICE_UID,
      name: "Agent 1",
      keyPrefix: "pmcp_abc123",
      keyHash: VALID_HASH,
      allowedTools: ["device_status"],
      revoked: false,
      expiresAt: nowPlus(86400000),
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Seed via admin bypass (simulates Worker service account)
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).set({
      userId: ALICE_UID,
      name: "Claude Desktop",
      keyPrefix: "pmcp_abc123",
      keyHash: VALID_HASH,
      allowedTools: ["device_status"],
      revoked: false,
      expiresAt: nowPlus(86400000),
      createdAt: ts,
      updatedAt: ts,
    });
  });

  // Owner can list and get
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).get());

  // Owner cannot mutate allowedTools or keyHash
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).update({
      allowedTools: ["device_status", "send_sms"],
      updatedAt: nowMinus(1000),
    })
  );

  // Owner can revoke
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).update({
      revoked: true,
      updatedAt: nowMinus(1000),
    })
  );

  // Cannot unrevoke
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).update({
      revoked: false,
      updatedAt: nowMinus(500),
    })
  );

  // Cannot delete
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("apiKeys").doc(KEY_ID).delete()
  );
});

test("Commands: client cannot create, claims PENDING->RUNNING once, locks terminal state", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = nowMinus(5000);

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).set({
      userId: ALICE_UID,
      deviceId: DEVICE_ID,
      keyId: KEY_ID,
      keyName: "Claude Desktop",
      tool: "device_status",
      args: {},
      status: "PENDING",
      expiresAt: nowPlus(60000),
      createdAt: ts,
      updatedAt: ts,
    });
  });

  // Client create denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("commands").doc("cmd_fake").set({
      userId: ALICE_UID,
      deviceId: DEVICE_ID,
      keyId: KEY_ID,
      keyName: "Fake",
      tool: "device_status",
      args: {},
      status: "PENDING",
      expiresAt: nowPlus(60000),
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Cross-user denied
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).get()
  );

  // Claim PENDING -> RUNNING succeeds
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).update({
      status: "RUNNING",
      claimedAt: nowMinus(1000),
      updatedAt: nowMinus(1000),
    })
  );

  // Double-claim RUNNING -> RUNNING denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).update({
      status: "RUNNING",
      claimedAt: nowMinus(500),
      updatedAt: nowMinus(500),
    })
  );

  // Transition RUNNING -> COMPLETED succeeds
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).update({
      status: "COMPLETED",
      updatedAt: nowMinus(500),
    })
  );

  // Terminal state lock: COMPLETED -> PENDING denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("commands").doc(CMD_ID).update({
      status: "PENDING",
      updatedAt: nowMinus(100),
    })
  );
});

test("Command results and append-only activity logs enforce ownership and immutability", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = nowMinus(2000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("commandResults").doc(CMD_ID).set({
      userId: ALICE_UID,
      commandId: CMD_ID,
      tool: "device_status",
      ok: true,
      data: { model: "Pixel 8 Pro", batteryPercent: 84 },
      expiresAt: nowPlus(600000),
      createdAt: ts,
    })
  );

  // Result update denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("commandResults").doc(CMD_ID).update({
      ok: false,
    })
  );

  // Owner can delete delivered/expired result
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("commandResults").doc(CMD_ID).delete()
  );

  // Activity log create & no-update
  const logRef = aliceDb.collection("users").doc(ALICE_UID).collection("activityLogs").doc("log_1");
  await assertSucceeds(
    logRef.set({
      userId: ALICE_UID,
      keyName: "Claude Desktop",
      tool: "device_status",
      outcome: "SUCCESS",
      detail: "Returned device status",
      isoTimestamp: "2026-12-27T19:01:30.000Z",
      createdAt: ts,
    })
  );
  await assertFails(logRef.update({ outcome: "DENIED" }));
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("activityLogs").get());
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("activityLogs").doc("log_bad").set({
      userId: ALICE_UID,
      keyName: "Bad",
      tool: "device_status",
      outcome: "INVALID",
      detail: "Bad outcome",
      isoTimestamp: "2026-12-27T19:01:30.000Z",
      createdAt: ts,
    })
  );
});

test("Approvals: owner can approve before expiry, expired approvals cannot be approved, terminal states lock", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = nowMinus(2000);

  const validApprovalRef = aliceDb.collection("users").doc(ALICE_UID).collection("approvals").doc("cmd_sens_1");
  await assertSucceeds(
    validApprovalRef.set({
      userId: ALICE_UID,
      commandId: "cmd_sens_1",
      keyId: KEY_ID,
      keyName: "Claude Desktop",
      tool: "send_sms",
      summary: "Send SMS to +15551234567",
      details: { recipient: "+15551234567", text: "Running 10 min late" },
      status: "PENDING",
      expiresAt: nowPlus(60000),
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Cross-user cannot read or approve
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("approvals").doc("cmd_sens_1").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("approvals").doc("cmd_sens_1").update({
      status: "APPROVED",
      decidedAt: nowMinus(500),
      updatedAt: nowMinus(500),
    })
  );

  // Cannot tamper with summary/details while approving
  await assertFails(
    validApprovalRef.update({
      status: "APPROVED",
      summary: "Tampered text",
      decidedAt: nowMinus(500),
      updatedAt: nowMinus(500),
    })
  );

  // Owner approves before expiry
  await assertSucceeds(
    validApprovalRef.update({
      status: "APPROVED",
      decidedAt: nowMinus(500),
      updatedAt: nowMinus(500),
    })
  );

  // Terminal state locked: cannot flip APPROVED -> DENIED
  await assertFails(
    validApprovalRef.update({
      status: "DENIED",
      decidedAt: nowMinus(200),
      updatedAt: nowMinus(200),
    })
  );

  // Expired approval cannot be approved (server clock check), can only be marked EXPIRED/DENIED
  const expiredApprovalRef = aliceDb.collection("users").doc(ALICE_UID).collection("approvals").doc("cmd_sens_2");
  await assertSucceeds(
    expiredApprovalRef.set({
      userId: ALICE_UID,
      commandId: "cmd_sens_2",
      keyId: KEY_ID,
      keyName: "Claude Desktop",
      tool: "make_call",
      summary: "Call +15551234567",
      details: { recipient: "+15551234567" },
      status: "PENDING",
      expiresAt: nowMinus(1000),
      createdAt: nowMinus(65000),
      updatedAt: nowMinus(65000),
    })
  );
  await assertFails(
    expiredApprovalRef.update({
      status: "APPROVED",
      decidedAt: nowMinus(200),
      updatedAt: nowMinus(200),
    })
  );
  await assertSucceeds(
    expiredApprovalRef.update({
      status: "EXPIRED",
      decidedAt: nowMinus(200),
      updatedAt: nowMinus(200),
    })
  );
});
