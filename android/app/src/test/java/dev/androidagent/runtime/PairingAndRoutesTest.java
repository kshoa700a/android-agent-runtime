package dev.androidagent.runtime;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class PairingAndRoutesTest {
    private static final String PRIMARY = "https://runtime.example";
    private static final String BACKUP = "https://backup.example";

    @Test public void pairingImportsOnlyDeviceIdentityAndToken() throws Exception {
        String token = "example-device-token-with-at-least-32-characters";
        JSONObject file = new JSONObject().put("version", 1).put("deviceId", "phone-2").put("token", token);
        assertEquals(new PairingProfile("phone-2", token), PairingProfile.parse(file.toString()));
        assertThrows(JSONException.class, () -> PairingProfile.parse(file.put("endpoint", BACKUP).toString()));
        file.remove("endpoint");
        assertThrows(JSONException.class, () -> PairingProfile.parse(file.put("token", "short").toString()));
    }

    @Test public void originRequiresAnUnadornedHttpsAddress() {
        assertEquals(PRIMARY, RouteDirectory.httpsOrigin(" https://RUNTIME.example/ "));
        assertEquals("", RouteDirectory.httpsOrigin("https://user@runtime.example"));
        assertEquals("", RouteDirectory.httpsOrigin("http://runtime.example"));
        assertEquals("", RouteDirectory.httpsOrigin(PRIMARY + "/api/.."));
        assertEquals("", RouteDirectory.httpsOrigin(PRIMARY + "/?"));
        assertEquals("", RouteDirectory.httpsOrigin(PRIMARY + "/#"));
    }

    @Test public void advertisedOriginPrecedesPairingOriginAndDuplicatesAreRemoved() throws Exception {
        JSONObject manifest = new JSONObject("{\"version\":1,\"origins\":[\"" + BACKUP + "\",\""
                + BACKUP + "/\",\"http://unsafe.example\"]}");
        assertEquals(Arrays.asList(BACKUP, PRIMARY), RouteDirectory.candidates(PRIMARY, manifest));
    }

    @Test public void invalidAndUnknownRouteDocumentsUseOriginalOrigin() throws Exception {
        assertEquals(Collections.singletonList(PRIMARY), RouteDirectory.candidates(PRIMARY, new JSONObject()));
        JSONObject future = new JSONObject("{\"version\":2,\"origins\":[\"" + BACKUP + "\"]}");
        assertEquals(Collections.singletonList(PRIMARY), RouteDirectory.candidates(PRIMARY, future));
    }
}
