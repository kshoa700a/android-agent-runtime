package dev.androidagent.runtime;

import static dev.androidagent.runtime.Store.json;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityManager;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.view.accessibility.AccessibilityEvent;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public final class AgentService extends AccessibilityService {
    static AgentService instance;
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList("launch", "tap", "type", "swipe", "back", "home", "update"));
    private static final Set<String> OBSERVATIONS = new HashSet<>(Arrays.asList("tree", "find", "wait", "screenshot"));
    private static final int ACTIVE_HEARTBEAT_MS = 45_000;
    private static final long MAX_SEND_QUEUE_BYTES = 512 * 1024;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS)
            .followRedirects(false).build();

    private SharedPreferences prefs;
    private DeviceUi ui;
    private RouteDirectory routes;
    private String connectedOrigin = "";
    private String apkSignerSha256 = "";
    private WebSocket socket;
    private ConnectivityManager connections;
    private boolean online;
    private boolean networkRegistered;
    private int retries;
    private int configGeneration;
    private boolean executing;
    private boolean pairingRejected;
    private boolean remoteStopped;
    private long lastHealthAt;
    private JSONObject receipt = new JSONObject();
    private final Runnable reconnect = this::connect;
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (online && SystemClock.elapsedRealtime() - lastHealthAt >= heartbeatInterval()) {
                routes.routes(prefs.getString("endpoint", getString(R.string.default_worker_url)));
                publishHealth();
            }
            main.postDelayed(this, ACTIVE_HEARTBEAT_MS);
        }
    };
    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network changed) { main.post(AgentService.this::networkChanged); }
        @Override public void onLost(Network changed) { main.post(AgentService.this::networkChanged); }
    };

    @Override protected void onServiceConnected() {
        instance = this;
        prefs = Store.config(this);
        UpdateInstaller.recover(this);
        ui = new DeviceUi(this, main, background);
        apkSignerSha256 = UpdateInstaller.signingFingerprint(this);
        routes = new RouteDirectory(prefs, main, http);
        connections = getSystemService(ConnectivityManager.class);
        if (!networkRegistered) {
            connections.registerDefaultNetworkCallback(network);
            networkRegistered = true;
        }
        refreshConfiguration(true);
        main.removeCallbacks(heartbeat);
        main.postDelayed(heartbeat, ACTIVE_HEARTBEAT_MS);
    }

    boolean isExecuting() { return executing; }

    void retryIfDisconnected() {
        if (!online) refreshConfiguration(false);
    }

    void checkConnection() {
        if (!online && socket == null && !pairingRejected && prefs.getBoolean("enabled", false)) reconnectAfter(0);
    }

    void refreshConfiguration(boolean changed) {
        if (changed) {
            configGeneration++;
            executing = false;
            receipt = Store.parse(prefs.getString("receipt", null));
        }
        RecoveryJob.sync(this);
        pairingRejected = false;
        if (!prefs.getBoolean("enabled", false)) routes.stop();
        retries = 0;
        reconnectAfter(0);
    }

    private void networkChanged() {
        if (!pairingRejected) reconnectAfter(500);
    }

    private void reconnectAfter(long milliseconds) {
        main.removeCallbacks(reconnect);
        disconnect();
        main.postDelayed(reconnect, milliseconds);
    }

    private void disconnect() {
        online = false;
        remoteStopped = false;
        connectedOrigin = "";
        if (socket != null) {
            WebSocket previous = socket;
            socket = null;
            previous.cancel();
        }
    }

    private void connect() {
        if (!prefs.getBoolean("enabled", false) || pairingRejected || connections.getActiveNetwork() == null) return;
        String anchor = RouteDirectory.httpsOrigin(prefs.getString("endpoint", getString(R.string.default_worker_url)));
        String id = prefs.getString("device", "");
        String token = prefs.getString("token", "");
        if (anchor.isEmpty() || id.isEmpty() || token.isEmpty()) return;
        var candidates = routes.routes(anchor);
        String endpoint = candidates.get(retries % candidates.size());
        Request request = new Request.Builder().url(endpoint + "/v1/devices/" + id + "/connect")
                .header("Authorization", "Bearer " + token).build();
        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket current, Response response) {
                main.post(() -> {
                    if (socket != current) return;
                    if (!executing) recoverReceipt();
                    online = true;
                    connectedOrigin = endpoint;
                    retries = 0;
                    lastHealthAt = SystemClock.elapsedRealtime();
                    send(json("kind", "hello", "health", health(), "receipt", receipt));
                });
            }

            @Override public void onMessage(WebSocket current, String content) {
                main.post(() -> {
                    if (socket == current && online && content.length() <= 16_384) handle(Store.parse(content));
                });
            }

            @Override public void onClosing(WebSocket current, int code, String reason) {
                current.close(code, null);
            }

            @Override public void onClosed(WebSocket current, int code, String reason) {
                main.post(() -> disconnected(current, false));
            }

            @Override public void onFailure(WebSocket current, Throwable error, Response response) {
                int status = response == null ? 0 : response.code();
                main.post(() -> disconnected(current, status == 401 || status == 403));
            }
        });
    }

    private void disconnected(WebSocket current, boolean rejected) {
        if (socket != current) return;
        if (rejected) {
            pairingRejected = true;
            disconnect();
            return;
        }
        long delay = Math.min(60_000, 1000L << Math.min(6, retries++));
        reconnectAfter(delay + ThreadLocalRandom.current().nextLong(400));
    }

    private void send(JSONObject frame) {
        send(socket, frame.toString());
    }

    private void send(WebSocket current, String message) {
        if (current == null || current != socket) return;
        if (current.queueSize() >= MAX_SEND_QUEUE_BYTES || !current.send(message)) disconnected(current, false);
    }

    private int heartbeatInterval() {
        return executing ? ACTIVE_HEARTBEAT_MS : ui.unlocked() ? 90_000 : 180_000;
    }

    private void publishHealth() {
        lastHealthAt = SystemClock.elapsedRealtime();
        send(json("kind", "health", "health", health()));
    }

    private void handle(JSONObject frame) {
        if (frame.optString("kind").equals("control")) {
            remoteStopped = frame.optBoolean("stopped");
            return;
        }
        if (!frame.optString("kind").equals("task")) return;
        String id = frame.optString("id");
        String action = frame.optString("action");
        JSONObject args = frame.optJSONObject("args");
        if (id.isEmpty() || args == null || remoteStopped || !prefs.getBoolean("enabled", false)) return;
        if (id.equals(receipt.optString("id"))) {
            if (receipt.optString("stage").equals("done")) send(receipt);
            return;
        }
        if (executing) {
            send(json("kind", "result", "id", id, "state", "uncertain", "result", json("code", "device_busy")));
            return;
        }
        JSONObject expectation = action.equals("launch") ? json("package", args.optString("package")) : new JSONObject();
        JSONObject started = json("id", id, "stage", "started", "action", action, "expectation", expectation);
        if (!persist(started)) {
            send(json("kind", "result", "id", id, "state", "failed", "result", json("code", "local_store_unavailable")));
            return;
        }
        executing = true;
        int generation = configGeneration;
        DeviceUi.Result callback = (state, result) -> main.post(() -> {
            if (generation == configGeneration && executing && id.equals(receipt.optString("id"))) {
                finish(id, action, state, result);
            }
        });
        try {
            if (action.equals("update")) {
                if (prefs.contains("update")) {
                    callback.finish("failed", json("code", "update_already_pending"));
                    return;
                }
                boolean queued = prefs.edit().putString("update", args.toString())
                        .putString("install_status", "awaiting_local_approval").commit();
                callback.finish(queued ? "succeeded" : "failed",
                        json("code", queued ? "awaiting_local_approval" : "local_store_unavailable"));
            } else {
                ui.run(action, args, callback);
            }
        } catch (RuntimeException error) {
            callback.finish(MUTATING.contains(action) ? "uncertain" : "failed", json("code", "android_action_error"));
        }
    }

    private void recoverReceipt() {
        if (!receipt.optString("stage").equals("started")) return;
        String id = receipt.optString("id");
        String action = receipt.optString("action");
        JSONObject expectation = receipt.optJSONObject("expectation");
        boolean verified = expectation != null && action.equals("launch") && ui.verify(action, expectation);
        finish(id, action, verified ? "succeeded" : MUTATING.contains(action) ? "uncertain" : "failed",
                verified ? json("verification", "foreground_observed_after_restart")
                        : json("code", "restarted_during_execution"));
    }

    private void finish(String id, String action, String state, JSONObject result) {
        executing = false;
        JSONObject completed = json("kind", "result", "id", id, "stage", "done", "state", state, "result", result);
        JSONObject stored = completed;
        boolean observation = OBSERVATIONS.contains(action);
        if (observation) {
            stored = json("kind", "result", "id", id, "stage", "done", "state", "failed",
                    "result", json("code", "observation_lost_after_restart"));
        }
        if (!persist(stored)) {
            completed = json("kind", "result", "id", id, "stage", "done",
                    "state", MUTATING.contains(action) ? "uncertain" : "failed",
                    "result", json("code", "local_store_unavailable"));
        }
        receipt = completed;
        if (state.equals("succeeded")) prefs.edit().putBoolean("verified_" + action, true).apply();
        if (online) {
            if (observation) {
                WebSocket current = socket;
                JSONObject resultFrame = completed;
                background.execute(() -> {
                    String message = resultFrame.toString();
                    main.post(() -> send(current, message));
                });
            } else {
                send(completed);
            }
            if (online) publishHealth();
        }
    }

    private boolean persist(JSONObject value) {
        if (!prefs.edit().putString("receipt", value.toString()).commit()) return false;
        receipt = value;
        return true;
    }

    String connectionStatus() {
        if (pairingRejected) return "Pairing rejected. Check the device ID and token.";
        if (online && remoteStopped) return "Connected. Remote control is stopped.";
        if (online) return "Connected to Cloudflare.";
        if (!prefs.getBoolean("enabled", false)) return "Pairing saved. Automatic reconnect is paused.";
        if (connections.getActiveNetwork() == null) return "Pairing saved. Waiting for Wi-Fi or mobile data.";
        if (retries > 0) return "Pairing saved. Retrying connection to Cloudflare…";
        return "Pairing saved. Connecting to Cloudflare…";
    }

    private JSONObject health() {
        Network network = connections.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : connections.getNetworkCapabilities(network);
        String transport = caps == null ? "offline" : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular" : "other";
        JSONObject verified = new JSONObject();
        for (String action : new String[]{"launch", "tree", "find", "wait", "tap", "type", "swipe", "back", "home", "screenshot"}) {
            if (prefs.getBoolean("verified_" + action, false)) {
                try { verified.put(action, true); } catch (org.json.JSONException error) { throw new AssertionError(error); }
            }
        }
        return json("sdk", Build.VERSION.SDK_INT, "android", Build.VERSION.RELEASE, "brand", Build.BRAND, "model", Build.MODEL,
                "build", Build.ID, "versionCode", UpdateInstaller.installedVersion(this), "network", transport,
                "firstUnlock", getSystemService(UserManager.class).isUserUnlocked(), "screenOnUnlocked", ui.unlocked(),
                "accessibilityReady", true, "screenshotApi", Build.VERSION.SDK_INT >= 30, "waitApi", true,
                "heartbeatMs", heartbeatInterval(),
                "batteryExempt", getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()),
                "powerSave", getSystemService(PowerManager.class).isPowerSaveMode(),
                "backgroundRestricted", Build.VERSION.SDK_INT >= 28 && getSystemService(ActivityManager.class).isBackgroundRestricted(),
                "installSourceAllowed", getPackageManager().canRequestPackageInstalls(),
                "installStatus", prefs.getString("install_status", "idle"), "verifiedActions", verified,
                "connectedOrigin", connectedOrigin, "apkSignerSha256", apkSignerSha256);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        if (networkRegistered) connections.unregisterNetworkCallback(network);
        if (routes != null) routes.stop();
        main.removeCallbacksAndMessages(null);
        disconnect();
        background.shutdown();
        super.onDestroy();
    }
}
