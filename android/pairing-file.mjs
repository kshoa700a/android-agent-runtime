import { writeFile } from "node:fs/promises";

const [, , output] = process.argv;
const id = process.env.ANDROID_RUNTIME_DEVICE_ID;
const token = process.env.ANDROID_RUNTIME_DEVICE_TOKEN;
if (process.argv.length !== 3 || !output || !/^[a-z0-9][a-z0-9-]{0,47}$/.test(id ?? "")
    || !/^[!-~]{32,250}$/.test(token ?? "")) {
  throw new Error("Supply one output filename and a private environment containing ANDROID_RUNTIME_DEVICE_ID and ANDROID_RUNTIME_DEVICE_TOKEN.");
}
await writeFile(output, JSON.stringify({version: 1, deviceId: id, token}) + "\n", {flag: "wx", mode: 0o600});
