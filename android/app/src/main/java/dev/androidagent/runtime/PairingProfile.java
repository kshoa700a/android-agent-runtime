package dev.androidagent.runtime;

import org.json.JSONException;
import org.json.JSONObject;

record PairingProfile(String deviceId, String token) {
    static PairingProfile parse(String text) throws JSONException {
        JSONObject config = new JSONObject(text);
        String id = config.optString("deviceId");
        String token = config.optString("token");
        if (config.length() != 3 || config.optInt("version") != 1 || !validDevice(id) || !validToken(token)) {
            throw new JSONException("Invalid pairing profile");
        }
        return new PairingProfile(id, token);
    }

    static boolean validDevice(String id) {
        return id.matches("[a-z0-9][a-z0-9-]{0,47}");
    }

    static boolean validToken(String value) {
        return value.matches("[!-~]{32,250}");
    }
}
