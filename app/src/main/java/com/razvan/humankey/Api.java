package com.razvan.humankey;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Minimal JSON-over-HTTP client. Call from a background thread. */
final class Api {

    private final String base;

    Api(String baseUrl) {
        String b = baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        base = b;
    }

    JSONObject get(String path) throws IOException, JSONException {
        return call("GET", path, null, 8000);
    }

    JSONObject post(String path, JSONObject body) throws IOException, JSONException {
        return call("POST", path, body, 8000);
    }

    /** POST that may take a while on the bank's side (e.g. waiting for an ECG to sync). */
    JSONObject postSlow(String path, JSONObject body, int readTimeoutMs) throws IOException, JSONException {
        return call("POST", path, body, readTimeoutMs);
    }

    private JSONObject call(String method, String path, JSONObject body, int readTimeoutMs)
            throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod(method);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : readAll(in);
            JSONObject json = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            // Rejections (e.g. a replayed signature) still come back as JSON with an outcome and reason.
            if (code >= 400 && !json.has("outcome")) {
                throw new IOException("HTTP " + code + (json.has("error") ? ": " + json.optString("error") : ""));
            }
            return json;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
