import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { DatabaseSync } from "node:sqlite";
import { webcrypto } from "node:crypto";
import test from "node:test";
import worker from "../src/index.js";

function versionDatabase(row) {
  return {
    prepare(sql) {
      assert.equal(sql, "SELECT allowed_version, recent_version FROM app_versions WHERE platform = ?");
      return {
        bind(platform) {
          assert.equal(platform, "android");
          return { first: async () => row };
        }
      };
    }
  };
}

async function responseBody(response) {
  return response.json();
}

function localDatabase(database) {
  return {
    prepare(sql) {
      let values = [];
      return {
        bind(...params) {
          values = params;
          return this;
        },
        async first() {
          return database.prepare(sql).get(...values) ?? null;
        },
        async run() {
          return database.prepare(sql).run(...values);
        }
      };
    },
    async batch(statements) {
      database.exec("BEGIN");
      try {
        const results = [];
        for (const statement of statements) results.push(await statement.run());
        database.exec("COMMIT");
        return results;
      } catch (error) {
        database.exec("ROLLBACK");
        throw error;
      }
    }
  };
}

async function authenticatedTicketFixture(t, database) {
  const { publicKey, privateKey } = await webcrypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );
  const kid = `local-test-${crypto.randomUUID()}`;
  const jwk = await webcrypto.subtle.exportKey("jwk", publicKey);
  jwk.kid = kid;
  t.mock.method(globalThis, "fetch", async () => new Response(JSON.stringify({ keys: [jwk] }), {
    headers: { "cache-control": "max-age=0" }
  }));
  return {
    env: { DB: localDatabase(database), FIREBASE_PROJECT_ID: "local-test" },
    makeRequest: async (uid, clientEventId, delta = 2) => new Request("https://worker.test/tickets/events", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${await firebaseToken(privateKey, uid, kid)}`,
        "Content-Type": "application/json"
      },
      body: JSON.stringify({ clientEventId, eventCode: "C", delta })
    })
  };
}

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
  const signature = await webcrypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    privateKey,
    new TextEncoder().encode(signingInput)
  );
  return `${signingInput}.${encodeBase64Url(Buffer.from(signature))}`;
}

test("OPTIONS returns the local CORS preflight response", async () => {
  const response = await worker.fetch(new Request("https://worker.test/anything", { method: "OPTIONS" }), {});

  assert.equal(response.status, 200);
  assert.deepEqual(await responseBody(response), { ok: true });
  assert.equal(response.headers.get("Access-Control-Allow-Origin"), "*");
});

test("GET /version returns the configured Android versions", async () => {
  const response = await worker.fetch(new Request("https://worker.test/version"), {
    DB: versionDatabase({ allowed_version: "1.2.0", recent_version: "1.3.0" })
  });

  assert.equal(response.status, 200);
  assert.deepEqual(await responseBody(response), {
    ok: true,
    allowedVersion: "1.2.0",
    recentVersion: "1.3.0"
  });
});

test("GET /version returns 404 when the local fixture has no Android row", async () => {
  const response = await worker.fetch(new Request("https://worker.test/version"), {
    DB: versionDatabase(null)
  });

  assert.equal(response.status, 404);
  assert.deepEqual(await responseBody(response), { ok: false, error: "Version row not found" });
});

test("unknown paths return a deterministic 404", async () => {
  const response = await worker.fetch(new Request("https://worker.test/not-a-route"), {});

  assert.equal(response.status, 404);
  assert.deepEqual(await responseBody(response), { ok: false, error: "Not found" });
});

test("migrations create the expected schema and can be reapplied locally", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());

  for (const migration of ["0001_accounts_and_tickets.sql", "0002_ticket_event_codes.sql", "0003_app_versions.sql"]) {
    const sql = await readFile(new URL(`../migrations/${migration}`, import.meta.url), "utf8");
    database.exec(sql);
    database.exec(sql);
  }

  const tables = database.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name").all();
  assert.deepEqual(tables.map(({ name }) => name), ["app_versions", "ticket_events", "user_tickets", "users"]);

  const columns = database.prepare("PRAGMA table_info(ticket_events)").all().map(({ name }) => name);
  assert.ok(columns.includes("counterparty_user_code"));
  assert.ok(columns.includes("client_created_at"));
  assert.equal(database.prepare("SELECT 1 AS value").get().value, 1);
});

test("version migration preserves an existing version table and rows", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());
  database.exec("CREATE TABLE app_versions (platform TEXT PRIMARY KEY, allowed_version TEXT, recent_version TEXT, updated_at TEXT)");
  database.exec("INSERT INTO app_versions VALUES ('android', '1.0', '1.1', 'existing')");
  const sql = await readFile(new URL("../migrations/0003_app_versions.sql", import.meta.url), "utf8");
  database.exec(sql);
  assert.equal(database.prepare("SELECT recent_version FROM app_versions WHERE platform = 'android'").get().recent_version, "1.1");
});

test("duplicate ticket event returns the owner's current balance and rejects another owner", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());
  for (const migration of ["0001_accounts_and_tickets.sql", "0002_ticket_event_codes.sql", "0003_app_versions.sql"]) {
    database.exec(await readFile(new URL(`../migrations/${migration}`, import.meta.url), "utf8"));
  }
  database.exec("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB'), ('other', 'OF-CCCC-DDDD')");
  database.exec("INSERT INTO user_tickets (firebase_uid, ticket_count) VALUES ('owner', 18), ('other', 7)");
  database.exec("INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id) VALUES ('owner', 'C', 2, 12, 'replayed-event')");

  const { publicKey, privateKey } = await webcrypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );
  const kid = "local-test-key";
  const jwk = await webcrypto.subtle.exportKey("jwk", publicKey);
  jwk.kid = kid;
  t.mock.method(globalThis, "fetch", async () => new Response(JSON.stringify({ keys: [jwk] }), {
    headers: { "cache-control": "max-age=0" }
  }));

  const env = { DB: localDatabase(database), FIREBASE_PROJECT_ID: "local-test" };
  const makeRequest = async (uid, delta = 2) => new Request("https://worker.test/tickets/events", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${await firebaseToken(privateKey, uid, kid)}`,
      "Content-Type": "application/json"
    },
    body: JSON.stringify({ clientEventId: "replayed-event", eventCode: "C", delta })
  });

  const ownedResponse = await worker.fetch(await makeRequest("owner"), env);
  assert.equal(ownedResponse.status, 200);
  assert.deepEqual(await responseBody(ownedResponse), { ok: true, ticketCount: 18 });
  assert.equal(database.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'replayed-event'").get().count, 1);

  const mismatchedResponse = await worker.fetch(await makeRequest("owner", 5), env);
  assert.equal(mismatchedResponse.status, 409);
  assert.deepEqual(await responseBody(mismatchedResponse), { ok: false, error: "Client event ID already used" });

  const foreignResponse = await worker.fetch(await makeRequest("other"), env);
  assert.equal(foreignResponse.status, 409);
  assert.deepEqual(await responseBody(foreignResponse), { ok: false, error: "Client event ID already used" });
  assert.equal(database.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'other'").get().ticket_count, 7);
});

test("concurrent distinct ticket events preserve every delta", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());
  for (const migration of ["0001_accounts_and_tickets.sql", "0002_ticket_event_codes.sql", "0003_app_versions.sql"]) {
    database.exec(await readFile(new URL(`../migrations/${migration}`, import.meta.url), "utf8"));
  }
  database.exec("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB');");
  const { env, makeRequest } = await authenticatedTicketFixture(t, database);

  const responses = await Promise.all([1, 2, 3].map((delta) =>
    makeRequest("owner", `distinct-${delta}`, delta).then((request) => worker.fetch(request, env))));

  assert.deepEqual(responses.map((response) => response.status), [200, 200, 200]);
  assert.equal(database.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").get().ticket_count, 6);
  assert.equal(database.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE firebase_uid = 'owner'").get().count, 3);
});

test("concurrent retries apply the same ticket event only once", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());
  for (const migration of ["0001_accounts_and_tickets.sql", "0002_ticket_event_codes.sql", "0003_app_versions.sql"]) {
    database.exec(await readFile(new URL(`../migrations/${migration}`, import.meta.url), "utf8"));
  }
  database.exec("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB'); INSERT INTO user_tickets VALUES ('owner', 10, CURRENT_TIMESTAMP);");
  const { env, makeRequest } = await authenticatedTicketFixture(t, database);
  const responses = await Promise.all(Array.from({ length: 8 }, () =>
    makeRequest("owner", "same-event", 3).then((request) => worker.fetch(request, env))));

  assert.ok(responses.every((response) => response.status === 200));
  assert.equal(database.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").get().ticket_count, 13);
  assert.equal(database.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'same-event'").get().count, 1);
});

test("ticket event batch rolls back the balance when event insertion fails", async (t) => {
  const database = new DatabaseSync(":memory:");
  t.after(() => database.close());
  for (const migration of ["0001_accounts_and_tickets.sql", "0002_ticket_event_codes.sql", "0003_app_versions.sql"]) {
    database.exec(await readFile(new URL(`../migrations/${migration}`, import.meta.url), "utf8"));
  }
  database.exec("INSERT INTO users (firebase_uid, user_code) VALUES ('owner', 'OF-AAAA-BBBB'); INSERT INTO user_tickets VALUES ('owner', 10, CURRENT_TIMESTAMP); CREATE TRIGGER reject_ticket_event BEFORE INSERT ON ticket_events BEGIN SELECT RAISE(ABORT, 'event rejected'); END;");
  const { env, makeRequest } = await authenticatedTicketFixture(t, database);
  await assert.rejects(worker.fetch(await makeRequest("owner", "rejected-event", 4), env), /event rejected/);
  assert.equal(database.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = 'owner'").get().ticket_count, 10);
  assert.equal(database.prepare("SELECT COUNT(*) AS count FROM ticket_events WHERE client_event_id = 'rejected-event'").get().count, 0);
});
