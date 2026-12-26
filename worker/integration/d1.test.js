import assert from "node:assert/strict";
import { readFile, readdir } from "node:fs/promises";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { getPlatformProxy, unstable_splitSqlQuery } from "wrangler";
import worker from "../src/index.js";

test("Worker reads versions from a local D1 binding", async (t) => {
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

  await platform.env.DB.prepare("INSERT INTO app_versions (platform, allowed_version, recent_version) VALUES (?, ?, ?)")
    .bind("android", "1.2.0", "1.3.0")
    .run();

  const response = await worker.fetch(new Request("https://worker.test/version"), platform.env);
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), {
    ok: true,
    allowedVersion: "1.2.0",
    recentVersion: "1.3.0",
  });
  await platform.env.DB.prepare(
    "INSERT INTO app_versions (platform, allowed_version, recent_version) VALUES (?, ?, ?) " +
    "ON CONFLICT(platform) DO UPDATE SET recent_version = excluded.recent_version, updated_at = CURRENT_TIMESTAMP"
  ).bind("android", "2.0.0", "2.0.0").run();
  const updated = await worker.fetch(new Request("https://worker.test/version"), platform.env);
  assert.deepEqual(await updated.json(), { ok: true, allowedVersion: "1.2.0", recentVersion: "2.0.0" });
  assert.deepEqual(
    (await platform.env.DB.prepare("PRAGMA table_info(ticket_events)").all())
      .results.filter((column) => column.name === "client_event_id").map((column) => column.type),
    ["TEXT"]
  );
});
