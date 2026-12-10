package dev.androidagent.runtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

import java.net.URI;

public final class SetupActivity extends Activity {
    private SharedPreferences prefs;
    private EditText endpoint;
    private EditText device;
    private EditText token;
    private TextView status;
    private TextView installStatus;
    private Button updateButton;
    private Button declineButton;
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
        endpoint = field(screen, "Cloudflare Worker HTTPS URL", prefs.getString("endpoint", getString(R.string.default_worker_url)), InputType.TYPE_TEXT_VARIATION_URI);
        device = field(screen, "Device ID", prefs.getString("device", ""), InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        token = field(screen, "Device token", "", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        button(screen, "Save pairing and connect", this::pair);
        button(screen, "Open Accessibility settings", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        button(screen, "Disconnect", this::disconnect);
        installStatus = label(screen, "");
        updateButton = button(screen, "Review APK update", this::reviewUpdate);
        declineButton = button(screen, "Decline update", () -> {
            prefs.edit().remove("update").putString("install_status", "declined").apply();
            renderStatus();
        });
        renderStatus();
    }

    @Override protected void onResume() {
        super.onResume();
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

    private void pair() {
        String url = endpoint.getText().toString().trim().replaceFirst("/+$", "");
        String id = device.getText().toString().trim();
        String proposed = token.getText().toString().trim();
        String previous = prefs.getString("token", "");
        if (proposed.isEmpty()) proposed = previous;
        try {
            URI uri = new URI(url);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null || !uri.getPath().isEmpty()) {
                throw new IllegalArgumentException();
            }
        } catch (Exception error) {
            endpoint.setError("Enter the HTTPS Worker origin");
            return;
        }
        if (!id.matches("[a-z0-9][a-z0-9-]{0,47}")) {
            device.setError("Use lowercase letters, digits and hyphens");
            return;
        }
        if (!proposed.matches("[!-~]{32,250}")) {
            token.setError("Enter the device token");
            return;
        }
        boolean changed = !url.equals(prefs.getString("endpoint", "")) || !id.equals(prefs.getString("device", ""))
                || !proposed.equals(previous);
        if (changed && AgentService.instance != null && AgentService.instance.isExecuting()) {
            Toast.makeText(this, "Wait for the current task to complete before changing pairing.", Toast.LENGTH_LONG).show();
            return;
        }
        var edit = prefs.edit().putString("endpoint", url).putString("device", id).putString("token", proposed)
                .putBoolean("enabled", true);
        if (changed) edit.remove("receipt").remove("update");
        if (!edit.commit()) {
            Toast.makeText(this, "Could not save pairing.", Toast.LENGTH_LONG).show();
            return;
        }
        token.setText("");
        if (AgentService.instance != null) AgentService.instance.refreshConfiguration(changed);
        Toast.makeText(this, "Pairing saved. Automatic reconnect is enabled.", Toast.LENGTH_SHORT).show();
        renderStatus();
    }

    private void disconnect() {
        prefs.edit().putBoolean("enabled", false).apply();
        if (AgentService.instance != null) AgentService.instance.refreshConfiguration(false);
        renderStatus();
    }

    private void renderStatus() {
        boolean saved = !prefs.getString("token", "").isEmpty();
        token.setHint(saved ? "Saved on this phone. Leave blank to keep it." : "Paste the device token");
        if (!saved) {
            status.setText("Save pairing to enroll this phone.");
        } else if (!prefs.getBoolean("enabled", false)) {
            status.setText("Pairing saved. Automatic reconnect is paused.");
        } else if (AgentService.instance == null) {
            status.setText("Pairing saved. Enable Android Agent Runtime in Accessibility settings to connect.");
        } else {
            status.setText(AgentService.instance.connectionStatus());
        }
        JSONObject update = Store.parse(prefs.getString("update", null));
        String state = prefs.getString("install_status", "idle");
        if (update.optLong("versionCode") > 0 && update.optLong("versionCode") <= UpdateInstaller.installedVersion(this)) {
            prefs.edit().remove("update").putString("install_status", "installed").apply();
            state = "installed";
        }
        installStatus.setText(state.equals("idle") ? "" : "APK update · " + state.replace('_', ' '));
        boolean pending = prefs.contains("update");
        boolean confirmation = UpdateInstaller.confirmation != null;
        boolean installing = state.equals("downloading") || state.equals("waiting_for_android");
        updateButton.setVisibility(pending || confirmation ? android.view.View.VISIBLE : android.view.View.GONE);
        updateButton.setText(confirmation ? "Open Android install confirmation" : "Review APK update");
        updateButton.setEnabled(confirmation || !installing);
        declineButton.setVisibility(pending && !confirmation && !installing ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private void reviewUpdate() {
        if (UpdateInstaller.confirmation != null) {
            Intent confirmation = UpdateInstaller.confirmation;
            UpdateInstaller.confirmation = null;
            startActivity(confirmation);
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
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                    } else {
                        UpdateInstaller.request(this, update);
                        renderStatus();
                    }
                }).show();
    }
}
