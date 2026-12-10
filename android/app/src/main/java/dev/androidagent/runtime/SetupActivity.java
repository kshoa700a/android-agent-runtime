package dev.androidagent.runtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public final class SetupActivity extends Activity {
    private static final int IMPORT_PAIRING = 100;
    private static final int MAX_PAIRING_BYTES = 4096;
    private SharedPreferences prefs;
    private EditText endpoint;
    private EditText device;
    private EditText token;
    private TextView status;
    private TextView batteryStatus;
    private TextView installStatus;
    private Button updateButton;
    private Button declineButton;
    private Button resumeButton;
    private Button disconnectButton;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            renderStatus();
            main.postDelayed(this, 650);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = Store.config(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout screen = new LinearLayout(this);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setPadding(padding, padding, padding, padding);
        scroll.addView(screen);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            view.setPadding(0, top, 0, bottom);
            return insets;
        });
        setContentView(scroll);
        TextView title = label(screen, "Android Agent Runtime");
        title.setTextSize(28);
        status = label(screen, "");
        batteryStatus = label(screen, "");
        button(screen, "Open pairing file", this::openPairingFile);
        LinearLayout manual = new LinearLayout(this);
        manual.setOrientation(LinearLayout.VERTICAL);
        manual.setVisibility(android.view.View.GONE);
        button(screen, "Manual pairing", () -> manual.setVisibility(
                manual.getVisibility() == android.view.View.VISIBLE ? android.view.View.GONE : android.view.View.VISIBLE));
        screen.addView(manual);
        endpoint = field(manual, "Worker HTTPS origin", prefs.getString("endpoint", getString(R.string.default_worker_url)), InputType.TYPE_TEXT_VARIATION_URI);
        device = field(manual, "Device ID", prefs.getString("device", ""), InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        token = field(manual, "Device token", "", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        button(manual, "Save pairing and connect", this::pair);
        button(screen, "Open Accessibility settings", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        resumeButton = button(screen, "Resume connection", this::resumePairing);
        disconnectButton = button(screen, "Stop remote control", this::disconnect);
        button(screen, "Open battery settings", () -> {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (ActivityNotFoundException error) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            }
        });
        installStatus = label(screen, "");
        updateButton = button(screen, "Review APK update", this::reviewUpdate);
        declineButton = button(screen, "Decline update", () -> {
            if (!UpdateInstaller.isPreparing() && UpdateInstaller.clearSession(this, "declined")) {
                prefs.edit().remove("update").apply();
            }
            renderStatus();
        });
        renderStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        UpdateInstaller.recover(this);
        RecoveryJob.sync(this);
        main.removeCallbacks(refresh);
        main.post(refresh);
    }

    @Override protected void onPause() {
        main.removeCallbacks(refresh);
        super.onPause();
    }

    private TextView label(LinearLayout screen, String content) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(16);
        view.setPadding(0, 12, 0, 12);
        screen.addView(view);
        return view;
    }

    private EditText field(LinearLayout screen, String name, String initial, int type) {
        label(screen, name);
        EditText view = new EditText(this);
        view.setSingleLine(true);
        view.setInputType(InputType.TYPE_CLASS_TEXT | type);
        view.setText(initial);
        if (type == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            view.setSaveEnabled(false);
            view.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        screen.addView(view);
        return view;
    }

    private Button button(LinearLayout screen, String title, Runnable task) {
        Button button = new Button(this);
        button.setText(title);
        button.setOnClickListener(view -> task.run());
        screen.addView(button);
        return button;
    }

    private void openPairingFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json");
        startActivityForResult(intent, IMPORT_PAIRING);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT_PAIRING || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            try (InputStream source = getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                if (source == null) throw new IllegalArgumentException();
                byte[] chunk = new byte[1024];
                for (int size; (size = source.read(chunk)) != -1;) {
                    if (output.size() + size > MAX_PAIRING_BYTES) throw new IllegalArgumentException();
                    output.write(chunk, 0, size);
                }
                PairingProfile profile = PairingProfile.parse(new String(output.toByteArray(), StandardCharsets.UTF_8));
                runOnUiThread(() -> confirmImport(profile.deviceId(), profile.token()));
            } catch (Exception ignored) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, "Could not open this pairing file.", Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "read-pairing-file").start();
    }

    private void confirmImport(String id, String credential) {
        if (isFinishing() || isDestroyed()) return;
        String origin = getString(R.string.default_worker_url);
        String previous = prefs.getString("device", "");
        String message = previous.isEmpty() || previous.equals(id)
                ? "Connect " + id + " to " + origin + "?"
                : "Replace the saved pairing for " + previous + " with " + id + "?";
        new AlertDialog.Builder(this).setTitle("Pair this phone").setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Pair", (dialog, button) -> savePairing(origin, id, credential)).show();
    }

    private void pair() {
        String url = RouteDirectory.httpsOrigin(endpoint.getText().toString());
        String id = device.getText().toString().trim();
        String proposed = token.getText().toString().trim();
        String previous = prefs.getString("token", "");
        if (proposed.isEmpty()) proposed = previous;
        if (url.isEmpty()) {
            endpoint.setError("Enter the HTTPS Worker origin");
            return;
        }
        if (!PairingProfile.validDevice(id)) {
            device.setError("Use lowercase letters, digits and hyphens");
            return;
        }
        if (!PairingProfile.validToken(proposed)) {
            token.setError("Enter the device token");
            return;
        }
        if (!previous.isEmpty() && !url.equals(prefs.getString("endpoint", "")) && token.getText().length() == 0) {
            token.setError("Enter the token again to authorize this new origin, or use the pairing file.");
            return;
        }
        savePairing(url, id, proposed);
    }

    private void savePairing(String url, String id, String credential) {
        boolean changed = !url.equals(prefs.getString("endpoint", "")) || !id.equals(prefs.getString("device", ""))
                || !credential.equals(prefs.getString("token", ""));
        if (changed && AgentService.instance != null && AgentService.instance.isExecuting()) {
            Toast.makeText(this, "Wait for the current task to complete before changing pairing.", Toast.LENGTH_LONG).show();
            return;
        }
        if (changed && (UpdateInstaller.isPreparing() || !UpdateInstaller.clearSession(this, "idle"))) {
            Toast.makeText(this, "Wait for the APK update or resolve its install session before changing pairing.", Toast.LENGTH_LONG).show();
            return;
        }
        boolean wasEnabled = prefs.getBoolean("enabled", false);
        var edit = prefs.edit().putString("endpoint", url).putString("device", id).putString("token", credential)
                .putBoolean("enabled", true);
        if (changed) edit.remove("receipt").remove("update");
        if (!edit.commit()) {
            Toast.makeText(this, "Could not save pairing.", Toast.LENGTH_LONG).show();
            return;
        }
        endpoint.setText(url);
        device.setText(id);
        token.setText("");
        if (AgentService.instance != null) {
            if (changed || !wasEnabled) AgentService.instance.refreshConfiguration(changed);
            else AgentService.instance.retryIfDisconnected();
        }
        Toast.makeText(this, "Pairing saved. Automatic reconnect is enabled.", Toast.LENGTH_SHORT).show();
        renderStatus();
    }

    private void resumePairing() {
        prefs.edit().putBoolean("enabled", true).apply();
        RecoveryJob.sync(this);
        if (AgentService.instance != null) AgentService.instance.refreshConfiguration(false);
        renderStatus();
    }

    private void disconnect() {
        prefs.edit().putBoolean("enabled", false).apply();
        RecoveryJob.sync(this);
        if (AgentService.instance != null) AgentService.instance.refreshConfiguration(false);
        renderStatus();
    }

    private void renderStatus() {
        boolean saved = !prefs.getString("token", "").isEmpty();
        boolean enabled = prefs.getBoolean("enabled", false);
        boolean exempt = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        batteryStatus.setText(exempt ? "Battery optimization exemption enabled." : "Android may delay background reconnect while idle.");
        resumeButton.setVisibility(saved && !enabled ? android.view.View.VISIBLE : android.view.View.GONE);
        disconnectButton.setVisibility(saved && enabled ? android.view.View.VISIBLE : android.view.View.GONE);
        token.setHint(saved ? "Saved on this phone. Leave blank to keep it." : "Paste the device token");
        if (!saved) {
            status.setText("Open your pairing file to connect this phone.");
        } else if (!prefs.getBoolean("enabled", false)) {
            status.setText("Pairing saved. Automatic reconnect is paused.");
        } else if (AgentService.instance == null) {
            status.setText("Pairing saved. Enable Android Agent Runtime in Accessibility settings to connect.");
        } else {
            status.setText(AgentService.instance.connectionStatus());
        }
        String state = prefs.getString("install_status", "idle");
        installStatus.setText(state.equals("idle") ? "" : "APK update · " + state.replace('_', ' '));
        boolean pending = prefs.contains("update");
        boolean confirmation = UpdateInstaller.confirmation != null;
        boolean installing = UpdateInstaller.isPreparing() || state.equals("waiting_for_android");
        updateButton.setVisibility(pending || confirmation ? android.view.View.VISIBLE : android.view.View.GONE);
        updateButton.setText(confirmation ? "Open Android install confirmation" : "Review APK update");
        updateButton.setEnabled(confirmation || !installing);
        declineButton.setVisibility(pending && !confirmation && !UpdateInstaller.isPreparing()
                ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private void reviewUpdate() {
        if (UpdateInstaller.confirmation != null) {
            try {
                startActivity(UpdateInstaller.confirmation);
            } catch (ActivityNotFoundException | SecurityException error) {
                UpdateInstaller.confirmation = null;
                UpdateInstaller.status(this, "android_confirmation_unavailable");
                renderStatus();
            }
            return;
        }
        JSONObject update = Store.parse(prefs.getString("update", null));
        if (!update.has("url")) return;
        String host = Uri.parse(update.optString("url")).getHost();
        new AlertDialog.Builder(this).setTitle("Install runtime update")
                .setMessage("Version " + update.optLong("versionCode") + " from " + host
                        + "\n\nThe app verifies the APK checksum, package and signing certificate before asking Android to install it.")
                .setNegativeButton("Back", null)
                .setPositiveButton("Continue", (dialog, button) -> {
                    if (!getPackageManager().canRequestPackageInstalls()) {
                        UpdateInstaller.status(this, "install_source_permission_required");
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                        } catch (ActivityNotFoundException | SecurityException error) {
                            UpdateInstaller.status(this, "install_source_settings_unavailable");
                        }
                    } else {
                        UpdateInstaller.request(this, update);
                        renderStatus();
                    }
                }).show();
    }
}
