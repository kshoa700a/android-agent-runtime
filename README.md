# Android Agent Runtime

Control your enrolled stock Android phone from an MCP client. The phone opens an authenticated outbound WebSocket to a Cloudflare Worker. The first mode uses one APK and a locally enabled Accessibility service on an unlocked, interactive phone.

| Directory | Purpose |
| --- | --- |
| [android](android) | Native app, pairing, device capability reporting, Accessibility and update approval |
| [backend](backend) | Cloudflare Worker and SQLite Durable Object queue per device |
| [mcp](mcp) | Stdio MCP server and shared command schemas |

## Build and test

Requires Node.js 24, Java 21 and Android SDK 36.

```sh
npm ci
npm run check
npm test
cd android
./gradlew :app:assembleDebug :app:lintDebug
```

The integration test connects a real MCP stdio client to a local Workers runtime with a simulated phone. The test covers authorization, task ordering, deduplication, queued cancellation, reconnect receipts, uncertain recovery, and screenshot results.

## Backend and MCP

Deploy the Android project's dedicated Worker in your existing Cloudflare account. Use Workers Free and a SQLite Durable Object. No extra storage product is required. Free allowances apply at the account level. The backend requires two Wrangler secrets.

| Secret | Value |
| --- | --- |
| `AGENT_TOKEN` | A random agent token, at least 32 characters |
| `DEVICE_TOKENS` | JSON mapping device IDs to unique random tokens, such as `{"phone-1":"<device token>"}` |

Generate each token independently using `openssl rand -hex 32`. Provision the secrets with `wrangler secret put` in `backend/` or use the Cloudflare dashboard. Deploy with `npm run deploy -w backend`. Keep the MCP token on the agent host and enter only the device's own token on the phone. To revoke a device, remove it from the secret map and roll the Worker deployment. The app's Disconnect button stops its connection immediately.

Configure the MCP host to launch `node /absolute/path/to/mcp/server.js`, with these environment variables supplied through the host's credential settings or inherited environment.

| Variable | Value |
| --- | --- |
| `ANDROID_RUNTIME_URL` | Worker HTTPS origin |
| `ANDROID_RUNTIME_AGENT_TOKEN` | Value of the backend's `AGENT_TOKEN` secret |

Call `device_health` for the enrolled device ID. UI tools enqueue commands and return an ID. Poll `task_status` for the outcome. If an enqueue response is lost, reuse the same UUID to query or retry the same submission. A queued task expires after two minutes. A dispatched task cannot be canceled. If a mutation becomes uncertain, new mutations wait while observation tools remain available. Inspect actual state first, then call `task_cancel` with `acknowledgeUncertain: true` to resume. Reissue an action only when its effect is still required. Task payloads and results expire after 15 minutes, and ordinary task metadata expires after 24 hours. `device_logs` contains task IDs, action names, states and timestamps.

Use `ui_wait` on APK v5 or later to wait up to 15 seconds for an exact resource ID, text or accessibility description. The result contains the observed node. For a coordinate tap after a screenshot, confirm the current window and request a fresh observation to verify the outcome.

`device_stop` persists a backend stop and cancels queued work. A dispatched mutation may already have reached Android, so its outcome is uncertain until a receipt or a fresh observation resolves it. `device_resume` re-enables dispatch and keeps uncertain tasks paused until reconciled. `device_revoke` also disconnects the phone and rejects new connections. Rotate this device's `DEVICE_TOKENS` value, import a pairing file with the replacement token and then use `device_resume`. The control state is visible in `device_health`. The phone's **Stop remote control** button independently stops its connection and cancels its scheduled recovery checks until the owner resumes.

APK v5 uses a persisted, network-constrained Android job every 15 minutes to check the existing Accessibility connection when Android schedules it. Health includes battery optimization status, power save, background restriction and installation permission. Application heartbeat intervals are 45 seconds during work, 90 seconds while unlocked and idle, and 180 seconds with the screen off or locked. Screenshots remain on-demand, resized JPEGs processed off the main thread. The app bounds its pending WebSocket data and reconnects if the socket queue backs up. Android can defer background jobs in Doze. Verify recovery after Force stop separately from a process restart.

## First phone validation

1. Install the APK with `adb install -r <apk>`. Open Android Agent Runtime and import the device's private pairing file. The APK already has the Worker origin. Open Accessibility settings and enable Android Agent Runtime. Pairing and automatic reconnect persist across app restarts. **Disconnect** pauses reconnect until you tap **Resume connection**.
2. Start on mobile data or Wi-Fi separate from the laptop. Keep the screen on and unlocked. Check that `device_health` reports online, the correct transport and device build. Launch a harmless app, inspect its tree, locate and tap a selector, replace text in a supported editor with a Unicode sample, and request a screenshot. Android accessibility screenshots require Android 11+ and follow Android's protected-window restrictions. A screenshot can contain personal information from the visible screen.
3. Switch Wi-Fi to mobile data and back. Disconnect both networks while an action is in flight, reconnect, and check its receipt and actual state before retrying. Check cancel behavior on a queued task. Reboot and record separately whether the socket, first unlock, Accessibility readiness and capture recover. Run an additional screen-off test for reconnect and health.
4. Start with the existing phone, then cover Android 14, 15, 16 and 17 QPR2 across available physical Pixel, Samsung and Xiaomi/HyperOS devices. Record the device model, exact OS build, network, battery policy and each action actually verified. Older releases are capability-gated. Accessibility text replacement is the baseline. An optional same-APK input method could use the focused editor’s input connection for editors that reject text replacement. It would require the owner to enable and select the keyboard. Evaluate that path on a first-phone editor that fails the baseline.

| Physical test target | Coverage to collect |
| --- | --- |
| Realme RMX3381, Android 13 | Same-signature MCP update with Android confirmation, pairing retained, reboot and first unlock |
| Samsung, Android 14 | Fresh pairing, Accessibility enablement, UI actions, screen lock and update approval |
| Xiaomi/HyperOS, Android 15 | Default battery policy, screen-off reconnect, full network interruption and recovery |
| Pixel, Android 16 | Wi-Fi and cellular handoff, screenshot and UI verification, in-place update |
| Pixel, Android 17 QPR2 | Pairing, in-place update, first unlock, capability and screenshot checks |

Record the available phone's actual version if it differs from the target. Peak milestone coverage requires a successful install through Android's confirmation, followed by health on the expected newer version with Accessibility ready and a successful observation tool on the original pairing.

## Signed updates

Use a long-lived application signing key held by the owner. In the GitHub environment `android-signing`, set `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` as secrets. Keep a secure offline backup of the key. Run **Sign Android APK** on the default branch with a strictly increasing version code. The verified build artifact contains the APK and `update.json`. The initial release installation must use this same key for later in-place updates. A debug APK uses a different key and is useful for the connection smoke test.

Host the signed APK at an HTTPS download URL reachable by the phone. Use `device_update` with the URL, SHA-256 digest and version code from `update.json`. A successful task means the request reached the app and awaits local approval. Open the app and review the update. Enable Android's **Install unknown apps** permission for this app if prompted, then return and approve the update. Android Agent Runtime verifies the digest, application ID, version and signing certificate before opening Android's own install confirmation. After approval, check `device_health` for the new version and reconnect. Signing credentials stay in GitHub Actions secrets and the owner's backup.

Use `device_health` to distinguish APK download or verification failures from Android session and confirmation failures. Health reports fixed status codes without the download URL or Android exception text. If a download or confirmation was interrupted, reopen the app and review the pending update again. If the link expired, decline the pending request and send a new one with a valid link.

## Pairing without typing

The APK has the project’s current Worker origin built in. Generate a private pairing file for each enrolled device using its own credentials.

```sh
mkdir -p .pairing-private
node --env-file=.env.pairing android/pairing-file.mjs .pairing-private/phone-1.pairing.json
```

Transfer the file privately to that phone. In the app, tap **Open pairing file**, choose it and confirm. A pairing file has credentials for one device, so keep it out of GitHub and delete transferred copies after use. The app keeps the pairing in its own private storage and resumes the connection automatically. Existing installations keep their saved device ID, credential and origin during a compatible in-place update.

## Move the Worker route

Keep the paired HTTPS origin active as the bootstrap address. It can route traffic to another Worker while retaining the same device queue and authorization. The bootstrap Worker can also publish public alternate HTTPS origins through `DEVICE_ROUTE_ORIGINS` (comma-separated, up to three). The app reads `/.well-known/android-agent-runtime.json` from the paired origin without credentials or HTTP redirects. It tries the advertised origins on the next connection and keeps the original origin as a fallback. The last accepted route list is cached for up to seven days. A current WebSocket is left open while the app refreshes the list.

Before changing the destination, point each advertised address to the same authenticated runtime and Durable Object queues, and test it with a separate device ID. Publish the new address through the old bootstrap before removing any routing. Keep the bootstrap reachable for phones that were offline during migration. Choose the backup host and its domain before relying on failover if the bootstrap itself may become unreachable. A fresh install reaches the built-in origin first.

For the existing debug installs, check that a proposed update matches the original APK signer. A standard Android install or update prompts the owner for any confirmation Android requires. The runtime can queue the update through MCP and verify the new health after approval. A differently signed release cannot update the existing debug install in place.
