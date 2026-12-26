const GOOGLE_CERTS_URL = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";
const USER_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

let cachedGoogleKeys = null;
let cachedGoogleKeysUntil = 0;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (request.method === "OPTIONS") return jsonResponse({ ok: true });
      if (request.method === "GET" && url.pathname === "/version") return handleVersion(env);
      if (request.method === "POST" && url.pathname === "/auth/session") return handleSession(request, env);
      if (request.method === "GET" && url.pathname === "/me") return handleMe(request, env);
      if (request.method === "POST" && url.pathname === "/tickets/merge") return handleTicketMerge(request, env);
      if (request.method === "POST" && url.pathname === "/tickets/events") return handleTicketEvent(request, env);
      if (request.method === "POST" && url.pathname === "/tickets/transfer") return handleTicketTransfer(request, env);
      if (request.method === "POST" && url.pathname === "/redeem") return handleRedeem(request, env);
      return jsonResponse({ ok: false, error: "Not found" }, 404);
    } catch (error) {
      if (error instanceof HttpError) {
        return jsonResponse({ ok: false, error: error.message }, error.status);
      }
      return jsonResponse({ ok: false, error: error.message || "Internal error" }, 500);
    }
  }
};

class HttpError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

async function handleVersion(env) {
  const row = await env.DB.prepare(
    "SELECT allowed_version, recent_version FROM app_versions WHERE platform = ?"
  ).bind("android").first();
  if (!row) return jsonResponse({ ok: false, error: "Version row not found" }, 404);
  return jsonResponse({
    ok: true,
    allowedVersion: row.allowed_version,
    recentVersion: row.recent_version
  });
}

async function handleSession(request, env) {
  const auth = await getFirebaseUidResult(request, env);
  if (!auth.uid) {
    return jsonResponse({ ok: false, error: auth.error || "Unauthorized" }, auth.status || 401);
  }
  const uid = auth.uid;
  const user = await ensureUser(env, uid);
  const tickets = await ensureTicketRow(env, uid);
  return jsonResponse({ ok: true, firebaseUid: uid, userCode: user.user_code, ticketCount: tickets.ticket_count });
}

async function handleMe(request, env) {
  const auth = await getFirebaseUidResult(request, env);
  if (!auth.uid) {
    return jsonResponse({ ok: false, error: auth.error || "Unauthorized" }, auth.status || 401);
  }
  const uid = auth.uid;
  const user = await ensureUser(env, uid);
  const tickets = await ensureTicketRow(env, uid);
  return jsonResponse({ ok: true, firebaseUid: uid, userCode: user.user_code, ticketCount: tickets.ticket_count });
}

async function handleTicketMerge(request, env) {
  const uid = await requireFirebaseUid(request, env);
  await ensureUser(env, uid);
  const body = await request.json().catch(() => ({}));
  const localTicketCount = safeInt(body.localTicketCount, 0);
  await ensureTicketRow(env, uid);
  const clientEventId = `merge:${uid}:${crypto.randomUUID()}`;
  await env.DB.batch([
    env.DB.prepare(
      "INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id, detail) " +
      "SELECT firebase_uid, 'I', ? - ticket_count, ?, ?, ? || ticket_count FROM user_tickets " +
      "WHERE firebase_uid = ? AND ticket_count < ?"
    ).bind(localTicketCount, localTicketCount, clientEventId, `Login merge local=${localTicketCount} server=`, uid, localTicketCount),
    env.DB.prepare(
      "UPDATE user_tickets SET ticket_count = MAX(ticket_count, ?), updated_at = CURRENT_TIMESTAMP WHERE firebase_uid = ?"
    ).bind(localTicketCount, uid)
  ]);
  const current = await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(uid).first();
  return jsonResponse({ ok: true, ticketCount: current.ticket_count });
}

async function handleTicketEvent(request, env) {
  const uid = await requireFirebaseUid(request, env);
  await ensureUser(env, uid);
  const body = await request.json().catch(() => ({}));
  const clientEventId = String(body.clientEventId || "");
  const eventCode = String(body.eventCode || "");
  const delta = safeInt(body.delta, 0);
  if (!clientEventId || !eventCode || delta === 0) {
    return jsonResponse({ ok: false, error: "Invalid ticket event" }, 400);
  }

  await ensureTicketRow(env, uid);
  const results = await env.DB.batch([
    env.DB.prepare(
      "UPDATE user_tickets SET ticket_count = MAX(0, ticket_count + ?), updated_at = CURRENT_TIMESTAMP " +
      "WHERE firebase_uid = ? AND NOT EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id = ?)"
    ).bind(delta, uid, clientEventId),
    env.DB.prepare(
      "INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id, detail, client_created_at) " +
      "SELECT ?, ?, ?, ticket_count, ?, ?, ? FROM user_tickets WHERE firebase_uid = ? " +
      "AND NOT EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id = ?)"
    ).bind(uid, eventCode, delta, clientEventId, String(body.detail || ""), safeInt(body.createdAt, 0), uid, clientEventId)
  ]);
  const inserted = results[1].meta?.changes ?? results[1].changes ?? 0;
  if (inserted === 0) {
    const existing = await env.DB.prepare(
      "SELECT firebase_uid, event_code, delta FROM ticket_events WHERE client_event_id = ?"
    ).bind(clientEventId).first();
    if (!existing || existing.firebase_uid !== uid || existing.event_code !== eventCode || existing.delta !== delta) {
      return jsonResponse({ ok: false, error: "Client event ID already used" }, 409);
    }
  }
  const current = await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(uid).first();
  return jsonResponse({ ok: true, ticketCount: current.ticket_count });
}

async function handleTicketTransfer(request, env) {
  const uid = await requireFirebaseUid(request, env);
  await ensureUser(env, uid);
  const body = await request.json().catch(() => ({}));
  const amount = safeInt(body.amount, 0);
  const targetUserCode = String(body.targetUserCode || "").trim().toUpperCase();
  if (amount <= 0 || !targetUserCode) return jsonResponse({ ok: false, error: "Invalid transfer" }, 400);

  const target = await env.DB.prepare("SELECT firebase_uid FROM users WHERE user_code = ?").bind(targetUserCode).first();
  if (!target || target.firebase_uid === uid) return jsonResponse({ ok: false, error: "Invalid target user" }, 400);

  await ensureTicketRow(env, uid);
  await ensureTicketRow(env, target.firebase_uid);
  const senderUserCode = await getUserCode(env, uid);
  // Without a caller-provided ID, retries cannot be deduplicated because each request gets a new ID.
  const clientEventId = String(body.clientEventId || crypto.randomUUID());
  const receiverEventId = `${clientEventId}:receiver`;

  await env.DB.batch([
    env.DB.prepare(
      "INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id, counterparty_user_code, detail) " +
      "SELECT firebase_uid, 'B1', ?, ticket_count - ?, ?, ?, ? FROM user_tickets " +
      "WHERE firebase_uid = ? AND ticket_count >= ? " +
      "AND NOT EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id IN (?, ?))"
    ).bind(-amount, amount, clientEventId, targetUserCode, `Transfer to ${targetUserCode}`, uid, amount, clientEventId, receiverEventId),
    env.DB.prepare(
      "UPDATE user_tickets SET ticket_count = ticket_count - ?, updated_at = CURRENT_TIMESTAMP " +
      "WHERE firebase_uid = ? AND changes() = 1"
    ).bind(amount, uid),
    env.DB.prepare(
      "UPDATE user_tickets SET ticket_count = ticket_count + ?, updated_at = CURRENT_TIMESTAMP " +
      "WHERE firebase_uid = ? AND changes() = 1"
    ).bind(amount, target.firebase_uid),
    env.DB.prepare(
      "INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id, counterparty_user_code, detail) " +
      "SELECT ?, 'B2', ?, ticket_count, ?, ?, ? FROM user_tickets " +
      "WHERE firebase_uid = ? AND changes() = 1 " +
      "AND EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id = ? AND firebase_uid = ? AND event_code = 'B1')"
    ).bind(target.firebase_uid, amount, receiverEventId, senderUserCode, `Transfer from ${senderUserCode}`, target.firebase_uid, clientEventId, uid)
  ]);

  const events = await env.DB.prepare(
    "SELECT firebase_uid, event_code, delta, client_event_id, counterparty_user_code FROM ticket_events " +
    "WHERE client_event_id IN (?, ?)"
  ).bind(clientEventId, receiverEventId).all();
  const senderEvent = events.results.find((event) => event.client_event_id === clientEventId);
  const receiverEvent = events.results.find((event) => event.client_event_id === receiverEventId);
  if (senderEvent || receiverEvent) {
    if (
      senderEvent?.firebase_uid !== uid || senderEvent.event_code !== "B1" || senderEvent.delta !== -amount || senderEvent.counterparty_user_code !== targetUserCode ||
      receiverEvent?.firebase_uid !== target.firebase_uid || receiverEvent.event_code !== "B2" || receiverEvent.delta !== amount || receiverEvent.counterparty_user_code !== senderUserCode
    ) return jsonResponse({ ok: false, error: "Client event ID already used" }, 409);
  }
  const current = await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(uid).first();
  if (!senderEvent) {
    if (current.ticket_count < amount) return jsonResponse({ ok: false, error: "Not enough tickets" }, 400);
    return jsonResponse({ ok: false, error: "Client event ID already used" }, 409);
  }
  return jsonResponse({ ok: true, ticketCount: current.ticket_count });
}

async function getUserCode(env, uid) {
  const user = await env.DB.prepare("SELECT user_code FROM users WHERE firebase_uid = ?").bind(uid).first();
  return user?.user_code || "";
}

async function handleRedeem(request, env) {
  const authUid = await optionalFirebaseUid(request, env);
  const body = await request.json().catch(() => ({}));
  const code = String(body.code || "").trim().toUpperCase();
  if (!code) return jsonResponse({ ok: false, error: "Code is required" }, 400);

  const rewardAmount = code === "ADMIN100" ? 100 : code === "ADMIN10" ? 10 : code === "ADMIN" ? 1 : 0;
  if (rewardAmount <= 0) return jsonResponse({ ok: false, error: "Invalid code" }, 404);

  if (!authUid) return jsonResponse({ ok: true, rewardAmount });
  await ensureUser(env, authUid);
  await ensureTicketRow(env, authUid);
  const clientEventId = `redeem:${authUid}:${code}`;
  const results = await env.DB.batch([
    env.DB.prepare(
      "UPDATE user_tickets SET ticket_count = ticket_count + ?, updated_at = CURRENT_TIMESTAMP " +
      "WHERE firebase_uid = ? AND NOT EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id = ?)"
    ).bind(rewardAmount, authUid, clientEventId),
    env.DB.prepare(
      "INSERT INTO ticket_events (firebase_uid, event_code, delta, balance_after, client_event_id, detail) " +
      "SELECT ?, 'C', ?, ticket_count, ?, ? FROM user_tickets WHERE firebase_uid = ? " +
      "AND NOT EXISTS (SELECT 1 FROM ticket_events WHERE client_event_id = ?)"
    ).bind(authUid, rewardAmount, clientEventId, `Redeem ${code}`, authUid, clientEventId)
  ]);
  if ((results[1].meta?.changes ?? results[1].changes ?? 0) === 0) {
    const existing = await env.DB.prepare(
      "SELECT firebase_uid, event_code, delta FROM ticket_events WHERE client_event_id = ?"
    ).bind(clientEventId).first();
    if (!existing || existing.firebase_uid !== authUid || existing.event_code !== "C" || existing.delta !== rewardAmount) {
      return jsonResponse({ ok: false, error: "Client event ID already used" }, 409);
    }
  }
  const current = await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(authUid).first();
  const ticketCount = current.ticket_count;
  return jsonResponse({ ok: true, rewardAmount, ticketCount });
}

async function ensureUser(env, uid) {
  let user = await env.DB.prepare("SELECT firebase_uid, user_code FROM users WHERE firebase_uid = ?").bind(uid).first();
  if (user) return user;
  for (let i = 0; i < 8; i++) {
    const userCode = generateUserCode();
    await env.DB.prepare("INSERT OR IGNORE INTO users (firebase_uid, user_code) VALUES (?, ?)").bind(uid, userCode).run();
    user = await env.DB.prepare("SELECT firebase_uid, user_code FROM users WHERE firebase_uid = ?").bind(uid).first();
    if (user) return user;
  }
  throw new Error("Could not generate user code");
}

async function ensureTicketRow(env, uid) {
  let row = await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(uid).first();
  if (row) return row;
  await env.DB.prepare("INSERT OR IGNORE INTO user_tickets (firebase_uid, ticket_count) VALUES (?, 0)").bind(uid).run();
  return await env.DB.prepare("SELECT ticket_count FROM user_tickets WHERE firebase_uid = ?").bind(uid).first();
}

async function requireFirebaseUid(request, env) {
  const result = await getFirebaseUidResult(request, env);
  if (!result.uid) {
    throw new HttpError(result.status || 401, result.error || "Unauthorized");
  }
  return result.uid;
}

async function optionalFirebaseUid(request, env) {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return null;
  const token = header.slice("Bearer ".length).trim();
  const verification = await verifyFirebaseToken(token, env);
  return verification.payload?.user_id || verification.payload?.sub || null;
}

async function getFirebaseUidResult(request, env) {
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) {
    return { uid: null, error: "Missing bearer token", status: 401 };
  }
  const token = header.slice("Bearer ".length).trim();
  const verification = await verifyFirebaseToken(token, env);
  if (!verification.payload) {
    return { uid: null, error: verification.error || "Invalid Firebase token", status: 401 };
  }
  const uid = verification.payload.user_id || verification.payload.sub || null;
  if (!uid) {
    return { uid: null, error: "Firebase token has no user id", status: 401 };
  }
  return { uid, error: null, status: 200 };
}

async function verifyFirebaseToken(token, env) {
  const projectId = env.FIREBASE_PROJECT_ID;
  if (!projectId) throw new HttpError(500, "FIREBASE_PROJECT_ID is not configured");
  const [encodedHeader, encodedPayload, encodedSignature] = token.split(".");
  if (!encodedHeader || !encodedPayload || !encodedSignature) {
    return { payload: null, error: "Malformed Firebase token" };
  }
  const header = JSON.parse(base64UrlDecodeToString(encodedHeader));
  const payload = JSON.parse(base64UrlDecodeToString(encodedPayload));
  if (payload.aud !== projectId) {
    return { payload: null, error: `Invalid token audience: ${payload.aud || "missing"}` };
  }
  if (payload.iss !== `https://securetoken.google.com/${projectId}`) {
    return { payload: null, error: `Invalid token issuer: ${payload.iss || "missing"}` };
  }
  if (safeInt(payload.exp, 0) * 1000 <= Date.now()) {
    return { payload: null, error: "Firebase token expired" };
  }

  const jwk = await getGoogleJwk(header.kid);
  if (!jwk) {
    return { payload: null, error: `No Google signing key for kid ${header.kid || "missing"}` };
  }
  const key = await crypto.subtle.importKey(
    "jwk",
    jwk,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["verify"]
  );
  const verified = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    key,
    base64UrlToBytes(encodedSignature),
    new TextEncoder().encode(`${encodedHeader}.${encodedPayload}`)
  );
  return verified
    ? { payload, error: null }
    : { payload: null, error: "Firebase token signature verification failed" };
}

async function getGoogleJwk(kid) {
  if (!cachedGoogleKeys || cachedGoogleKeysUntil <= Date.now()) {
    const response = await fetch(GOOGLE_CERTS_URL);
    const cacheControl = response.headers.get("cache-control") || "";
    const maxAge = Number(cacheControl.match(/max-age=(\d+)/)?.[1] || 3600);
    cachedGoogleKeys = await response.json();
    cachedGoogleKeysUntil = Date.now() + maxAge * 1000;
  }
  return cachedGoogleKeys.keys.find((key) => key.kid === kid);
}

function generateUserCode() {
  const bytes = new Uint8Array(8);
  crypto.getRandomValues(bytes);
  const text = Array.from(bytes, (value) => USER_CODE_ALPHABET[value % USER_CODE_ALPHABET.length]).join("");
  return `OF-${text.slice(0, 4)}-${text.slice(4)}`;
}

function safeInt(value, fallback) {
  const parsed = Number.parseInt(value, 10);
  return Number.isFinite(parsed) ? parsed : fallback;
}

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "Content-Type, Authorization",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS"
    }
  });
}

function base64UrlToBytes(value) {
  const normalized = value.replace(/-/g, "+").replace(/_/g, "/").padEnd(Math.ceil(value.length / 4) * 4, "=");
  const binary = atob(normalized);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

function base64UrlDecodeToString(value) {
  return new TextDecoder().decode(base64UrlToBytes(value));
}
