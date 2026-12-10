import { randomUUID } from "node:crypto";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { commands, deviceId, taskId } from "./protocol.js";

const base = new URL(process.env.ANDROID_RUNTIME_URL ?? "http://localhost:8787");
const token = process.env.ANDROID_RUNTIME_AGENT_TOKEN;
const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(base.hostname);
if (!token || token.length < 32 || (base.protocol !== "https:" && !(loopback && base.protocol === "http:"))
    || base.username || base.password) {
  throw new Error("Set ANDROID_RUNTIME_AGENT_TOKEN and an HTTPS ANDROID_RUNTIME_URL (HTTP is allowed on loopback).");
}

const server = new McpServer({name: "android-agent-runtime", version: "0.1.0"});
const content = (data, isError = false) => ({content: [{type: "text", text: JSON.stringify(data)}], isError});

async function call(device, path, method = "GET", body) {
  try {
    const response = await fetch(new URL(`/v1/devices/${device}/${path}`, base), {
      method,
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
      headers: {"Authorization": `Bearer ${token}`, "Content-Type": "application/json"},
      ...(body && {body: JSON.stringify(body)}),
    });
    return {data: await response.json(), ok: response.ok};
  } catch {
    return {data: {error: "backend_unavailable"}, ok: false};
  }
}

server.registerTool("device_health", {
  description: "Read the phone's connection state, Android version and last reported capabilities.",
  inputSchema: {device: deviceId},
}, async ({device}) => {
  const {data, ok} = await call(device, "health");
  return content(data, !ok);
});

server.registerTool("device_logs", {
  description: "Read recent task metadata. Payloads, screen text, screenshots and credentials are excluded.",
  inputSchema: {device: deviceId},
}, async ({device}) => {
  const {data, ok} = await call(device, "logs");
  return content(data, !ok);
});

server.registerTool("task_status", {
  description: "Read a task state and its result. Successful screenshot tasks return an image.",
  inputSchema: {device: deviceId, id: taskId},
}, async ({device, id}) => {
  const {data, ok} = await call(device, `tasks/${id}`);
  if (ok && typeof data.result?.imageBase64 === "string" && data.result.mimeType === "image/jpeg") {
    const {imageBase64, mimeType, ...metadata} = data.result;
    const result = content({...data, result: metadata});
    result.content.push({type: "image", data: imageBase64, mimeType});
    return result;
  }
  return content(data, !ok);
});

server.registerTool("task_cancel", {
  description: "Cancel a queued task. For an uncertain task, pass acknowledgeUncertain after observing the phone and deciding whether to resume mutations.",
  inputSchema: {device: deviceId, id: taskId, acknowledgeUncertain: z.boolean().default(false)},
}, async ({device, id, acknowledgeUncertain}) => {
  const {data, ok} = await call(device, `tasks/${id}${acknowledgeUncertain ? "?ack=1" : ""}`, "DELETE");
  return content(data, !ok);
});

for (const [operation, description] of Object.entries({
  stop: "Stop remote device actions and cancel queued work.",
  resume: "Resume remote actions. Uncertain tasks still require reconciliation.",
  revoke: "Revoke the current pairing and close its connection. Rotate the device token before resuming.",
})) {
  server.registerTool(`device_${operation}`, {description, inputSchema: {device: deviceId}}, async ({device}) => {
    const {data, ok} = await call(device, operation, "POST");
    return content(data, !ok);
  });
}

const descriptions = {
  launch: "Launch an installed app by package and verify its focused window.",
  tree: "Read the current accessibility tree. Password fields are redacted.",
  find: "Find matching nodes by exact resource ID, text or content description.",
  wait: "Wait for an exact selector and return the observed matching element.",
  tap: "Tap a unique selector or point. Supply expect to verify a UI postcondition.",
  type: "Replace the focused editor contents with Unicode text and read back the result.",
  swipe: "Swipe within the active screen.",
  back: "Send the Android Back action.",
  home: "Send the Android Home action.",
  screenshot: "Capture one accessibility screenshot on a supported, unlocked phone.",
  update: "Request a signed APK update. The phone owner approves it in the Android app.",
};
for (const [action, description] of Object.entries(descriptions)) {
  server.registerTool(action === "update" ? "device_update" : `ui_${action}`, {
    description: `${description} Returns a task ID for task_status.`,
    inputSchema: {device: deviceId, id: taskId.optional(), args: commands[action]},
  }, async ({device, id = randomUUID(), args}) => {
    const {data, ok} = await call(device, "tasks", "POST", {id, action, args});
    return content({...data, id}, !ok);
  });
}

await server.connect(new StdioServerTransport());
