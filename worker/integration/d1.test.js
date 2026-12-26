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
