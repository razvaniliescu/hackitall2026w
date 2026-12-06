package com.razvan.bankdemo;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Demo account data and demo settings, kept on the phone. Everything here is made up. */
final class Store {

    static final String HOLDER = "Ana Popescu";
    static final String IBAN = "RO49 AAAA 1B31 0075 9384 0000";   // standard documentation example IBAN
    static final String DEMO_PIN = "1234";

    /** Saved recipients for the transfer screen (fictional people and example IBANs). */
    static final Payment[] PAYEES = {
            new Payment("Mihai Ionescu (landlord)", "DE89 3704 0044 0532 0130 00", 800.00, "EUR", "December rent"),
            new Payment("City Power Co.", "RO02 DEMO 0000 0000 0000 0002", 86.40, "EUR", "Electricity, November"),
            new Payment("Elena Popescu", "RO03 DEMO 0000 0000 0000 0003", 50.00, "EUR", "For groceries"),
    };

    static final class Tx {
        final String title, subtitle;
        final double amount;

        Tx(String title, String subtitle, double amount) {
            this.title = title;
            this.subtitle = subtitle;
            this.amount = amount;
        }
    }

    private final SharedPreferences p;

    Store(Context c) {
        p = c.getSharedPreferences("bankdemo", Context.MODE_PRIVATE);
        if (!p.contains("balance")) reset();
    }

    void reset() {
        JSONArray tx = new JSONArray();
        add(tx, "Coffee shop", "Card payment · 4 Dec", -4.80);
        add(tx, "Supermarket", "Card payment · 3 Dec", -54.20);
        add(tx, "City Power Co.", "Direct debit · 2 Dec", -86.40);
        add(tx, "Streaming subscription", "Card payment · 1 Dec", -12.99);
        add(tx, "Employer SRL", "Salary · 1 Dec", 4200.00);
        add(tx, "Pharmacy", "Card payment · 29 Nov", -23.15);
        p.edit().putString("balance", "12480.55").putString("tx", tx.toString()).apply();
    }

    private static void add(JSONArray a, String title, String subtitle, double amount) {
        try {
            a.put(new JSONObject().put("t", title).put("s", subtitle).put("a", amount));
        } catch (JSONException ignored) {
        }
    }

    double balance() {
        return Double.parseDouble(p.getString("balance", "0"));
    }

    List<Tx> transactions() {
        List<Tx> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(p.getString("tx", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new Tx(o.getString("t"), o.getString("s"), o.getDouble("a")));
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Adds a transaction at the top; a non-zero amount also changes the balance. */
    void addTransaction(String title, String subtitle, double amount, boolean affectsBalance) {
        try {
            JSONArray old = new JSONArray(p.getString("tx", "[]"));
            JSONArray a = new JSONArray();
            a.put(new JSONObject().put("t", title).put("s", subtitle).put("a", amount));
            for (int i = 0; i < old.length(); i++) a.put(old.get(i));
            SharedPreferences.Editor e = p.edit().putString("tx", a.toString());
            if (affectsBalance) e.putString("balance", String.valueOf(balance() + amount));
            e.apply();
        } catch (JSONException ignored) {
        }
    }

    // ---- demo settings

    /** Payments from this amount need the watch + ECG. The bank decides; this is the last value it reported. */
    double watchFrom() {
        return Double.longBitsToDouble(p.getLong("watchFrom", Double.doubleToLongBits(500)));
    }

    void setWatchFrom(double amount) {
        p.edit().putLong("watchFrom", Double.doubleToLongBits(amount)).apply();
    }

    String backendUrl() {
        return p.getString("backendUrl", BuildConfig.BACKEND_URL);
    }

    void setBackendUrl(String url) {
        p.edit().putString("backendUrl", url.trim()).apply();
    }

    boolean fingerprintStep() {
        return p.getBoolean("fingerprintStep", true);
    }

    void setFingerprintStep(boolean on) {
        p.edit().putBoolean("fingerprintStep", on).apply();
    }

    boolean malware() {
        return p.getBoolean("malware", false);
    }

    void setMalware(boolean on) {
        p.edit().putBoolean("malware", on).apply();
    }

    /** Demo: the bank is handed a stranger's ECG (from the ECG-ID dataset) instead of the one recorded. */
    boolean ecgStranger() {
        return p.getBoolean("ecgStranger", false);
    }

    void setEcgStranger(boolean on) {
        p.edit().putBoolean("ecgStranger", on).apply();
    }

    /** What the simulated malware sends to the bank instead of what the user entered. */
    Payment malwarePayment(Payment shown) {
        return new Payment(p.getString("malwarePayee", "Unknown account"),
                "LT00 DEMO 0000 0000 0666", Double.parseDouble(p.getString("malwareAmount", "8000")),
                shown.currency, shown.reference);
    }

    void setMalwarePayment(String payee, String amount) {
        p.edit().putString("malwarePayee", payee).putString("malwareAmount", amount).apply();
    }

    String malwarePayee() {
        return p.getString("malwarePayee", "Unknown account");
    }

    String malwareAmount() {
        return p.getString("malwareAmount", "8000");
    }
}
