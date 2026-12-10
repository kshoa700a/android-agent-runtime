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

## First phone validation

1. Install the APK with `adb install -r <apk>`. Open Android Agent Runtime, enter the HTTPS origin, device ID and device token. Tap **Save pairing and connect**. The token field clears after saving. Your token stays in the app’s private storage and a blank field keeps the saved value. Open Accessibility settings and enable Android Agent Runtime. Pairing and automatic reconnect persist across app restarts. **Disconnect** pauses reconnect until you tap **Save pairing and connect** again.
2. Start on mobile data or Wi-Fi separate from the laptop. Keep the screen on and unlocked. Check that `device_health` reports online, the correct transport and device build. Launch a harmless app, inspect its tree, locate and tap a selector, replace text in a supported editor with a Unicode sample, and request a screenshot. Android accessibility screenshots require Android 11+ and follow Android's protected-window restrictions. A screenshot can contain personal information from the visible screen.
3. Switch Wi-Fi to mobile data and back. Disconnect both networks while an action is in flight, reconnect, and check its receipt and actual state before retrying. Check cancel behavior on a queued task. Reboot and record separately whether the socket, first unlock, Accessibility readiness and capture recover. Run an additional screen-off test for reconnect and health.
4. Start with the existing phone, then cover Android 14, 15, 16 and 17 QPR2 across available physical Pixel, Samsung and Xiaomi/HyperOS devices. Record the device model, exact OS build, network, battery policy and each action actually verified. Older releases are capability-gated. Accessibility text replacement is the baseline. An optional same-APK input method could use the focused editor’s input connection for editors that reject text replacement. It would require the owner to enable and select the keyboard. Evaluate that path on a first-phone editor that fails the baseline.

## Signed updates

Use a long-lived application signing key held by the owner. In the GitHub environment `android-signing`, set `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` as secrets. Keep a secure offline backup of the key. Run **Sign Android APK** on the default branch with a strictly increasing version code. The verified build artifact contains the APK and `update.json`. The initial release installation must use this same key for later in-place updates. A debug APK uses a different key and is useful for the connection smoke test.

Host the signed APK at an HTTPS download URL reachable by the phone. Use `device_update` with the URL, SHA-256 digest and version code from `update.json`. A successful task means the request reached the app and awaits local approval. Open the app and review the update. Enable Android's **Install unknown apps** permission for this app if prompted, then return and approve the update. Android Agent Runtime verifies the digest, application ID, version and signing certificate before opening Android's own install confirmation. After approval, check `device_health` for the new version and reconnect. Signing credentials stay in GitHub Actions secrets and the owner's backup.
