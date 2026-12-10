package dev.androidagent.runtime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

public final class InstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        int expected = Store.config(context).getInt("install_session", -1);
        int session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (expected == -1 || session != expected) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            UpdateInstaller.confirmation = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            UpdateInstaller.status(context, UpdateInstaller.confirmation == null
                    ? "android_confirmation_unavailable" : "android_confirmation_required");
            return;
        }
        UpdateInstaller.confirmation = null;
        var prefs = Store.config(context).edit().remove("install_session");
        if (status == PackageInstaller.STATUS_SUCCESS) prefs.remove("update").putString("install_status", "installed");
        else prefs.putString("install_status", switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED -> "android_install_aborted";
            case PackageInstaller.STATUS_FAILURE_BLOCKED -> "android_install_blocked";
            case PackageInstaller.STATUS_FAILURE_CONFLICT -> "android_install_conflict";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "android_install_incompatible";
            case PackageInstaller.STATUS_FAILURE_INVALID -> "android_install_invalid";
            case PackageInstaller.STATUS_FAILURE_STORAGE -> "android_install_storage_failed";
            default -> "android_install_failed";
        });
        prefs.apply();
    }
}
