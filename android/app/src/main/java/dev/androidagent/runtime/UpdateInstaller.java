package dev.androidagent.runtime;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

final class UpdateInstaller {
    static final long MAX_APK_BYTES = 70L * 1024 * 1024;
    static Intent confirmation;
    private static volatile boolean preparing;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followSslRedirects(false).callTimeout(120, TimeUnit.SECONDS).build();

    static long installedVersion(Context context) {
        try {
            return version(context.getPackageManager().getPackageInfo(context.getPackageName(), 0));
        } catch (PackageManager.NameNotFoundException error) {
            return -1;
        }
    }

    private static long version(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    static String signingFingerprint(Context context) {
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        try {
            PackageInfo installed = context.getPackageManager().getPackageInfo(context.getPackageName(), flags);
            Signature[] values = signers(installed);
            if (values == null || values.length != 1) return "";
            return hex(MessageDigest.getInstance("SHA-256").digest(values[0].toByteArray()));
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte part : bytes) {
            value.append(Character.forDigit((part & 0xff) >>> 4, 16)).append(Character.forDigit(part & 15, 16));
        }
        return value.toString();
    }

    private static Signature[] signers(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28) return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        return info.signatures;
    }

    static void request(Context context, JSONObject update) {
        Context app = context.getApplicationContext();
        var prefs = Store.config(app);
        if (preparing || confirmation != null || !update.toString().equals(prefs.getString("update", null))) return;
        if (!clearSession(app, "downloading")) return;
        preparing = true;
        WORKER.execute(() -> run(app, update));
    }

    static boolean clearSession(Context context, String state) {
        var prefs = Store.config(context);
        int sessionId = prefs.getInt("install_session", -1);
        if (sessionId != -1) {
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            try {
                if (installer.getSessionInfo(sessionId) != null) installer.abandonSession(sessionId);
            } catch (RuntimeException error) {
                status(context, "session_cleanup_failed");
                return false;
            }
        }
        confirmation = null;
        if (prefs.edit().remove("install_session").putString("install_status", state).commit()) return true;
        status(context, "update_state_save_failed");
        return false;
    }

    static void recover(Context context) {
        var prefs = Store.config(context);
        if (prefs.contains("update")) {
            long version = Store.parse(prefs.getString("update", null)).optLong("versionCode");
            if (version > 0 && version <= installedVersion(context)) {
                prefs.edit().remove("update").remove("install_session").putString("install_status", "installed").apply();
                confirmation = null;
                return;
            }
        }
        String state = prefs.getString("install_status", "idle");
        if (state.equals("downloading") && !preparing) status(context, "download_interrupted");
        if (state.equals("android_confirmation_required") && confirmation == null) {
            status(context, "android_confirmation_interrupted");
        }
        if (state.equals("waiting_for_android") && !preparing) {
            int session = prefs.getInt("install_session", -1);
            if (context.getPackageManager().getPackageInstaller().getSessionInfo(session) == null) {
                status(context, "android_session_interrupted");
            }
        }
    }

    static boolean isPreparing() { return preparing; }

    private static void run(Context context, JSONObject update) {
        PackageInstaller installer = null;
        int sessionId = -1;
        boolean committed = false;
        File apk = null;
        String failure = "update_cache_failed";
        try {
            apk = File.createTempFile("agent-update-", ".apk", context.getCacheDir());
            if (update.optLong("versionCode") <= installedVersion(context)) {
                status(context, "version_not_newer");
                return;
            }
            failure = "apk_download_failed";
            if (!download(update, apk)) {
                status(context, "download_or_digest_failed");
                return;
            }
            failure = "apk_validation_failed";
            if (!validArchive(context, apk, update.optLong("versionCode"))) {
                status(context, "package_version_or_signature_mismatch");
                return;
            }
            failure = "android_session_create_failed";
            installer = context.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(context.getPackageName());
            params.setSize(apk.length());
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            sessionId = installer.createSession(params);
            failure = "android_session_write_failed";
            if (!Store.config(context).edit().putInt("install_session", sessionId).commit()) {
                throw new IOException("Could not save install session");
            }
            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                try (InputStream source = new FileInputStream(apk);
                     OutputStream target = session.openWrite("base.apk", 0, apk.length())) {
                    transfer(source, target, null);
                    session.fsync(target);
                }
                failure = "android_session_commit_failed";
                Intent intent = new Intent(context, InstallReceiver.class);
                PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                if (!Store.config(context).edit().putInt("install_session", sessionId)
                        .putString("install_status", "waiting_for_android").commit()) {
                    throw new IOException("Could not save install session");
                }
                session.commit(pending.getIntentSender());
                committed = true;
            }
        } catch (Exception error) {
            if (!committed) status(context, failure);
        } finally {
            if (sessionId != -1 && !committed) {
                try { installer.abandonSession(sessionId); } catch (RuntimeException ignored) {}
            }
            if (apk != null) apk.delete();
            preparing = false;
        }
    }

    private static boolean download(JSONObject update, File apk) throws Exception {
        Request request = new Request.Builder().url(update.optString("url")).build();
        if (!request.url().isHttps() || !request.url().username().isEmpty() || !request.url().password().isEmpty()) return false;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (Response response = HTTP.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null || response.body().contentLength() > MAX_APK_BYTES) return false;
            try (InputStream source = response.body().byteStream(); OutputStream output = new FileOutputStream(apk)) {
                transfer(source, output, digest);
            }
        }
        return hex(digest.digest()).equals(update.optString("sha256"));
    }

    private static void transfer(InputStream source, OutputStream target, MessageDigest digest) throws IOException {
        byte[] bytes = new byte[32_768];
        long size = 0;
        for (int count; (count = source.read(bytes)) != -1;) {
            size += count;
            if (size > MAX_APK_BYTES) throw new IOException("APK size limit exceeded");
            if (digest != null) digest.update(bytes, 0, count);
            target.write(bytes, 0, count);
        }
    }

    private static boolean validArchive(Context context, File apk, long expectedVersion) throws Exception {
        PackageManager packages = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo existing = packages.getPackageInfo(context.getPackageName(), flags);
        PackageInfo candidate = packages.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        return candidate != null && context.getPackageName().equals(candidate.packageName)
                && version(candidate) == expectedVersion && expectedVersion > version(existing)
                && signers(existing) != null && Arrays.equals(signers(existing), signers(candidate));
    }

    static void status(Context context, String value) {
        Store.config(context).edit().putString("install_status", value).apply();
    }

    private UpdateInstaller() {}
}
