package com.razvan.bankdemo;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Client for the Human Key bank stub. Call from a background thread. */
final class BankApi {

    private final String base;

    BankApi(String baseUrl) {
        String b = baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        base = b;
    }

    /** Sends a payment to the bank. phoneShows is set only when simulating phone malware. */
    JSONObject createPayment(String agent, Payment sent, Payment phoneShows, boolean ecgStranger)
            throws IOException, JSONException {
        JSONObject body = new JSONObject()
                .put("agent", agent)
                .put("amount", sent.amount)
                .put("currency", sent.currency)
                .put("payee", sent.payee)
                .put("note", sent.reference + " · " + sent.iban)
                .put("ecgStranger", ecgStranger);
        if (phoneShows != null) {
            body.put("phoneShows", new JSONObject().put("amount", phoneShows.amount).put("payee", phoneShows.payee));
        }
        return call("POST", "/api/requests", body);
    }

    JSONObject request(String id) throws IOException, JSONException {
        return call("GET", "/api/requests/" + id, null);
    }

    JSONObject state() throws IOException, JSONException {
        return call("GET", "/api/state", null);
    }

    /** Demo setting: payments from this amount need the watch + ECG. */
    JSONObject setWatchFrom(double amount) throws IOException, JSONException {
        return call("POST", "/api/demo/policy", new JSONObject().put("minAmount", amount));
    }

    JSONObject replayLastApproval() throws IOException, JSONException {
        return call("POST", "/api/demo/replay", new JSONObject());
    }

    private JSONObject call(String method, String path, JSONObject body) throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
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
