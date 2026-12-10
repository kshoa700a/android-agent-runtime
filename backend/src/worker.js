import { DurableObject } from "cloudflare:workers";
import { commands, deviceId, jobInput, taskId } from "../../mcp/protocol.js";

const MAX_PENDING = 20;
const QUEUE_MS = 120_000;
const RUN_MS = 45_000;
const RESULT_MS = 15 * 60_000;
const MUTATING = new Set(["launch", "tap", "type", "swipe", "back", "home", "update"]);
const encoder = new TextEncoder();
const hash = value => crypto.subtle.digest("SHA-256", encoder.encode(value));
const reply = (value, status = 200) => Response.json(value, {
  status,
  headers: { "Cache-Control": "no-store" },
});

async function authorized(request, secret) {
  const header = request.headers.get("Authorization") ?? "";
  if (typeof secret !== "string" || secret.length < 32 || !header.startsWith("Bearer ")) return false;
  const hashes = await Promise.all([header.slice(7), secret].map(hash));
  return crypto.subtle.timingSafeEqual(...hashes);
}

async function readBody(request, limit) {
  if (!request.body) throw new Error("missing body");
  const reader = request.body.getReader();
  const decoder = new TextDecoder();
  let body = "";
  let size = 0;
  try {
    while (true) {
      const {done, value} = await reader.read();
      if (done) break;
      size += value.length;
      if (size > limit) {
        await reader.cancel();
        throw new Error("body too large");
      }
      body += decoder.decode(value, {stream: true});
    }
    return JSON.parse(body + decoder.decode());
  } finally {
    reader.releaseLock();
  }
}

export default {
  async fetch(request, env) {
    const { pathname, searchParams } = new URL(request.url);
    if (pathname === "/healthz" && request.method === "GET") return reply({ok: true});
    if (pathname === "/.well-known/android-agent-runtime.json" && request.method === "GET") {
      const origins = new Set();
      for (const value of (env.DEVICE_ROUTE_ORIGINS ?? "").split(",").slice(0, 3)) {
        try {
          const url = new URL(value.trim());
          if (url.protocol === "https:" && !url.username && !url.password
              && url.pathname === "/" && !url.search && !url.hash) origins.add(url.origin);
        } catch {
          // A bad entry leaves the paired origin available on the phone.
        }
      }
      return reply({version: 1, origins: [...origins]});
    }
    const [, api, name, id, tail, task, extra] = pathname.split("/");
    if (api !== "v1" || name !== "devices" || !deviceId.safeParse(id).success || extra !== undefined) {
      return reply({error: "not_found"}, 404);
    }
    let devices;
    try {
      devices = JSON.parse(env.DEVICE_TOKENS ?? "{}");
    } catch {
      return reply({error: "configuration_error"}, 503);
    }
    if (!devices || !Object.hasOwn(devices, id)) return reply({error: "unauthorized"}, 401);
    const phone = tail === "connect" && !task;
    if (!await authorized(request, phone ? devices[id] : env.AGENT_TOKEN)) {
      return reply({error: "unauthorized"}, 401);
    }
    const queue = env.DEVICES.getByName(id);
    if (phone && request.method === "GET") {
      // Fetch preserves the upgrade headers and returns the WebSocket response.
      return queue.fetch(request);
    }
    if (request.method === "GET" && tail === "health" && !task) return reply(await queue.health());
    if (request.method === "GET" && tail === "logs" && !task) return reply(await queue.logs());
    if (request.method === "POST" && !task && ["stop", "resume", "revoke"].includes(tail)) {
      const fingerprint = tail === "stop" ? null : Array.from(new Uint8Array(await hash(devices[id]))).join(",");
      const result = await queue.control(tail, fingerprint);
      return reply(result, result.error ? 409 : 200);
    }
    if (request.method === "POST" && tail === "tasks" && !task) {
      let body;
      try {
        body = await readBody(request, 16_384);
      } catch {
        return reply({error: "invalid_json"}, 400);
      }
      const input = jobInput.safeParse(body);
      if (!input.success) return reply({error: "invalid_task"}, 400);
      const result = await queue.enqueue(input.data);
      return reply(result, result.error ? 409 : 202);
    }
    if (tail === "tasks" && taskId.safeParse(task).success) {
      const result = request.method === "GET" ? await queue.status(task)
        : request.method === "DELETE" ? await queue.cancel(task, searchParams.get("ack") === "1") : null;
      if (result) return reply(result, result.error === "not_found" ? 404 : result.error ? 409 : 200);
    }
    return reply({error: "not_found"}, 404);
  },
};

export class DeviceQueue extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS tasks (
      seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, action TEXT NOT NULL,
      request_key TEXT NOT NULL,
      args TEXT NOT NULL, state TEXT NOT NULL, created INTEGER NOT NULL,
      deadline INTEGER NOT NULL, updated INTEGER NOT NULL, result TEXT
    );
    CREATE TABLE IF NOT EXISTS device_health (id INTEGER PRIMARY KEY CHECK(id=1), body TEXT, seen INTEGER);
    CREATE TABLE IF NOT EXISTS device_control (id INTEGER PRIMARY KEY CHECK(id=1), revoked_token TEXT);
    CREATE INDEX IF NOT EXISTS tasks_state ON tasks(state, seq);`);
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  row(query, ...args) {
    return this.sql.exec(query, ...args).toArray()[0];
  }

  health() {
    const record = this.row("SELECT body, seen FROM device_health WHERE id=1");
    const device = record ? JSON.parse(record.body) : null;
    const interval = Number.isInteger(device?.heartbeatMs) ? Math.max(45_000, Math.min(180_000, device.heartbeatMs)) : 45_000;
    const online = Boolean(this.socket()) && Boolean(record && Date.now() - record.seen < 2 * interval);
    const control = this.row("SELECT revoked_token FROM device_control WHERE id=1");
    return {
      online,
      lastSeen: record?.seen ?? null,
      device,
      control: control?.revoked_token ? "revoked" : control ? "stopped" : "enabled",
      paused: Boolean(this.row("SELECT 1 FROM tasks WHERE state='uncertain'")),
    };
  }

  async control(operation, fingerprint) {
    const current = this.row("SELECT revoked_token FROM device_control WHERE id=1");
    if (operation === "resume") {
      if (current?.revoked_token === fingerprint) return {error: "rotate_device_token"};
      this.sql.exec("DELETE FROM device_control WHERE id=1");
    } else {
      const revoked = operation === "revoke" ? fingerprint : current?.revoked_token ?? null;
      this.sql.exec("INSERT OR REPLACE INTO device_control VALUES (1, ?)", revoked);
      this.sql.exec("UPDATE tasks SET state='canceled', updated=?, args='{}' WHERE state='queued'", Date.now());
      const running = this.row("SELECT * FROM tasks WHERE state='running'");
      if (running) this.interrupted(running, "operator_stopped");
      if (revoked) {
        for (const ws of this.ctx.getWebSockets()) {
          ws.serializeAttachment({ready: false});
          ws.close(1008, "pairing revoked");
        }
      }
    }
    const ws = this.socket();
    if (ws) this.sendControl(ws);
    await this.pump();
    return this.health();
  }

  logs() {
    return this.sql.exec(`SELECT id, action, state, created, updated
      FROM tasks ORDER BY seq DESC LIMIT 50`).toArray();
  }

  async enqueue({id, ...command}) {
    const payload = JSON.stringify(command.args);
    const requestKey = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",
      new TextEncoder().encode(JSON.stringify([command.action, payload])))),
      byte => byte.toString(16).padStart(2, "0")).join("");
    const existing = this.row("SELECT request_key, state FROM tasks WHERE id=?", id);
    if (existing) {
      if (existing.request_key === requestKey) {
        return {id, state: existing.state};
      }
      return {error: "task_id_conflict"};
    }
    if (this.row("SELECT 1 FROM device_control WHERE id=1")) return {error: "device_stopped"};
    const {count} = this.row("SELECT count(*) AS count FROM tasks WHERE state IN ('queued','running')");
    if (count >= MAX_PENDING) return {error: "queue_full"};
    const now = Date.now();
    this.sql.exec("INSERT INTO tasks(id, action, request_key, args, state, created, deadline, updated) VALUES (?, ?, ?, ?, 'queued', ?, ?, ?)",
      id, command.action, requestKey, payload, now, now + QUEUE_MS, now);
    await this.pump();
    return this.describe(this.row("SELECT * FROM tasks WHERE id=?", id));
  }

  status(id) {
    const row = this.row("SELECT * FROM tasks WHERE id=?", id);
    return row ? this.describe(row) : {error: "not_found"};
  }

  async cancel(id, acknowledgeUncertain) {
    const row = this.row("SELECT * FROM tasks WHERE id=?", id);
    if (!row) return {error: "not_found"};
    if (row.state === "running") return {error: "already_dispatched", id, state: row.state};
    if (row.state === "queued") this.complete(id, "canceled", null);
    if (row.state === "uncertain") {
      if (!acknowledgeUncertain) return {error: "acknowledgment_required", id, state: row.state};
      this.complete(id, "acknowledged", {code: "operator_acknowledged"});
    }
    await this.pump();
    return this.status(id);
  }

  describe(row) {
    return {
      id: row.id, action: row.action, state: row.state, created: row.created, updated: row.updated,
      ...(row.result ? {result: JSON.parse(row.result)} : {}),
    };
  }

  complete(id, state, result) {
    this.sql.exec("UPDATE tasks SET state=?, updated=?, result=? WHERE id=?", state,
      Date.now(), result ? JSON.stringify(result) : null, id);
  }

  socket() {
    return this.ctx.getWebSockets().find(ws => ws.readyState === WebSocket.OPEN && ws.deserializeAttachment()?.ready);
  }

  sendControl(ws) {
    const stopped = Boolean(this.row("SELECT 1 FROM device_control WHERE id=1"));
    try { ws.send(JSON.stringify({kind: "control", stopped})); }
    catch { ws.close(1012, "control delivery failed"); }
  }

  fetch(request) {
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") return reply({error: "upgrade_required"}, 426);
    if (this.row("SELECT revoked_token FROM device_control WHERE id=1")?.revoked_token) {
      return reply({error: "pairing_revoked"}, 403);
    }
    for (const old of this.ctx.getWebSockets()) {
      old.serializeAttachment({ready: false});
      old.close(1000, "reconnected");
    }
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    server.serializeAttachment({ready: false});
    return new Response(null, {status: 101, webSocket: client});
  }

  async webSocketMessage(ws, message) {
    if (ws.readyState !== WebSocket.OPEN) return;
    if (typeof message !== "string" || message.length > 320_000) {
      ws.close(1009, "invalid message");
      return;
    }
    let frame;
    try { frame = JSON.parse(message); } catch { ws.close(1007, "invalid JSON"); return; }
    if (!frame || typeof frame !== "object") return;
    if (frame.kind === "hello" && !ws.deserializeAttachment()?.ready) {
      this.saveHealth(frame.health);
      const running = this.row("SELECT * FROM tasks WHERE state='running'");
      if (running && frame.receipt?.id === running.id && frame.receipt.stage === "started") {
        this.sql.exec("UPDATE tasks SET deadline=? WHERE id=?", Date.now() + RUN_MS, running.id);
      } else if (running && frame.receipt?.id === running.id && frame.receipt.stage === "done") {
        this.acceptResult(running, frame.receipt);
      } else if (running) {
        this.interrupted(running, "receipt_missing_after_reconnect");
      }
      if (frame.receipt?.stage === "done" && frame.receipt.id !== running?.id) {
        const earlier = this.row("SELECT * FROM tasks WHERE id=? AND state='uncertain'", String(frame.receipt.id));
        if (earlier) this.acceptResult(earlier, frame.receipt);
      }
      ws.serializeAttachment({ready: true});
      if (frame.health?.waitApi === true) this.sendControl(ws);
    } else if (ws.deserializeAttachment()?.ready && frame.kind === "health") {
      this.saveHealth(frame.health);
    } else if (ws.deserializeAttachment()?.ready && frame.kind === "result") {
      const row = this.row("SELECT * FROM tasks WHERE id=? AND state IN ('running','uncertain')", String(frame.id));
      if (row) this.acceptResult(row, frame);
    } else {
      return;
    }
    await this.pump();
  }

  saveHealth(health) {
    if (health && typeof health === "object" && JSON.stringify(health).length <= 6000) {
      this.sql.exec("INSERT OR REPLACE INTO device_health VALUES (1, ?, ?)", JSON.stringify(health), Date.now());
    }
  }

  interrupted(row, code) {
    this.complete(row.id, MUTATING.has(row.action) ? "uncertain" : "failed", {code});
  }

  acceptResult(row, frame) {
    if (!["succeeded", "failed", "uncertain"].includes(frame.state)) return;
    const result = frame.result && typeof frame.result === "object" ? frame.result : {};
    if (JSON.stringify(result).length > 300_000) {
      this.interrupted(row, "result_too_large");
      return;
    }
    const state = frame.state === "uncertain" && !MUTATING.has(row.action) ? "failed" : frame.state;
    this.complete(row.id, state, result);
  }

  async pump() {
    const now = Date.now();
    this.sql.exec("UPDATE tasks SET state='expired', updated=? WHERE state='queued' AND deadline<=?", now, now);
    this.sql.exec("UPDATE tasks SET result=NULL, args='{}' WHERE updated<=? AND state NOT IN ('queued','running') AND (result IS NOT NULL OR args!='{}')",
      now - RESULT_MS);
    this.sql.exec("DELETE FROM tasks WHERE updated<=? AND state NOT IN ('queued','running','uncertain')", now - 86_400_000);
    let running = this.row("SELECT * FROM tasks WHERE state='running'");
    if (running && running.deadline <= now) {
      this.interrupted(running, "completion_timeout");
      const stale = this.socket();
      stale?.serializeAttachment({ready: false});
      stale?.close(1012, "task recovery");
      running = null;
    }
    const ws = this.socket();
    if (!running && ws && !this.row("SELECT 1 FROM device_control WHERE id=1")) {
      const paused = this.row("SELECT 1 FROM tasks WHERE state='uncertain'");
      const next = this.row(paused
        ? "SELECT * FROM tasks WHERE state='queued' AND action IN ('tree','find','screenshot','wait') ORDER BY seq LIMIT 1"
        : "SELECT * FROM tasks WHERE state='queued' ORDER BY seq LIMIT 1");
      if (next && Object.hasOwn(commands, next.action)) {
        this.sql.exec("UPDATE tasks SET state='running', deadline=?, updated=? WHERE id=?", now + RUN_MS, now, next.id);
        try {
          ws.send(JSON.stringify({kind: "task", id: next.id, action: next.action, args: JSON.parse(next.args)}));
        } catch {
          this.interrupted(next, "delivery_uncertain");
          ws.close(1012, "task recovery");
        }
      }
    }
    const scheduled = this.row(`SELECT min(CASE WHEN state IN ('queued','running') THEN deadline
      WHEN result IS NOT NULL OR args!='{}' THEN updated+?
      WHEN state!='uncertain' THEN updated+86400000 END) AS next FROM tasks`, RESULT_MS)?.next;
    if (scheduled !== null && scheduled !== undefined) await this.ctx.storage.setAlarm(Math.max(now + 10, scheduled));
    else await this.ctx.storage.deleteAlarm();
  }

  async alarm() { await this.pump(); }
}
