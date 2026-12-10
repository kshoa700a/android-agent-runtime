package dev.androidagent.runtime;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** The paired origin can delegate to other HTTPS origins for the same runtime. */
final class RouteDirectory {
    private static final long REFRESH_MS = 30 * 60_000;
    private static final long RETRY_MS = 2 * 60_000;
    private static final long CACHE_MS = 7 * 24 * 60 * 60_000L;
    private static final long MAX_BYTES = 4096;
    private final SharedPreferences prefs;
    private final Handler main;
    private final OkHttpClient client;
    private Call refresh;
    private String anchor = "";
    private long nextRefresh;

    RouteDirectory(SharedPreferences prefs, Handler main, OkHttpClient client) {
        this.prefs = prefs;
        this.main = main;
        this.client = client.newBuilder().callTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false).build();
    }

    static String httpsOrigin(String input) {
        String value = input.trim();
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (!uri.getRawPath().isEmpty() && !uri.getRawPath().equals("/"))) return "";
        } catch (IllegalArgumentException error) {
            return "";
        }
        HttpUrl url = HttpUrl.parse(value);
        if (url == null) return "";
        String normalized = url.toString();
        return normalized.substring(0, normalized.length() - 1);
    }

    static List<String> candidates(String anchor, JSONObject manifest) {
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        JSONArray endpoints = manifest.optJSONArray("origins");
        if (manifest.optInt("version") == 1 && endpoints != null && endpoints.length() <= 3) {
            for (int i = 0; i < endpoints.length(); i++) {
                Object item = endpoints.opt(i);
                if (!(item instanceof String)) continue;
                String origin = httpsOrigin((String) item);
                if (!origin.isEmpty()) origins.add(origin);
            }
        }
        origins.add(anchor);
        return new ArrayList<>(origins);
    }

    List<String> routes(String endpoint) {
        if (!anchor.equals(endpoint)) {
            stop();
            anchor = endpoint;
            nextRefresh = 0;
        }
        refreshIfDue();
        long age = System.currentTimeMillis() - prefs.getLong("routes_fetched", 0L);
        String cached = prefs.getString("routes_origin", "").equals(anchor) && age >= 0 && age <= CACHE_MS
                ? prefs.getString("routes_document", null) : null;
        return candidates(anchor, Store.parse(cached));
    }

    private void refreshIfDue() {
        if (refresh != null || SystemClock.elapsedRealtime() < nextRefresh || httpsOrigin(anchor).isEmpty()) return;
        String requestedAnchor = anchor;
        Request request = new Request.Builder().url(requestedAnchor + "/.well-known/android-agent-runtime.json")
                .header("Accept", "application/json").build();
        refresh = client.newCall(request);
        refresh.enqueue(new Callback() {
            @Override public void onFailure(Call current, IOException error) {
                main.post(() -> complete(current, requestedAnchor, null));
            }

            @Override public void onResponse(Call current, Response response) {
                String document = null;
                try (response) {
                    if (response.isSuccessful() && response.body() != null) {
                        var source = response.body().source();
                        source.request(MAX_BYTES + 1);
                        if (source.getBuffer().size() <= MAX_BYTES) {
                            String candidate = source.readUtf8();
                            JSONObject parsed = Store.parse(candidate);
                            JSONArray origins = parsed.optJSONArray("origins");
                            if (parsed.optInt("version") == 1 && origins != null && origins.length() <= 3) {
                                document = candidate;
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Keep the last routes delivered by the paired origin.
                }
                String result = document;
                main.post(() -> complete(current, requestedAnchor, result));
            }
        });
    }

    private void complete(Call current, String requestedAnchor, String document) {
        if (refresh != current) return;
        refresh = null;
        nextRefresh = SystemClock.elapsedRealtime() + (document == null ? RETRY_MS : REFRESH_MS);
        if (document != null) {
            prefs.edit().putString("routes_origin", requestedAnchor).putString("routes_document", document)
                    .putLong("routes_fetched", System.currentTimeMillis()).apply();
        }
    }

    void stop() {
        if (refresh != null) {
            refresh.cancel();
            refresh = null;
        }
    }
}
