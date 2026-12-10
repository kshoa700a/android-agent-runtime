import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { randomUUID } from "node:crypto";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, before, test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import WebSocket from "ws";

const agentToken = "local-agent-test-token".repeat(3);
const deviceToken = "local-device-test-token".repeat(3);
let root;
let worker;
let url;
let client;

before(async () => {
  root = await mkdtemp(join(tmpdir(), "android-runtime-tests-"));
  worker = spawn(process.execPath, [
    "node_modules/wrangler/bin/wrangler.js", "dev", "--local", "--port", "0",
    "--config", "backend/wrangler.jsonc", "--persist-to", root,
    "--var", `AGENT_TOKEN:${agentToken}`, "--var", `DEVICE_TOKENS:${JSON.stringify({test: deviceToken})}`,
    "--var", "DEVICE_ROUTE_ORIGINS:https://test-fallback.example,https://invalid.example/api,http://insecure.example",
  ], {env: {...process.env, WRANGLER_SEND_METRICS: "false"}, stdio: ["ignore", "pipe", "pipe"]});
  url = await new Promise((resolve, reject) => {
    let output = "";
    const timer = setTimeout(() => reject(new Error("Worker did not start: " + output)), 20_000);
    const collect = chunk => {
      output += chunk.toString().replace(/\x1b\[[0-9;]*m/g, "");
      const address = output.match(/Ready on (http:\/\/[^\s]+)/);
      if (address) {
        clearTimeout(timer);
        resolve(new URL(address[1]));
      }
    };
    worker.stdout.on("data", collect);
    worker.stderr.on("data", collect);
    worker.once("exit", code => {
      clearTimeout(timer);
      reject(new Error(`Worker exited with ${code}: ${output}`));
    });
    worker.once("error", error => {
      clearTimeout(timer);
      reject(error);
    });
  });
  client = new Client({name: "runtime-test", version: "1.0.0"});
  await client.connect(new StdioClientTransport({
    command: process.execPath,
    args: ["mcp/server.js"],
    env: {ANDROID_RUNTIME_URL: url.origin, ANDROID_RUNTIME_AGENT_TOKEN: agentToken},
  }));
}, {timeout: 30_000});

after(async () => {
  await client?.close();
  if (worker && worker.exitCode === null && worker.signalCode === null) {
    const exited = once(worker, "exit");
    worker.kill("SIGTERM");
    await exited;
  }
  if (root) await rm(root, {recursive: true, force: true});
});

async function tool(name, args = {}) {
  const response = await client.callTool({name, arguments: {device: "test", ...args}});
  return {value: JSON.parse(response.content[0].text), items: response.content};
}

async function state(id, expected) {
  for (let attempt = 0; attempt < 100; attempt++) {
    const {value} = await tool("task_status", {id});
    if (value.state === expected) return value;
    await sleep(25);
  }
  assert.fail(`Task ${id} did not reach ${expected}`);
}

async function phone(receipt, health = {}) {
  const endpoint = new URL("/v1/devices/test/connect", url);
  endpoint.protocol = "ws:";
  const socket = new WebSocket(endpoint, {headers: {Authorization: `Bearer ${deviceToken}`}});
  const messages = [];
  socket.on("message", event => messages.push(JSON.parse(event.toString())));
  await once(socket, "open");
  socket.send(JSON.stringify({kind: "hello", health: {sdk: 36, network: "wifi", ...health}, receipt}));
  return {
    socket,
    async take() {
      for (let attempt = 0; attempt < 100 && !messages.length; attempt++) await sleep(25);
      assert.ok(messages.length, "Expected a queued phone command");
      return messages.shift();
    },
    result(id, result) {
      socket.send(JSON.stringify({kind: "result", id, state: "succeeded", result}));
    },
  };
}

test("MCP to Worker enforces credentials, serializes actions and reconciles reconnect receipts", {timeout: 15_000}, async () => {
  const unauthorized = await fetch(new URL("/v1/devices/test/health", url));
  assert.equal(unauthorized.status, 401);
  const deviceCannotSubmit = await fetch(new URL("/v1/devices/test/health", url), {
    headers: {Authorization: `Bearer ${deviceToken}`},
  });
  assert.equal(deviceCannotSubmit.status, 401);

  const {tools} = await client.listTools();
  assert.ok(tools.some(tool => tool.name === "device_update"));

  const first = await phone();
  const launch = {id: randomUUID(), args: {package: "com.android.settings"}};
  const {value: pending} = await tool("ui_launch", launch);
  assert.equal(pending.state, "running");
  assert.equal((await first.take()).id, launch.id);
  const {value: duplicate} = await tool("ui_launch", launch);
  assert.equal(duplicate.id, launch.id);

  const {value: tap} = await tool("ui_tap", {args: {point: {x: 20, y: 50}}});
  assert.equal(tap.state, "queued");
  const {value: canceled} = await tool("ui_tree", {args: {}});
  assert.equal((await tool("task_cancel", {id: canceled.id})).value.state, "canceled");
  first.socket.close();

  const reconnect = await phone({
    id: launch.id, stage: "done", state: "succeeded", result: {verification: "foreground_observed"},
  });
  await state(launch.id, "succeeded");
  assert.equal((await reconnect.take()).id, tap.id);
  reconnect.socket.close();

  const noReceipt = await phone();
  await state(tap.id, "uncertain");
  const {value: future} = await tool("ui_type", {args: {text: "नमस्ते ✓"}});
  assert.equal(future.state, "queued");
  const {value: screenshot} = await tool("ui_screenshot", {args: {}});
  assert.equal((await noReceipt.take()).id, screenshot.id);
  noReceipt.result(screenshot.id, {mimeType: "image/jpeg", imageBase64: "AA=="});
  await state(screenshot.id, "succeeded");
  const result = await tool("task_status", {id: screenshot.id});
  assert.equal(result.items[1].type, "image");

  const {value: logs} = await tool("device_logs");
  assert.ok(logs.every(item => !("args" in item) && !("result" in item)));
  assert.equal((await tool("task_cancel", {id: tap.id})).value.error, "acknowledgment_required");
  assert.equal((await tool("task_cancel", {id: tap.id, acknowledgeUncertain: true})).value.state, "acknowledged");
  assert.equal((await noReceipt.take()).id, future.id);
  noReceipt.result(future.id, {verification: "postcondition_observed"});
  await state(future.id, "succeeded");
  noReceipt.socket.close();
});

test("route directory publishes eligible HTTPS origins without credentials", async () => {
  const response = await fetch(new URL("/.well-known/android-agent-runtime.json", url));
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("cache-control"), "no-store");
  assert.deepEqual(await response.json(), {version: 1, origins: ["https://test-fallback.example"]});
});

test("MCP update receipt reports local approval and redacts the download URL from logs", {timeout: 10_000}, async () => {
  const connected = await phone();
  try {
    const args = {url: "https://downloads.example/private/runtime.apk", sha256: "a".repeat(64), versionCode: 3};
    const {value: update} = await tool("device_update", {args});
    const command = await connected.take();
    assert.equal(command.id, update.id);
    assert.equal(command.action, "update");
    assert.deepEqual(command.args, args);
    connected.result(update.id, {code: "awaiting_local_approval"});
    assert.deepEqual((await state(update.id, "succeeded")).result, {code: "awaiting_local_approval"});

    const {value: logs} = await tool("device_logs");
    assert.ok(logs.some(entry => entry.id === update.id && entry.state === "succeeded"));
    assert.ok(!JSON.stringify(logs).includes(args.url));
  } finally {
    connected.socket.terminate();
  }
});

test("MCP wait observes a selector and emergency stop cancels queued work across reconnect", {timeout: 15_000}, async () => {
  const connected = await phone(null, {waitApi: true, heartbeatMs: 180_000});
  try {
    assert.deepEqual(await connected.take(), {kind: "control", stopped: false});
    const args = {selector: {text: "Search"}, timeoutMs: 4000};
    const {value: wait} = await tool("ui_wait", {args});
    assert.deepEqual(await connected.take(), {kind: "task", id: wait.id, action: "wait", args});
    connected.result(wait.id, {node: {text: "Search"}});
    await state(wait.id, "succeeded");

    const {value: active} = await tool("ui_tap", {args: {point: {x: 20, y: 50}}});
    assert.equal((await connected.take()).id, active.id);
    const {value: queued} = await tool("ui_home", {args: {}});
    assert.equal((await tool("device_stop")).value.control, "stopped");
    assert.deepEqual(await connected.take(), {kind: "control", stopped: true});
    await state(active.id, "uncertain");
    await state(queued.id, "canceled");
    assert.equal((await tool("ui_home", {args: {}})).value.error, "device_stopped");
    connected.socket.terminate();

    const reconnect = await phone(null, {waitApi: true});
    try {
      assert.deepEqual(await reconnect.take(), {kind: "control", stopped: true});
      assert.equal((await tool("device_resume")).value.control, "enabled");
      assert.deepEqual(await reconnect.take(), {kind: "control", stopped: false});
      assert.equal((await tool("device_health")).value.paused, true);
      assert.equal((await tool("device_revoke")).value.control, "revoked");
      assert.equal((await tool("device_resume")).value.error, "rotate_device_token");
      const endpoint = new URL("/v1/devices/test/connect", url);
      endpoint.protocol = "ws:";
      const revoked = new WebSocket(endpoint, {headers: {Authorization: `Bearer ${deviceToken}`}});
      const [error] = await once(revoked, "error");
      assert.match(error.message, /403/);
    } finally {
      reconnect.socket.terminate();
    }
  } finally {
    connected.socket.terminate();
  }
});
