package dev.androidagent.runtime;

import static dev.androidagent.runtime.Store.json;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

final class DeviceUi {
    interface Result {
        void finish(String state, JSONObject result);
    }

    private final AgentService service;
    private final Handler main;
    private final Executor background;
    private long lastScreenshot = -1500;

    DeviceUi(AgentService service, Handler main, Executor background) {
        this.service = service;
        this.main = main;
        this.background = background;
    }

    boolean unlocked() {
        return service.getSystemService(PowerManager.class).isInteractive()
                && !service.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    private boolean protectedPackage(String name) {
        return name.equals(service.getPackageName()) || name.contains("permissioncontroller")
                || name.contains("packageinstaller");
    }

    private AccessibilityNodeInfo activeRoot() {
        if (!unlocked()) return null;
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null || root.getPackageName() == null) return null;
        return protectedPackage(root.getPackageName().toString()) ? null : root;
    }

    void run(String action, JSONObject args, Result result) {
        if (action.equals("wait")) {
            waitForNode(args.optJSONObject("selector"), SystemClock.uptimeMillis() + args.optInt("timeoutMs"), result);
            return;
        }
        if (!unlocked()) {
            failure(result, "screen_locked_or_off");
            return;
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            // App launch is available from our setup screen. Gestures and inspection are not.
            AccessibilityNodeInfo current = service.getRootInActiveWindow();
            if (action.equals("launch") && current != null && current.getPackageName() != null
                    && service.getPackageName().contentEquals(current.getPackageName())) {
                launch(args.optString("package"), result);
                return;
            }
            failure(result, "window_unavailable");
            return;
        }
        switch (action) {
            case "tree":
            case "find":
                JSONObject selector = action.equals("find") ? args.optJSONObject("selector") : null;
                JSONArray nodes = new JSONArray();
                Scan scan = scan(root);
                for (Node entry : scan.nodes) {
                    if (selector == null || matches(entry.info, selector)) nodes.put(describe(entry));
                }
                result.finish("succeeded", json("nodes", nodes, "truncated", scan.truncated,
                        "package", root.getPackageName().toString()));
                return;
            case "launch":
                launch(args.optString("package"), result);
                return;
            case "tap":
                tap(root, args, result);
                return;
            case "type":
                type(root, args.optString("text"), result);
                return;
            case "swipe":
                gesture(root, args.optJSONObject("from"), args.optJSONObject("to"), args.optInt("durationMs"), result);
                return;
            case "back":
            case "home":
                int globalAction = action.equals("back") ? AccessibilityService.GLOBAL_ACTION_BACK
                        : AccessibilityService.GLOBAL_ACTION_HOME;
                if (service.performGlobalAction(globalAction)) result.finish("succeeded", json("verification", "system_accepted"));
                else failure(result, "global_action_rejected");
                return;
            case "screenshot":
                screenshot(result);
                return;
            default:
                failure(result, "unsupported_action");
        }
    }

    private void waitForNode(JSONObject selector, long deadline, Result result) {
        if (!unlocked()) {
            failure(result, "screen_locked_or_off");
            return;
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root != null) {
            for (Node node : scan(root).nodes) {
                if (matches(node.info, selector)) {
                    result.finish("succeeded", json("node", describe(node), "package", root.getPackageName().toString()));
                    return;
                }
            }
        }
        if (SystemClock.uptimeMillis() >= deadline) failure(result, "condition_not_observed");
        else main.postDelayed(() -> waitForNode(selector, deadline, result), 400);
    }

    boolean verify(String action, JSONObject args) {
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) return false;
        switch (action) {
            case "launch":
                return args.optString("package").contentEquals(root.getPackageName());
            case "tap":
                JSONObject expect = args.optJSONObject("expect");
                return expect != null && scan(root).nodes.stream().anyMatch(node -> matches(node.info, expect));
            case "type":
                AccessibilityNodeInfo field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                return field != null && field.isEditable() && !field.isPassword()
                        && field.getText() != null && args.optString("text").contentEquals(field.getText());
            default:
                return false;
        }
    }

    private void launch(String packageName, Result result) {
        if (protectedPackage(packageName)) {
            failure(result, "app_protected");
            return;
        }
        JSONObject args = json("package", packageName);
        if (verify("launch", args)) {
            result.finish("succeeded", json("verification", "already_foreground"));
            return;
        }
        Intent intent = service.getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent == null) {
            failure(result, "app_not_launchable");
            return;
        }
        try {
            service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException error) {
            failure(result, "launch_rejected");
            return;
        }
        verifySoon(() -> verify("launch", args), SystemClock.uptimeMillis() + 3500, result);
    }

    private void type(AccessibilityNodeInfo root, String text, Result result) {
        AccessibilityNodeInfo field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (field == null || field.isPassword() || !field.isEditable() || !field.isEnabled()) {
            failure(result, "supported_editor_required");
            return;
        }
        if (text.contentEquals(field.getText() == null ? "" : field.getText())) {
            result.finish("succeeded", json("verification", "already_set"));
            return;
        }
        android.os.Bundle values = new android.os.Bundle();
        values.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, values)) {
            failure(result, "editor_rejected_text");
            return;
        }
        final int window = root.getWindowId();
        final CharSequence viewId = field.getViewIdResourceName();
        verifySoon(() -> {
            AccessibilityNodeInfo current = activeRoot();
            if (current == null || current.getWindowId() != window) return false;
            AccessibilityNodeInfo focused = current.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            return focused != null && java.util.Objects.equals(viewId, focused.getViewIdResourceName())
                    && verify("type", json("text", text));
        }, SystemClock.uptimeMillis() + 2000, result);
    }

    private void tap(AccessibilityNodeInfo root, JSONObject args, Result result) {
        JSONObject expect = args.optJSONObject("expect");
        Result after = (state, value) -> {
            if (state.equals("succeeded") && expect != null) {
                verifySoon(() -> verify("tap", args), SystemClock.uptimeMillis() + 2500, result);
            } else {
                result.finish(state, value);
            }
        };
        JSONObject selector = args.optJSONObject("selector");
        if (selector == null) {
            gesture(root, args.optJSONObject("point"), null, 70, after);
            return;
        }
        Scan scan = scan(root);
        List<Node> matches = scan.nodes.stream().filter(node -> node.info.isVisibleToUser() && matches(node.info, selector))
                .collect(java.util.stream.Collectors.toList());
        if (matches.size() != 1 || scan.truncated) {
            failure(result, scan.truncated ? "tree_truncated" : (matches.isEmpty() ? "selector_not_found" : "selector_ambiguous"));
            return;
        }
        AccessibilityNodeInfo node = matches.get(0).info;
        if (node.isPassword() || !node.isEnabled()) {
            failure(result, "node_unavailable");
        } else if (node.isClickable()) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                after.finish("succeeded", json("verification", "node_action_accepted"));
            } else {
                failure(result, "node_action_rejected");
            }
        } else {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            gesture(root, json("x", bounds.centerX(), "y", bounds.centerY()), null, 70, after);
        }
    }

    private void gesture(AccessibilityNodeInfo root, JSONObject start, JSONObject end, int duration, Result result) {
        Rect window = new Rect();
        root.getBoundsInScreen(window);
        if (start == null || !window.contains(start.optInt("x", -1), start.optInt("y", -1))
                || (end != null && !window.contains(end.optInt("x", -1), end.optInt("y", -1)))) {
            failure(result, "point_outside_window");
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && root.getWindow() != null
                && root.getWindow().getDisplayId() != Display.DEFAULT_DISPLAY) {
            failure(result, "unsupported_display");
            return;
        }
        Path path = new Path();
        path.moveTo(start.optInt("x"), start.optInt("y"));
        if (end != null) path.lineTo(end.optInt("x"), end.optInt("y"));
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
        if (!service.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription description) {
                result.finish("succeeded", json("verification", "gesture_completed"));
            }
            @Override public void onCancelled(GestureDescription description) {
                result.finish("uncertain", json("code", "gesture_interrupted"));
            }
        }, main)) failure(result, "gesture_rejected");
    }

    private void screenshot(Result result) {
        if (Build.VERSION.SDK_INT < 30) {
            failure(result, "requires_android_11");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastScreenshot < 1500) {
            failure(result, "capture_rate_limited");
            return;
        }
        lastScreenshot = now;
        PowerManager power = service.getSystemService(PowerManager.class);
        boolean constrained = power.isPowerSaveMode()
                || service.getSystemService(ConnectivityManager.class).getRestrictBackgroundStatus()
                        == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                || (Build.VERSION.SDK_INT >= 29 && power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE);
        int maxDimension = constrained ? 720 : 960;
        int quality = constrained ? 58 : 65;
        service.takeScreenshot(Display.DEFAULT_DISPLAY, background, new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult capture) {
                try (android.hardware.HardwareBuffer buffer = capture.getHardwareBuffer()) {
                    Bitmap borrowed = Bitmap.wrapHardwareBuffer(buffer, capture.getColorSpace());
                    if (borrowed == null) {
                        failure(result, "capture_unavailable");
                        return;
                    }
                    Bitmap source = borrowed.copy(Bitmap.Config.ARGB_8888, false);
                    borrowed.recycle();
                    if (source == null) {
                        failure(result, "capture_unavailable");
                        return;
                    }
                    Bitmap scaled = source;
                    try {
                        float ratio = Math.min(1f, (float) maxDimension / Math.max(source.getWidth(), source.getHeight()));
                        scaled = Bitmap.createScaledBitmap(source, Math.max(1, Math.round(source.getWidth() * ratio)),
                                Math.max(1, Math.round(source.getHeight() * ratio)), true);
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, bytes) || bytes.size() > 215_000) {
                            failure(result, "capture_too_large");
                            return;
                        }
                        result.finish("succeeded", json("mimeType", "image/jpeg", "width", scaled.getWidth(),
                                "height", scaled.getHeight(), "imageBase64", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)));
                    } finally {
                        if (scaled != source) scaled.recycle();
                        source.recycle();
                    }
                } catch (RuntimeException error) {
                    failure(result, "capture_unavailable");
                }
            }

            @Override public void onFailure(int errorCode) {
                result.finish("failed", json("code", "capture_rejected", "androidCode", errorCode));
            }
        });
    }

    private void verifySoon(BooleanSupplier observed, long deadline, Result result) {
        if (observed.getAsBoolean()) {
            result.finish("succeeded", json("verification", "postcondition_observed"));
        } else if (SystemClock.uptimeMillis() >= deadline) {
            result.finish("uncertain", json("code", "postcondition_not_observed"));
        } else {
            main.postDelayed(() -> verifySoon(observed, deadline, result), 180);
        }
    }

    private static void failure(Result result, String code) {
        result.finish("failed", json("code", code));
    }

    private static boolean matches(AccessibilityNodeInfo node, JSONObject selector) {
        return !node.isPassword()
                && matchesField(selector, "id", node.getViewIdResourceName())
                && matchesField(selector, "text", node.isEditable() ? null : node.getText())
                && matchesField(selector, "description", node.getContentDescription());
    }

    private static boolean matchesField(JSONObject selector, String key, CharSequence value) {
        return !selector.has(key) || (value != null && selector.optString(key).contentEquals(value));
    }

    private static Scan scan(AccessibilityNodeInfo root) {
        List<Node> nodes = new ArrayList<>();
        ArrayDeque<Node> stack = new ArrayDeque<>();
        stack.push(new Node(root, -1));
        boolean truncated = false;
        while (!stack.isEmpty() && nodes.size() < 180) {
            Node item = stack.pop();
            int index = nodes.size();
            nodes.add(item);
            if (item.info.isPassword()) continue;
            int children = item.info.getChildCount();
            if (children > 180) truncated = true;
            for (int i = Math.min(children, 180) - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = item.info.getChild(i);
                if (child != null) stack.push(new Node(child, index));
            }
        }
        return new Scan(nodes, truncated || !stack.isEmpty());
    }

    private static JSONObject describe(Node entry) {
        AccessibilityNodeInfo node = entry.info;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return json("parent", entry.parent, "id", clip(node.getViewIdResourceName()),
                "class", clip(node.getClassName()), "text", node.isPassword() || node.isEditable() ? null : clip(node.getText()),
                "description", node.isPassword() ? null : clip(node.getContentDescription()),
                "visible", node.isVisibleToUser(), "clickable", node.isClickable(), "editable", node.isEditable(),
                "bounds", new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom));
    }

    private static String clip(CharSequence value) {
        return value == null ? null : value.subSequence(0, Math.min(value.length(), 160)).toString();
    }

    private record Node(AccessibilityNodeInfo info, int parent) {}
    private record Scan(List<Node> nodes, boolean truncated) {}
}
