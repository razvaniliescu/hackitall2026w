package com.razvan.humankey;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.Currency;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Human Key on the watch (watch tier of the protocol).
 *
 * Flow for a payment an AI agent asks for:
 *   idle (polls the bank) -> request shown: amount + recipient, pulse sensor starts
 *   -> Approve
 *   -> keep wearing for 5 s (waits for the pulse if it isn't there yet)
 *   -> sign the exact transaction + challenge + measurements -> the bank decides approve / delay / reject.
 *
 * The watch only measures and signs; the bank's policy turns the measurements into a decision.
 * Built for the Pixel Watch 3 (round screen, crown scrolling, key in secure hardware, Wi-Fi to the laptop);
 * still runs on the D41.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERM = 1;
    private static final long POLL_MS = 2000;
    private static final long PULSE_TIMEOUT_MS = 45_000;   // first pulse: a few s on the Pixel, ~20 s on the D41
    private static final String READ_HEART_RATE = "android.permission.health.READ_HEART_RATE";   // Android 16+
    private static final long HOLD_MS = 5000;              // pulse needs ~5 s to drop after removal
    private static final long REQUEST_TIMEOUT_MS = 120_000;
    private static final long REGISTER_MEASURE_MS = 15_000;

    private enum State { SETUP, REGISTER, ECG_ENROLL, IDLE, REQUEST, HOLD, SENDING, ECG, RESULT, SETTINGS, DIAGNOSTICS }

    private static final long ECG_WAIT_MS = 180_000;

    private SharedPreferences prefs;
    private KeyManager keys;
    private SensorMonitor monitor;
    private Vibrator vibrator;
    private WifiLink link;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private Handler ui;
    private ScrollView scroll;
    private LinearLayout content;

    private State state = State.SETUP;
    private int screenGen;          // bumps on every screen change; stale callbacks check it
    private boolean resumed;
    private Runnable ticker;
    private String keyError;

    // current request
    private JSONObject req;
    private long shownAt, answeredAt, holdStart;
    private String decision;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = new Handler(Looper.getMainLooper());
        prefs = getSharedPreferences("humankey", MODE_PRIVATE);
        if (prefs.getString("deviceId", null) == null) {
            prefs.edit().putString("deviceId", "watch-" + UUID.randomUUID().toString().substring(0, 8)).commit();
        }
        try {
            keys = new KeyManager(prefs);
            if (keys.replaced()) prefs.edit().putBoolean("registered", false).commit();
        } catch (Exception e) {
            keyError = e.toString();
        }
        link = new WifiLink(this);
        link.start();
        monitor = new SensorMonitor((SensorManager) getSystemService(SENSOR_SERVICE));
        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.BLACK);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        boolean round = Build.VERSION.SDK_INT >= 23 && getResources().getConfiguration().isScreenRound();
        if (round) {
            // keep content inside the circle; the large bottom padding lets the last button scroll to the middle
            content.setPadding(Math.round(w * 0.146f), Math.round(h * 0.12f), Math.round(w * 0.146f), Math.round(h * 0.3f));
        } else {
            content.setPadding(dp(8), dp(6), dp(8), dp(24));
        }
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(content);
        setContentView(scroll);

        if (!hasBodySensors()) requestPermissions(heartPermissions(), REQ_PERM);
        showHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (state == State.IDLE) schedulePoll(0);
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        monitor.stop();
        link.stop();
        ui.removeCallbacksAndMessages(null);
        net.shutdownNow();
        super.onDestroy();
    }

    /** Turning the crown scrolls the screen. */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            float factor = Build.VERSION.SDK_INT >= 26
                    ? ViewConfiguration.get(this).getScaledVerticalScrollFactor() : dp(48);
            scroll.smoothScrollBy(0, Math.round(-ev.getAxisValue(MotionEvent.AXIS_SCROLL) * factor));
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public void onBackPressed() {
        switch (state) {
            case SETTINGS:
            case DIAGNOSTICS:
            case RESULT:
                showHome();
                break;
            case SETUP:
            case IDLE:
                super.onBackPressed();
                break;
            default:
                // Ignore during an approval so it can't be skipped by accident; use Decline instead.
                break;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        showHome();
    }

    // ------------------------------------------------------------------ helpers

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private String deviceId() {
        return prefs.getString("deviceId", "");
    }

    private String backendUrl() {
        return prefs.getString("backendUrl", BuildConfig.BACKEND_URL);
    }

    private boolean registered() {
        return prefs.getBoolean("registered", false);
    }

    private float restingBpm() {
        return prefs.getFloat("restingBpm", -1);
    }

    /** Heart-rate permission(s) to ask for: Android 16 (Wear OS 6) replaced BODY_SENSORS with READ_HEART_RATE. */
    private static String[] heartPermissions() {
        return Build.VERSION.SDK_INT >= 36
                ? new String[]{READ_HEART_RATE, Manifest.permission.BODY_SENSORS}
                : new String[]{Manifest.permission.BODY_SENSORS};
    }

    private boolean hasBodySensors() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : heartPermissions()) {
            if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) return true;
        }
        return false;
    }

    private void screen(State s) {
        state = s;
        screenGen++;
        if (ticker != null) ui.removeCallbacks(ticker);
        ticker = null;
        content.removeAllViews();
        scroll.scrollTo(0, 0);
    }

    /** Runs r now and then every periodMs until the screen changes. */
    private void tick(long periodMs, Runnable r) {
        final int gen = screenGen;
        ticker = new Runnable() {
            @Override
            public void run() {
                if (gen != screenGen) return;
                r.run();
                if (gen == screenGen) ui.postDelayed(this, periodMs);
            }
        };
        ui.post(ticker);
    }

    private TextView text(CharSequence s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setPadding(0, dp(2), 0, dp(2));
        content.addView(t, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private TextView title(String s) {
        TextView t = text(s, 15, Color.WHITE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String label, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTextColor(Color.WHITE);
        b.setBackground(pill(color != 0 ? color : Color.rgb(48, 50, 56)));
        b.setMinHeight(dp(40));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        content.addView(b, lp);
        return b;
    }

    private GradientDrawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(26));
        return d;
    }

    private void vibrate(long[] timings) {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(timings, -1));
        else vibrator.vibrate(timings, -1);
    }

    private static String money(double amount, String currency) {
        NumberFormat f = NumberFormat.getNumberInstance(Locale.GERMANY);
        f.setMinimumFractionDigits(2);
        f.setMaximumFractionDigits(2);
        String symbol = currency;
        try {
            symbol = Currency.getInstance(currency).getSymbol(Locale.GERMANY);
        } catch (Exception ignored) {
        }
        return f.format(amount) + " " + symbol;
    }

    // ------------------------------------------------------------------ home / setup

    private void showHome() {
        monitor.stop();
        if (registered()) showIdle();
        else showSetup();
    }

    private void showSetup() {
        screen(State.SETUP);
        title("Human Key");
        if (keyError != null) {
            text("Signing key error:\n" + keyError, 11, Color.RED);
            return;
        }
        if (!hasBodySensors()) {
            text("Allow body sensors to measure your pulse.", 12, Color.YELLOW);
            button("Allow", 0, v -> requestPermissions(heartPermissions(), REQ_PERM));
        }
        if (!monitor.hasHeartRate()) text("No heart-rate sensor found.", 12, Color.RED);
        text("This watch is not registered yet.\nBank: " + backendUrl(), 11, Color.LTGRAY);
        button("Register this watch", Color.rgb(0, 90, 160), v -> showRegister());
        button("Settings", 0, v -> showSettings());
    }

    /** Registration: measure the resting pulse, then send the public key and baseline to the bank. */
    private void showRegister() {
        screen(State.REGISTER);
        title("Registering");
        TextView status = text("Wear the watch and sit still.", 13, Color.WHITE);
        TextView detail = text("", 11, Color.LTGRAY);
        monitor.start();
        final long start = SystemClock.elapsedRealtime();
        final long[] lockedAt = {0};
        tick(500, () -> {
            long now = SystemClock.elapsedRealtime();
            if (!monitor.pulseLocked()) {
                long waited = (now - start) / 1000;
                status.setText("Looking for your pulse... " + waited + " s");
                detail.setText("This can take up to 20 s.");
                if (now - start > PULSE_TIMEOUT_MS) {
                    monitor.stop();
                    registerFailed("No pulse found. Is the watch snug on your wrist?");
                }
                return;
            }
            if (lockedAt[0] == 0) lockedAt[0] = now;
            long left = (REGISTER_MEASURE_MS - (now - lockedAt[0])) / 1000;
            status.setText("Measuring resting pulse... " + Math.max(0, left) + " s");
            detail.setText(String.format(Locale.US, "%.0f bpm", monitor.lastBpm()));
            if (monitor.contactLost()) {
                monitor.stop();
                registerFailed("Contact lost. Keep the watch on and try again.");
                return;
            }
            if (now - lockedAt[0] >= REGISTER_MEASURE_MS) {
                float resting = monitor.medianBpm(REGISTER_MEASURE_MS);
                monitor.stop();
                sendRegistration(resting);
            }
        });
    }

    private void sendRegistration(float resting) {
        screen(State.REGISTER);
        title("Registering");
        text(String.format(Locale.US, "Resting pulse: %.0f bpm\nSending to the bank...", resting), 13, Color.WHITE);
        final int gen = screenGen;
        net.execute(() -> {
            String error = null;
            boolean ecg = false;
            try {
                JSONObject body = new JSONObject()
                        .put("deviceId", deviceId())
                        .put("publicKey", keys.publicKey())
                        .put("restingBpm", resting)
                        .put("model", Build.MANUFACTURER + " " + Build.MODEL)
                        .put("keyStorage", keys.storage());
                ecg = new Api(backendUrl()).post("/api/devices/register", body).optBoolean("ecg");
            } catch (Exception e) {
                error = e.getMessage();
            }
            String err = error;
            boolean bankWantsEcg = ecg;
            ui.post(() -> {
                if (gen != screenGen) return;
                if (err != null) {
                    registerFailed("Couldn't reach the bank:\n" + err);
                } else {
                    prefs.edit().putBoolean("registered", true).putFloat("restingBpm", resting).commit();
                    if (bankWantsEcg) showEcgEnroll();
                    else showIdle();
                }
            });
        });
    }

    private void registerFailed(String why) {
        screen(State.SETUP);
        title("Registration failed");
        text(why, 12, Color.YELLOW);
        button("Try again", Color.rgb(0, 90, 160), v -> showRegister());
        button("Settings", 0, v -> showSettings());
    }

    // ------------------------------------------------------------------ idle: poll the bank

    private TextView idleStatus;

    private void showIdle() {
        screen(State.IDLE);
        monitor.stop();
        title("Human Key");
        text("Ready", 20, Color.rgb(80, 200, 120));
        text("Waiting for payment requests", 11, Color.LTGRAY);
        idleStatus = text("", 10, Color.GRAY);
        text(String.format(Locale.US, "%s - resting %.0f bpm", deviceId(), restingBpm()), 9, Color.DKGRAY);
        button("Settings", 0, v -> showSettings());
        schedulePoll(0);
    }

    private void schedulePoll(long delayMs) {
        final int gen = screenGen;
        ui.postDelayed(() -> {
            if (gen != screenGen || state != State.IDLE || !resumed) return;
            net.execute(() -> {
                JSONObject request = null;
                String error = null;
                try {
                    JSONObject r = new Api(backendUrl()).get("/api/devices/" + deviceId() + "/pending");
                    request = r.optJSONObject("request");
                } catch (Exception e) {
                    error = e.getMessage();
                }
                JSONObject found = request;
                String err = error;
                ui.post(() -> {
                    if (gen != screenGen || state != State.IDLE) return;
                    if (found != null) {
                        showRequest(found);
                        return;
                    }
                    if (idleStatus != null) {
                        String via = link.onWifi() ? "Wi-Fi" : "via phone";
                        idleStatus.setText(err == null ? "Connected to the bank (" + via + ")"
                                : "Bank unreachable: " + err + (link.onWifi() ? "" : "\nWatch isn't on Wi-Fi"));
                        idleStatus.setTextColor(err == null ? Color.GRAY : Color.rgb(230, 160, 40));
                    }
                    schedulePoll(POLL_MS);
                });
            });
        }, delayMs);
    }

    // ------------------------------------------------------------------ approval flow

    private void showRequest(JSONObject r) {
        req = r;
        shownAt = SystemClock.elapsedRealtime();
        answeredAt = 0;
        monitor.start();   // the pulse needs ~20 s, so start it now while the user reads
        vibrate(new long[]{0, 500});

        screen(State.REQUEST);
        text("Payment request", 12, Color.LTGRAY);
        text("from " + r.optString("agent", "AI agent"), 10, Color.GRAY);
        TextView amount = text(money(r.optDouble("amount"), r.optString("currency", "EUR")), 22, Color.WHITE);
        amount.setTypeface(Typeface.DEFAULT_BOLD);
        text("to " + r.optString("payee"), 14, Color.WHITE);
        String note = r.optString("note", "");
        if (!note.isEmpty()) text(note, 10, Color.LTGRAY);
        button("Approve", Color.rgb(30, 130, 60), v -> {
            answeredAt = SystemClock.elapsedRealtime();
            decision = "approve";
            showHold();
        });
        button("Decline", Color.rgb(150, 40, 40), v -> {
            decision = "decline";
            sendResponse();
        });
        watchTimeout();
    }

    /** Gives up on a request that isn't approved or declined in time (on any screen before the final check). */
    private void watchTimeout() {
        final JSONObject forRequest = req;
        ui.postDelayed(() -> {
            boolean stillWaiting = state == State.REQUEST;
            if (req == forRequest && stillWaiting) {
                monitor.stop();
                showResult("expired", "No answer in time.");
            }
        }, REQUEST_TIMEOUT_MS + 500);
    }

    /** Waits for the pulse if needed, then requires 5 s of continued wearing before signing. */
    private void showHold() {
        screen(State.HOLD);
        title("Keep wearing the watch");
        TextView status = text("", 14, Color.WHITE);
        TextView detail = text("", 11, Color.LTGRAY);
        holdStart = 0;
        tick(250, () -> {
            long now = SystemClock.elapsedRealtime();
            if (!monitor.pulseLocked()) {
                long left = (PULSE_TIMEOUT_MS - (now - shownAt)) / 1000;
                status.setText("Measuring your pulse...");
                detail.setText("up to " + Math.max(0, left) + " s");
                if (now - shownAt > PULSE_TIMEOUT_MS) sendResponse();   // sent as "no pulse"; the bank rejects
                return;
            }
            if (holdStart == 0) holdStart = now;
            long left = (HOLD_MS - (now - holdStart) + 999) / 1000;
            status.setText("Checking... " + Math.max(0, left) + " s");
            detail.setText(String.format(Locale.US, "pulse %.0f bpm", monitor.lastBpm()));
            if (now - holdStart >= HOLD_MS) sendResponse();
        });
    }

    /** Signs the exact transaction, the bank's challenge and the measurements, and sends them. */
    private void sendResponse() {
        final String payload;
        final String signature;
        try {
            JSONObject checks = new JSONObject()
                    .put("pulseLocked", monitor.pulseLocked())
                    .put("pulseBpm", round1(monitor.medianBpm(HOLD_MS)))
                    .put("restingBpm", round1(restingBpm()))
                    .put("contactLost", monitor.contactLost())
                    .put("motionScore", round4(monitor.motionScore(HOLD_MS)))
                    .put("secondsToDecide", answeredAt == 0 ? -1 : round1((answeredAt - shownAt) / 1000.0));
            JSONObject p = new JSONObject()
                    .put("requestId", req.getString("id"))
                    .put("challenge", req.getString("challenge"))
                    .put("amount", req.get("amount"))
                    .put("currency", req.optString("currency", "EUR"))
                    .put("payee", req.optString("payee"))
                    .put("deviceId", deviceId())
                    .put("decision", decision)
                    .put("signedAt", System.currentTimeMillis())
                    .put("checks", checks);
            payload = p.toString();
            signature = keys.sign(payload);
        } catch (Exception e) {
            monitor.stop();
            showResult("error", "Signing failed: " + e.getMessage());
            return;
        }
        monitor.stop();

        screen(State.SENDING);
        title("Sending to the bank...");
        final int gen = screenGen;
        final String requestId = req.optString("id");
        net.execute(() -> {
            String outcome, reason;
            try {
                JSONObject body = new JSONObject()
                        .put("deviceId", deviceId())
                        .put("payload", payload)
                        .put("signature", signature);
                JSONObject r = new Api(backendUrl()).post("/api/requests/" + requestId + "/response", body);
                outcome = r.optString("outcome", "error");
                reason = r.optString("reason", "");
            } catch (Exception e) {
                outcome = "error";
                reason = "Couldn't reach the bank: " + e.getMessage();
            }
            String o = outcome, why = reason;
            ui.post(() -> {
                if (gen != screenGen) return;
                if ("awaiting_ecg".equals(o)) showEcgConfirm(requestId);
                else showResult(o, why);
            });
        });
    }

    // ------------------------------------------------------------------ ECG (Pixel Watch ECG app)

    /**
     * The ECG app on the watch, found by its launcher label ("ECG"/"EKG"). Third-party apps can't record
     * an ECG themselves: the user records it in that app, it syncs to Google Health, and the bank fetches it.
     */
    private Intent ecgAppIntent() {
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager pm = getPackageManager();
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            CharSequence label = ri.loadLabel(pm);
            String l = label == null ? "" : label.toString().toUpperCase(Locale.ROOT);
            if (l.contains("ECG") || l.contains("EKG")) {
                return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
        }
        return null;
    }

    private void ecgAppButton() {
        Intent ecg = ecgAppIntent();
        if (ecg == null) {
            text("Open the ECG app from the app list.", 11, Color.rgb(230, 160, 40));
            return;
        }
        button("Open ECG app", Color.rgb(0, 90, 160), v -> {
            try {
                startActivity(ecg);
            } catch (Exception e) {
                text("Couldn't open it: " + e.getMessage(), 10, Color.rgb(230, 160, 40));
            }
        });
    }

    /** After registration: the owner records a first ECG, which the bank keeps as the reference. */
    private void showEcgEnroll() {
        screen(State.ECG_ENROLL);
        title("Record your first ECG");
        text("Hold your finger on the crown for 30 s in the ECG app, arm still. The bank compares later ECGs "
                + "with these (up to 3 make it more reliable).", 11, Color.LTGRAY);
        ecgAppButton();
        button("Done, I recorded it", Color.rgb(30, 130, 60), v -> sendEcgEnroll());
        button("Skip", 0, v -> showIdle());
    }

    private void sendEcgEnroll() {
        screen(State.SENDING);
        title("Fetching your ECG...");
        text("Waiting for it to sync (up to 45 s).", 11, Color.LTGRAY);
        final int gen = screenGen;
        net.execute(() -> {
            String error = null;
            JSONObject res = null;
            try {
                res = new Api(backendUrl()).postSlow("/api/devices/" + deviceId() + "/ecg-enroll", new JSONObject(), 60_000);
            } catch (Exception e) {
                error = e.getMessage();
            }
            String err = error;
            int count = res == null ? 0 : res.optInt("count"), max = res == null ? 3 : res.optInt("max", 3);
            ui.post(() -> {
                if (gen != screenGen) return;
                screen(State.ECG_ENROLL);
                if (err == null) {
                    TextView t = text("ECG " + count + " of " + max + " saved", 18, Color.rgb(80, 200, 120));
                    t.setTypeface(Typeface.DEFAULT_BOLD);
                    text("Large payments will ask for an ECG.", 11, Color.LTGRAY);
                    if (count < max) button("Record another", Color.rgb(0, 90, 160), v -> showEcgEnroll());
                    button("Done", 0, v -> showIdle());
                } else {
                    title("ECG not saved");
                    text(err, 11, Color.YELLOW);
                    button("Try again", Color.rgb(0, 90, 160), v -> showEcgEnroll());
                    button("Skip", 0, v -> showIdle());
                }
            });
        });
    }

    /** The bank wants an ECG for this payment: the user records one, the bank matches it and decides. */
    private void showEcgConfirm(String requestId) {
        screen(State.ECG);
        vibrate(new long[]{0, 120, 120, 120});
        title("One more step: ECG");
        text("Large payment. Open the ECG app and hold your finger on the crown for 30 s.", 11, Color.LTGRAY);
        ecgAppButton();
        TextView status = text("Waiting for your ECG...", 11, Color.GRAY);
        final long start = SystemClock.elapsedRealtime();
        final boolean[] busy = {false};
        tick(2000, () -> {
            if (SystemClock.elapsedRealtime() - start > ECG_WAIT_MS) {
                showResult("expired", "No ECG in time.");
                return;
            }
            if (busy[0]) return;
            busy[0] = true;
            final int gen = screenGen;
            net.execute(() -> {
                JSONObject r = null;
                try {
                    r = new Api(backendUrl()).get("/api/requests/" + requestId);
                } catch (Exception ignored) {
                    // keep waiting; a short network hiccup shouldn't end the flow
                }
                JSONObject res = r;
                ui.post(() -> {
                    busy[0] = false;
                    if (gen != screenGen || res == null) return;
                    String st = res.optString("status");
                    if ("awaiting_ecg".equals(st)) {
                        String note = res.optString("ecgNote", "");
                        status.setText(note.isEmpty() ? "Waiting for your ECG..." : note);
                    } else {
                        showResult(st, res.optString("reason"));
                    }
                });
            });
        });
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private void showResult(String outcome, String reason) {
        screen(State.RESULT);
        int color;
        String label;
        switch (outcome) {
            case "approved": color = Color.rgb(80, 200, 120); label = "Approved"; break;
            case "delayed": color = Color.rgb(240, 180, 40); label = "Delayed 24 h"; break;
            case "rejected": color = Color.rgb(230, 70, 70); label = "Rejected"; break;
            case "declined": color = Color.LTGRAY; label = "Declined"; break;
            case "expired": color = Color.GRAY; label = "Expired"; break;
            default: color = Color.rgb(230, 70, 70); label = "Error"; break;
        }
        TextView t = text(label, 22, color);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        if (reason != null && !reason.isEmpty()) text(reason, 12, Color.WHITE);
        button("OK", 0, v -> showHome());
        vibrate(new long[]{0, 150});
        final int gen = screenGen;
        ui.postDelayed(() -> {
            if (gen == screenGen) showHome();
        }, 10_000);
    }

    // ------------------------------------------------------------------ settings / diagnostics

    private void showSettings() {
        screen(State.SETTINGS);
        title("Settings");
        text("Bank address", 11, Color.LTGRAY);
        EditText url = new EditText(this);
        url.setText(backendUrl());
        url.setTextColor(Color.WHITE);
        url.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setSingleLine(true);
        content.addView(url);
        button("Save address", Color.rgb(0, 90, 160), v -> {
            prefs.edit().putString("backendUrl", url.getText().toString().trim()).commit();
            showHome();
        });
        button("Sensor check", 0, v -> showDiagnostics());
        if (registered()) button("Record reference ECG", 0, v -> showEcgEnroll());
        button("Register again", 0, v -> showRegister());
        button("New key (forget this watch)", Color.rgb(120, 40, 40), v -> {
            try {
                keys.reset();
                prefs.edit().putBoolean("registered", false).remove("restingBpm").commit();
            } catch (Exception e) {
                keyError = e.toString();
            }
            showHome();
        });
        button("Back", 0, v -> showHome());
        text("Key: " + (keys == null ? "none" : keys.storage()), 10, Color.GRAY);
        if (keys != null && keys.keystoreError() != null) text(keys.keystoreError(), 8, Color.DKGRAY);
        text(deviceId() + "\nversion " + BuildConfig.VERSION_NAME, 9, Color.DKGRAY);
    }

    /** Live pulse and motion, to calibrate the wrist-vs-table threshold in the bank's policy. */
    private void showDiagnostics() {
        screen(State.DIAGNOSTICS);
        title("Sensor check");
        TextView v = text("", 13, Color.WHITE);
        text("Note the motion value on your wrist and on a table, "
                + "then set the threshold in the bank stub between them.", 10, Color.GRAY);
        button("Back", 0, b -> showHome());
        monitor.start();
        final long start = SystemClock.elapsedRealtime();
        tick(500, () -> v.setText(String.format(Locale.US,
                "time %ds\npulse %.0f bpm (%s)\naccuracy %s, %.1fs ago\ncontact lost: %s\noff-body sensor: %s\nmotion (3 s): %.4f\nnetwork: %s",
                (SystemClock.elapsedRealtime() - start) / 1000,
                monitor.lastBpm(), monitor.pulseLocked() ? "found" : "searching",
                monitor.lastAccuracy() == Integer.MIN_VALUE ? "-" : String.valueOf(monitor.lastAccuracy()), monitor.lastBpmAgeS(), monitor.contactLost() ? "yes" : "no",
                monitor.hasOffBodySensor() ? "yes" : "no",
                monitor.motionScore(3000), link.onWifi() ? "Wi-Fi" : "via phone")));
    }
}
