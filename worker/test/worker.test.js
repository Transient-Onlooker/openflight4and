import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { DatabaseSync } from "node:sqlite";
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
