import assert from "node:assert/strict";
import { webcrypto } from "node:crypto";
import { readFile, readdir } from "node:fs/promises";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { getPlatformProxy, unstable_splitSqlQuery } from "wrangler";
import worker from "../src/index.js";

function encodeBase64Url(value) {
  return Buffer.from(value).toString("base64url");
}

async function firebaseToken(privateKey, uid, kid) {
  const header = encodeBase64Url(JSON.stringify({ alg: "RS256", kid, typ: "JWT" }));
  const payload = encodeBase64Url(JSON.stringify({
    aud: "local-test",
    iss: "https://securetoken.google.com/local-test",
    exp: Math.floor(Date.now() / 1000) + 3600,
    user_id: uid
  }));
  const signingInput = `${header}.${payload}`;
  const signature = await webcrypto.subtle.sign("RSASSA-PKCS1-v1_5", privateKey, new TextEncoder().encode(signingInput));
  return `${signingInput}.${encodeBase64Url(Buffer.from(signature))}`;
}

async function authenticatedRequests(t, uid = "owner") {
  const { publicKey, privateKey } = await webcrypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );
  const kid = `local-d1-${crypto.randomUUID()}`;
  const jwk = await webcrypto.subtle.exportKey("jwk", publicKey);
  jwk.kid = kid;
  t.mock.method(globalThis, "fetch", async () => new Response(JSON.stringify({ keys: [jwk] }), {
    headers: { "cache-control": "max-age=0" }
  }));
  return async (clientEventId, delta) => new Request("https://worker.test/tickets/events", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${await firebaseToken(privateKey, uid, kid)}`,
      "Content-Type": "application/json"
    },
    body: JSON.stringify({ clientEventId, eventCode: "C", delta })
  });
}

async function authenticatedRedeemRequests(t, uid = "owner") {
  const { publicKey, privateKey } = await webcrypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );
  const kid = `local-d1-redeem-${crypto.randomUUID()}`;
  const jwk = await webcrypto.subtle.exportKey("jwk", publicKey);
  jwk.kid = kid;
  t.mock.method(globalThis, "fetch", async () => new Response(JSON.stringify({ keys: [jwk] }), {
    headers: { "cache-control": "max-age=0" }
  }));
  return async (code) => new Request("https://worker.test/redeem", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${await firebaseToken(privateKey, uid, kid)}`,
      "Content-Type": "application/json"
    },
    body: JSON.stringify({ code })
  });
}

async function localD1(t) {
  const platform = await getPlatformProxy({
    configPath: fileURLToPath(new URL("../wrangler.toml", import.meta.url)),
    persist: false,
    remoteBindings: false,
  });
  t.after(() => platform.dispose());
  const migrations = new URL("../migrations/", import.meta.url);
  for (const name of (await readdir(migrations)).filter((file) => file.endsWith(".sql")).sort()) {
    const sql = await readFile(new URL(name, migrations), "utf8");
    await platform.env.DB.batch(unstable_splitSqlQuery(sql).map((statement) => platform.env.DB.prepare(statement)));
  }
  return { ...platform.env, FIREBASE_PROJECT_ID: "local-test" };
}

test("Worker reads versions from a local D1 binding", async (t) => {
  const env = await localD1(t);

  await env.DB.prepare("INSERT INTO app_versions (platform, allowed_version, recent_version) VALUES (?, ?, ?)")
    .bind("android", "1.2.0", "1.3.0")
    .run();

  const response = await worker.fetch(new Request("https://worker.test/version"), env);
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), {
    ok: true,
    allowedVersion: "1.2.0",
    recentVersion: "1.3.0",
  });
  await env.DB.prepare(
    "INSERT INTO app_versions (platform, allowed_version, recent_version) VALUES (?, ?, ?) " +
    "ON CONFLICT(platform) DO UPDATE SET recent_version = excluded.recent_version, updated_at = CURRENT_TIMESTAMP"
  ).bind("android", "2.0.0", "2.0.0").run();
  const updated = await worker.fetch(new Request("https://worker.test/version"), env);
  assert.deepEqual(await updated.json(), { ok: true, allowedVersion: "1.2.0", recentVersion: "2.0.0" });
  assert.deepEqual(
    (await env.DB.prepare("PRAGMA table_info(ticket_events)").all())
      .results.filter((column) => column.name === "client_event_id").map((column) => column.type),
    ["TEXT"]
  );
});

test("local D1 preserves concurrent distinct ticket event deltas", async (t) => {
  const env = await localD1(t);
  await env.DB.prepare("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB')").run();
  const makeRequest = await authenticatedRequests(t);
  const responses = await Promise.all([1, 2, 3].map(async (delta) =>
    worker.fetch(await makeRequest(`distinct-${delta}`, delta), env)));

  assert.ok(responses.every((response) => response.status === 200));
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 6);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE firebase_uid = 'owner'").first()).count, 3);
});

test("local D1 applies duplicate concurrent retries once and rejects mismatched retries", async (t) => {
  const env = await localD1(t);
  await env.DB.prepare("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB')").run();
  const makeRequest = await authenticatedRequests(t);
  const responses = await Promise.all(Array.from({ length: 8 }, () =>
    makeRequest("same-event", 3).then((request) => worker.fetch(request, env))));

  assert.ok(responses.every((response) => response.status === 200));
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 3);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'same-event'").first()).count, 1);
  const mismatch = await worker.fetch(await makeRequest("same-event", 4), env);
  assert.equal(mismatch.status, 409);
});

test("local D1 rolls back ticket balance when event insertion fails", async (t) => {
  const env = await localD1(t);
  const makeRequest = await authenticatedRequests(t);
  await env.DB.prepare("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB')").run();
  await env.DB.prepare("INSERT INTO user_tickets (firebase_uid, ticket_count) VALUES ('owner', 10)").run();
  await env.DB.prepare("CREATE TRIGGER reject_ticket_event BEFORE INSERT ON ticket_events BEGIN SELECT RAISE(ABORT, 'event rejected'); END").run();

  await assert.rejects(worker.fetch(await makeRequest("rejected-event", 4), env), /event rejected/);
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 10);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'rejected-event'").first()).count, 0);
});

test("local D1 applies repeated signed-in redemption only once", async (t) => {
  const env = await localD1(t);
  const makeRequest = await authenticatedRedeemRequests(t);
  const first = await worker.fetch(await makeRequest("ADMIN10"), env);
  const retry = await worker.fetch(await makeRequest("ADMIN10"), env);

  assert.deepEqual(await first.json(), { ok: true, rewardAmount: 10, ticketCount: 10 });
  assert.deepEqual(await retry.json(), { ok: true, rewardAmount: 10, ticketCount: 10 });
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'redeem:owner:ADMIN10'").first()).count, 1);
});

test("anonymous redemption keeps its response and does not create a balance or event", async (t) => {
  const env = await localD1(t);
  const response = await worker.fetch(new Request("https://worker.test/redeem", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code: "ADMIN10" })
  }), env);

  assert.deepEqual(await response.json(), { ok: true, rewardAmount: 10 });
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM user_tickets").first()).count, 0);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events").first()).count, 0);
});

test("local D1 concurrent distinct redemptions retain every balance delta", async (t) => {
  const env = await localD1(t);
  const makeRequest = await authenticatedRedeemRequests(t);
  const responses = await Promise.all(["ADMIN", "ADMIN10", "ADMIN100"].map(async (code) =>
    worker.fetch(await makeRequest(code), env)));

  assert.ok(responses.every((response) => response.status === 200));
  assert.ok((await Promise.all(responses.map((response) => response.json()))).every((body) => body.ok));
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 111);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE firebase_uid = 'owner'").first()).count, 3);
});

test("local D1 concurrent retries of the same redemption credit once", async (t) => {
  const env = await localD1(t);
  const makeRequest = await authenticatedRedeemRequests(t);
  const responses = await Promise.all(Array.from({ length: 8 }, () =>
    makeRequest("ADMIN100").then((request) => worker.fetch(request, env))));

  assert.ok(responses.every((response) => response.status === 200));
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 100);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'redeem:owner:ADMIN100'").first()).count, 1);
});

test("local D1 redemption event ID collision owned by another user never credits", async (t) => {
  const env = await localD1(t);
  await env.DB.prepare("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB'), ('other', 'OF-CCCC-DDDD')").run();
  await env.DB.prepare("INSERT INTO user_tickets (firebase_uid, ticket_count) VALUES ('owner', 7), ('other', 3)").run();
  await env.DB.prepare("INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id) VALUES ('other', 'C', 1, 3, 'redeem:owner:ADMIN10')").run();
  const makeRequest = await authenticatedRedeemRequests(t);

  const response = await worker.fetch(await makeRequest("ADMIN10"), env);
  assert.equal(response.status, 409);
  assert.deepEqual(await response.json(), { ok: false, error: "Client event ID already used" });
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 7);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'redeem:owner:ADMIN10'").first()).count, 1);
});

test("local D1 redemption rolls back balance when event insertion fails", async (t) => {
  const env = await localD1(t);
  await env.DB.prepare("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB')").run();
  await env.DB.prepare("INSERT INTO user_tickets (firebase_uid, ticket_count) VALUES ('owner', 10)").run();
  await env.DB.prepare("CREATE TRIGGER reject_redeem_event BEFORE INSERT ON ticket_events BEGIN SELECT RAISE(ABORT, 'event rejected'); END").run();
  const makeRequest = await authenticatedRedeemRequests(t);

  await assert.rejects(worker.fetch(await makeRequest("ADMIN10"), env), /event rejected/);
  assert.equal((await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").first()).ticket_count, 10);
  assert.equal((await env.DB.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'redeem:owner:ADMIN10'").first()).count, 0);
});
