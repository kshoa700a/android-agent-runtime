package dev.androidagent.runtime;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

final class Store {
    static SharedPreferences config(Context context) {
        return context.getSharedPreferences("runtime", Context.MODE_PRIVATE);
    }

    static JSONObject json(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) {
                result.put((String) pairs[i], pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]);
            }
            return result;
        } catch (JSONException error) {
            throw new IllegalArgumentException(error);
        }
    }

    static JSONObject parse(String value) {
        if (value != null) {
            try {
                return new JSONObject(value);
            } catch (JSONException ignored) {
                // Corrupt or incomplete state is handled as a missing receipt.
            }
        }
        return new JSONObject();
    }

    private Store() {}
}
