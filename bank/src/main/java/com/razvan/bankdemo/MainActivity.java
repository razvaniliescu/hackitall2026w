package com.razvan.bankdemo;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Demo banking app for the Human Key pitch.
 *
 * Tabs: Home, Payments, Assistant (the AI agent), More (profile + demo settings).
 * Every payment, whether typed by the user or prepared by the assistant, goes through the
 * verification flow: fingerprint on the phone -> request to the bank -> confirmation on the
 * Human Key watch -> the bank's decision. New checks (sonar gesture, ECG, ...) are added as
 * extra Steps in startVerification().
 *
 * Demo settings can simulate phone malware (the phone shows one payment, the bank gets another)
 * and a replayed watch approval.
 */
public class MainActivity extends Activity {

    private static final String AGENT_NAME = "Ana's assistant";
    private static final long WATCH_TIMEOUT_MS = 150_000;

    private Store store;
    private Handler ui;
    private final ExecutorService net = Executors.newSingleThreadExecutor();

    private FrameLayout body;
    private LinearLayout nav;
    private final TextView[] navItems = new TextView[4];
    private String tab = "home";
    private int gen;                    // bumps on every screen change; async callbacks check it
    private Runnable onBack;            // set by flow screens
    private boolean loggedIn;

    private final List<String[]> chat = new ArrayList<>();   // {"me"|"agent", text}

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new Store(this);
        ui = new Handler(Looper.getMainLooper());

        LinearLayout root = Ui.vbox(this);
        root.setBackgroundColor(Ui.BG);
        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        nav = buildNav();
        root.addView(nav);
        setContentView(root);

        chat.add(new String[]{"agent", "Hi Ana, I'm your banking assistant. I can pay your bills and send money "
                + "for you. You stay in control: larger payments are approved on your watch."});
        showLogin();
    }

    @Override
    public void onBackPressed() {
        if (onBack != null) {
            onBack.run();
        } else if (loggedIn && !"home".equals(tab)) {
            showTab("home");
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        net.shutdownNow();
        super.onDestroy();
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    // ------------------------------------------------------------------ page scaffolding

    /** Clears the screen and returns the scrollable column to fill. */
    private LinearLayout page(boolean withNav, int background) {
        gen++;
        onBack = null;
        nav.setVisibility(withNav ? View.VISIBLE : View.GONE);
        body.removeAllViews();
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(background);
        LinearLayout col = Ui.vbox(this);
        col.setPadding(dp(16), 0, dp(16), dp(28));
        sv.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(sv);
        return col;
    }

    /** Toolbar with a back arrow for screens outside the tabs. */
    private void toolbar(LinearLayout col, String title, Runnable back) {
        LinearLayout bar = Ui.hbox(this);
        bar.setPadding(0, dp(12), 0, dp(8));
        TextView arrow = Ui.text(this, "←", 24, Ui.TEXT, false);
        arrow.setPadding(dp(4), 0, dp(16), dp(4));
        arrow.setOnClickListener(v -> back.run());
        bar.addView(arrow);
        bar.addView(Ui.text(this, title, 20, Ui.TEXT, true));
        col.addView(bar);
        onBack = back;
    }

    private LinearLayout buildNav() {
        LinearLayout n = Ui.hbox(this);
        n.setBackgroundColor(Color.WHITE);
        n.setElevation(dp(8));
        n.setPadding(0, dp(6), 0, dp(6));
        String[][] items = {{"home", "⌂", "Home"}, {"payments", "⇄", "Payments"},
                {"assistant", "✦", "Assistant"}, {"more", "≡", "More"}};
        for (int i = 0; i < items.length; i++) {
            String key = items[i][0];
            TextView t = Ui.text(this, items[i][1] + "\n" + items[i][2], 12, Ui.MUTED, true);
            t.setGravity(Gravity.CENTER);
            t.setLineSpacing(dp(1), 1f);
            t.setPadding(0, dp(4), 0, dp(4));
            t.setOnClickListener(v -> showTab(key));
            n.addView(t, Ui.weight(1));
            navItems[i] = t;
        }
        n.setVisibility(View.GONE);
        return n;
    }

    private void showTab(String key) {
        tab = key;
        String[] keys = {"home", "payments", "assistant", "more"};
        for (int i = 0; i < keys.length; i++) {
            navItems[i].setTextColor(keys[i].equals(key) ? Ui.PRIMARY : Ui.MUTED);
        }
        switch (key) {
            case "payments": showPayments(null); break;
            case "assistant": showAssistant(); break;
            case "more": showMore(); break;
            default: showHome(); break;
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ biometrics

    /** Fingerprint, face or the phone's screen lock, checked by Android's secure hardware. */
    private void biometric(String title, String subtitle, Runnable ok, Consumer<String> fail) {
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(this).setTitle(title).setSubtitle(subtitle);
        if (Build.VERSION.SDK_INT >= 30) {
            b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else if (Build.VERSION.SDK_INT >= 29) {
            b.setDeviceCredentialAllowed(true);
        } else {
            b.setNegativeButton("Cancel", getMainExecutor(), (d, w) -> fail.accept("Cancelled"));
        }
        try {
            b.build().authenticate(new CancellationSignal(), getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            ok.run();
                        }

                        @Override
                        public void onAuthenticationError(int code, CharSequence msg) {
                            fail.accept(String.valueOf(msg));
                        }
                    });
        } catch (Exception e) {
            fail.accept("Biometrics unavailable: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ login

    private final StringBuilder pin = new StringBuilder();

    private void showLogin() {
        loggedIn = false;
        LinearLayout col = page(false, Ui.PRIMARY_DARK);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        pin.setLength(0);

        TextView logo = Ui.text(this, "D", 30, Ui.PRIMARY, true);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(Ui.rounded(Color.WHITE, dp(14)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(60), dp(60));
        lp.topMargin = dp(56);
        col.addView(logo, lp);
        TextView brand = Ui.text(this, "Demo Bank", 15, 0xCCFFFFFF, true);
        brand.setPadding(0, dp(10), 0, 0);
        col.addView(brand, centered());

        TextView hello = Ui.text(this, "Welcome back, Ana", 24, Color.WHITE, true);
        hello.setPadding(0, dp(36), 0, dp(6));
        col.addView(hello, centered());
        col.addView(Ui.text(this, "Enter your PIN", 15, 0xCCFFFFFF, false), centered());

        LinearLayout dots = Ui.hbox(this);
        dots.setPadding(0, dp(22), 0, dp(8));
        TextView[] dotViews = new TextView[4];
        for (int i = 0; i < 4; i++) {
            TextView d = Ui.circle(this, "", 0x55FFFFFF, Color.WHITE, 14, 1);
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(14), dp(14));
            dl.setMargins(dp(9), 0, dp(9), 0);
            dots.addView(d, dl);
            dotViews[i] = d;
        }
        col.addView(dots, centered());
        TextView error = Ui.text(this, " ", 13, 0xFFFFB4AB, false);
        error.setGravity(Gravity.CENTER);
        col.addView(error, centered());

        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫"};
        LinearLayout pad = Ui.vbox(this);
        pad.setPadding(dp(24), dp(16), dp(24), 0);
        for (int r = 0; r < 4; r++) {
            LinearLayout row = Ui.hbox(this);
            for (int c = 0; c < 3; c++) {
                String k = keys[r * 3 + c];
                TextView key = Ui.text(this, k, 26, Color.WHITE, false);
                key.setGravity(Gravity.CENTER);
                key.setPadding(0, dp(14), 0, dp(14));
                key.setOnClickListener(v -> {
                    if (k.isEmpty()) {
                        return;
                    } else if (k.equals("⌫")) {
                        if (pin.length() > 0) pin.setLength(pin.length() - 1);
                    } else if (pin.length() < 4) {
                        pin.append(k);
                    }
                    for (int i = 0; i < 4; i++) {
                        ((GradientDrawable) dotViews[i].getBackground()).setColor(i < pin.length() ? Color.WHITE : 0x55FFFFFF);
                    }
                    if (pin.length() == 4) {
                        if (pin.toString().equals(Store.DEMO_PIN)) {
                            onLoggedIn();
                        } else {
                            error.setText("Incorrect PIN. Please try again.");
                            pin.setLength(0);
                            ui.postDelayed(() -> {
                                for (TextView d : dotViews) ((GradientDrawable) d.getBackground()).setColor(0x55FFFFFF);
                            }, 300);
                        }
                    }
                });
                row.addView(key, Ui.weight(1));
            }
            pad.addView(row, Ui.matchWrap());
        }
        col.addView(pad, Ui.matchWrap());
        TextView hint = Ui.text(this, "Log in with fingerprint", 15, Color.WHITE, true);
        hint.setBackground(Ui.outlined(0x00000000, 0x88FFFFFF, dp(1), dp(22)));
        hint.setPadding(dp(22), dp(11), dp(22), dp(11));
        hint.setOnClickListener(v -> loginWithBiometrics(error, false));
        LinearLayout.LayoutParams hl = centered();
        hl.topMargin = dp(20);
        col.addView(hint, hl);

        ui.postDelayed(() -> {
            if (!loggedIn) loginWithBiometrics(error, true);
        }, 400);
    }

    private static LinearLayout.LayoutParams centered() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        return lp;
    }

    /** silent: the automatic attempt when the login screen opens shows nothing if it can't run. */
    private void loginWithBiometrics(TextView error, boolean silent) {
        biometric("Log in to Demo Bank", "Use your fingerprint or screen lock", this::onLoggedIn,
                msg -> {
                    if (!silent) error.setText("Fingerprint isn't available. Please use your PIN.");
                });
    }

    private void onLoggedIn() {
        if (loggedIn) return;
        loggedIn = true;
        showTab("home");
    }

    // ------------------------------------------------------------------ home

    private boolean balanceHidden;

    private void showHome() {
        LinearLayout col = page(true, Ui.BG);
        col.setPadding(0, 0, 0, dp(28));

        // Header: greeting, account and balance
        LinearLayout header = Ui.vbox(this);
        header.setBackground(Ui.gradient(Ui.PRIMARY_DARK, Ui.PRIMARY));
        header.setPadding(dp(20), dp(20), dp(20), dp(60));
        LinearLayout top = Ui.hbox(this);
        top.addView(Ui.circle(this, "AP", 0x33FFFFFF, Color.WHITE, 42, 15));
        LinearLayout names = Ui.vbox(this);
        names.setPadding(dp(12), 0, 0, 0);
        names.addView(Ui.text(this, greeting(), 13, 0xCCFFFFFF, false));
        names.addView(Ui.text(this, Store.HOLDER, 18, Color.WHITE, true));
        top.addView(names, Ui.weight(1));
        TextView logout = Ui.text(this, "Log out", 13, Color.WHITE, true);
        logout.setBackground(Ui.outlined(0x00000000, 0x66FFFFFF, dp(1), dp(16)));
        logout.setPadding(dp(12), dp(6), dp(12), dp(6));
        logout.setOnClickListener(v -> showLogin());
        top.addView(logout);
        header.addView(top);

        LinearLayout acctRow = Ui.hbox(this);
        acctRow.setPadding(0, dp(28), 0, dp(4));
        acctRow.addView(Ui.text(this, "Current account · •••• " + Store.IBAN.substring(Store.IBAN.length() - 4),
                13, 0xCCFFFFFF, false), Ui.weight(1));
        TextView eye = Ui.text(this, balanceHidden ? "Show" : "Hide", 13, 0xCCFFFFFF, true);
        acctRow.addView(eye);
        header.addView(acctRow);
        TextView balance = Ui.text(this, balanceHidden ? "•••••• €" : Ui.money(store.balance(), "EUR"), 34, Color.WHITE, true);
        header.addView(balance);
        header.addView(Ui.text(this, "Available balance", 13, 0xAAFFFFFF, false));
        eye.setOnClickListener(v -> {
            balanceHidden = !balanceHidden;
            eye.setText(balanceHidden ? "Show" : "Hide");
            balance.setText(balanceHidden ? "•••••• €" : Ui.money(store.balance(), "EUR"));
        });
        col.addView(header);

        // Quick actions, overlapping the header
        LinearLayout actions = Ui.card(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(dp(8), dp(16), dp(8), dp(14));
        String[][] qa = {{"⇄", "Transfer"}, {"✦", "Assistant"}, {"▤", "Pay bills"}, {"▭", "Cards"}};
        Runnable[] go = {() -> showTab("payments"), () -> showTab("assistant"),
                () -> showPayments(Store.PAYEES[1]), () -> toast("Cards aren't part of this demo")};
        for (int i = 0; i < qa.length; i++) {
            LinearLayout item = Ui.vbox(this);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.addView(Ui.circle(this, qa[i][0], Ui.PRIMARY_SOFT, Ui.PRIMARY, 48, 19));
            TextView l = Ui.text(this, qa[i][1], 12, Ui.TEXT, true);
            l.setGravity(Gravity.CENTER);
            l.setPadding(0, dp(6), 0, 0);
            item.addView(l);
            Runnable r = go[i];
            item.setOnClickListener(v -> r.run());
            actions.addView(item, Ui.weight(1));
        }
        col.addView(actions, Ui.margins(this, 16, -40, 16, 0));

        LinearLayout content = Ui.vbox(this);
        content.setPadding(dp(16), 0, dp(16), 0);

        // This month: money in / out from the listed transactions
        List<Store.Tx> txs = store.transactions();
        double in = 0, out = 0;
        for (Store.Tx t : txs) {
            if (t.amount > 0) in += t.amount;
            else out -= t.amount;
        }
        content.addView(Ui.sectionTitle(this, "This month"));
        LinearLayout month = Ui.card(this);
        LinearLayout sums = Ui.hbox(this);
        sums.addView(summaryCell("Money in", Ui.money(in, "EUR"), Ui.GREEN), Ui.weight(1));
        sums.addView(summaryCell("Money out", Ui.money(out, "EUR"), Ui.TEXT), Ui.weight(1));
        month.addView(sums);
        LinearLayout bar = Ui.hbox(this);
        bar.setBackground(Ui.rounded(Ui.BG, dp(4)));
        View spent = new View(this);
        spent.setBackground(Ui.rounded(Ui.PRIMARY, dp(4)));
        float share = in > 0 ? (float) Math.min(1.0, out / in) : 1f;
        bar.addView(spent, new LinearLayout.LayoutParams(0, dp(8), share));
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, dp(8), 1f - share));
        month.addView(bar, Ui.margins(this, 0, 14, 0, 4));
        month.addView(Ui.text(this, out > in ? "You've spent more than came in this month"
                : String.format(Locale.US, "You've spent %.0f%% of what came in", share * 100), 12, Ui.MUTED, false));
        content.addView(month);

        content.addView(Ui.sectionTitle(this, "Security"));
        content.addView(humanKeyCard());

        content.addView(Ui.sectionTitle(this, "Recent transactions"));
        LinearLayout txCard = Ui.card(this);
        txCard.setPadding(dp(16), dp(4), dp(16), dp(4));
        for (int i = 0; i < txs.size() && i < 8; i++) {
            if (i > 0) txCard.addView(Ui.divider(this));
            txCard.addView(txRow(txs.get(i)));
        }
        content.addView(txCard);
        col.addView(content);
    }

    private View summaryCell(String label, String value, int color) {
        LinearLayout c = Ui.vbox(this);
        c.addView(Ui.text(this, label, 13, Ui.MUTED, false));
        TextView v = Ui.text(this, value, 18, color, true);
        v.setPadding(0, dp(2), 0, 0);
        c.addView(v);
        return c;
    }

    private String greeting() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h < 12 ? "Good morning" : h < 18 ? "Good afternoon" : "Good evening";
    }

    private View txRow(Store.Tx t) {
        LinearLayout row = Ui.hbox(this);
        row.setPadding(0, dp(12), 0, dp(12));
        String initial = t.title.substring(0, 1).toUpperCase(Locale.ROOT);
        row.addView(Ui.circle(this, initial, t.amount > 0 ? Ui.GREEN_SOFT : Ui.PRIMARY_SOFT,
                t.amount > 0 ? Ui.GREEN : Ui.PRIMARY, 40, 15));
        LinearLayout mid = Ui.vbox(this);
        mid.setPadding(dp(12), 0, dp(8), 0);
        mid.addView(Ui.text(this, t.title, 15, Ui.TEXT, true));
        mid.addView(Ui.text(this, t.subtitle, 12, Ui.MUTED, false));
        row.addView(mid, Ui.weight(1));
        int color = t.amount == 0 ? Ui.AMBER : t.amount > 0 ? Ui.GREEN : Ui.TEXT;
        String amount = t.amount == 0 ? "On hold" : Ui.signedMoney(t.amount, "EUR");
        row.addView(Ui.text(this, amount, 15, color, true));
        return row;
    }

    /** Card showing whether the Human Key watch is set up. Tapping it opens the Human Key settings. */
    private View humanKeyCard() {
        LinearLayout card = Ui.card(this);
        LinearLayout row = Ui.hbox(this);
        row.addView(Ui.circle(this, "◷", Ui.PRIMARY_SOFT, Ui.PRIMARY, 44, 24));
        LinearLayout mid = Ui.vbox(this);
        mid.setPadding(dp(12), 0, 0, 0);
        mid.addView(Ui.text(this, "Human Key", 15, Ui.TEXT, true));
        TextView status = Ui.text(this, "Checking…", 13, Ui.MUTED, false);
        mid.addView(status);
        TextView extra = Ui.text(this, "", 12, Ui.MUTED, false);
        extra.setVisibility(View.GONE);
        mid.addView(extra);
        row.addView(mid, Ui.weight(1));
        row.addView(Ui.text(this, "›", 22, Ui.MUTED, false));
        card.addView(row);
        card.setOnClickListener(v -> showTab("more"));
        final int g = gen;
        net.execute(() -> {
            String s, x = "";
            int color;
            try {
                JSONObject state = new BankApi(store.backendUrl()).state();
                JSONObject ecgInfo = state.optJSONObject("ecg");
                if (ecgInfo != null && ecgInfo.has("minAmount")) store.setWatchFrom(ecgInfo.getDouble("minAmount"));
                JSONArray devices = state.getJSONArray("devices");
                if (devices.length() == 0) {
                    s = "Set up your watch to approve payments";
                    color = Ui.AMBER;
                } else {
                    JSONObject d = devices.getJSONObject(devices.length() - 1);
                    s = "● Active · your payments are protected";
                    color = Ui.GREEN;
                    x = d.optBoolean("ecgEnrolled") ? "Watch connected · ECG verification on" : "Watch connected";
                }
            } catch (Exception e) {
                s = "Status unavailable right now";
                color = Ui.MUTED;
            }
            String text = s, more = x;
            int c = color;
            ui.post(() -> {
                if (g != gen) return;
                status.setText(text);
                status.setTextColor(c);
                if (!more.isEmpty()) {
                    extra.setText(more);
                    extra.setVisibility(View.VISIBLE);
                }
            });
        });
        return card;
    }

    // ------------------------------------------------------------------ payments

    private void showPayments(Payment prefill) {
        LinearLayout col = page(true, Ui.BG);
        TextView title = Ui.text(this, "Payments", 26, Ui.TEXT, true);
        title.setPadding(dp(4), dp(20), 0, dp(4));
        col.addView(title);

        col.addView(Ui.sectionTitle(this, "New transfer"));
        LinearLayout form = Ui.card(this);
        form.addView(Ui.label(this, "Recipient"));
        EditText name = Ui.field(this, "Name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        form.addView(name);
        form.addView(Ui.label(this, "IBAN"));
        EditText iban = Ui.field(this, "RO00 XXXX 0000 0000 0000 0000",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        form.addView(iban);
        form.addView(Ui.label(this, "Amount (EUR)"));
        EditText amount = Ui.field(this, "0,00", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        form.addView(amount);
        form.addView(Ui.label(this, "Reference"));
        EditText ref = Ui.field(this, "What is it for?", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        form.addView(ref);
        if (prefill != null) {
            name.setText(prefill.payee);
            iban.setText(prefill.iban);
            amount.setText(String.format(Locale.US, "%.2f", prefill.amount));
            ref.setText(prefill.reference);
        }
        TextView next = Ui.primaryButton(this, "Continue", v -> {
            double a;
            try {
                a = Double.parseDouble(amount.getText().toString().replace(',', '.'));
            } catch (NumberFormatException e) {
                a = 0;
            }
            if (name.getText().toString().trim().isEmpty() || a <= 0) {
                toast("Enter a recipient and an amount");
                return;
            }
            Payment p = new Payment(name.getText().toString().trim(), iban.getText().toString().trim(), a, "EUR",
                    ref.getText().toString().trim());
            showReview(p, null);
        });
        form.addView(next, Ui.margins(this, 0, 20, 0, 0));
        col.addView(form);

        col.addView(Ui.sectionTitle(this, "Saved recipients"));
        LinearLayout list = Ui.card(this);
        list.setPadding(dp(16), dp(4), dp(16), dp(4));
        for (int i = 0; i < Store.PAYEES.length; i++) {
            Payment p = Store.PAYEES[i];
            if (i > 0) list.addView(Ui.divider(this));
            LinearLayout row = Ui.hbox(this);
            row.setPadding(0, dp(12), 0, dp(12));
            row.addView(Ui.circle(this, p.payee.substring(0, 1), Ui.PRIMARY_SOFT, Ui.PRIMARY, 40, 15));
            LinearLayout mid = Ui.vbox(this);
            mid.setPadding(dp(12), 0, 0, 0);
            mid.addView(Ui.text(this, p.payee, 15, Ui.TEXT, true));
            mid.addView(Ui.text(this, p.iban, 12, Ui.MUTED, false));
            row.addView(mid, Ui.weight(1));
            row.addView(Ui.text(this, "›", 22, Ui.MUTED, false));
            row.setOnClickListener(v -> showPayments(p));
            list.addView(row);
        }
        col.addView(list);
    }

    // ------------------------------------------------------------------ assistant (AI agent)

    private boolean agentTyping;

    private void showAssistant() {
        LinearLayout col = page(true, Ui.BG);
        LinearLayout head = Ui.hbox(this);
        head.setPadding(dp(4), dp(20), 0, dp(12));
        head.addView(Ui.circle(this, "✦", Ui.PRIMARY, Color.WHITE, 44, 18));
        LinearLayout names = Ui.vbox(this);
        names.setPadding(dp(12), 0, 0, 0);
        names.addView(Ui.text(this, "Assistant", 20, Ui.TEXT, true));
        names.addView(Ui.text(this, "● Online · prepares payments, you approve them", 13, Ui.GREEN, false));
        head.addView(names);
        col.addView(head);

        LinearLayout thread = Ui.vbox(this);
        col.addView(thread);
        for (String[] m : chat) thread.addView(bubble(m[0], m[1]));
        if (agentTyping) thread.addView(bubble("agent", "•••"));
        Payment pending = lastAgentProposal;
        if (pending != null && !agentTyping) thread.addView(proposalCard(pending));

        View spacer = new View(this);
        col.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = Ui.hbox(this);
        chips.setPadding(0, dp(12), 0, dp(8));
        String[] suggestions = {"Pay my December rent", "Pay the electricity bill", "Send Mom €50", "What's my balance?"};
        for (String s : suggestions) {
            TextView c = Ui.chip(this, s, v -> askAgent(s));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            chips.addView(c, lp);
        }
        chipsScroll.addView(chips);
        col.addView(chipsScroll);

        LinearLayout input = Ui.hbox(this);
        EditText msg = Ui.field(this, "Message your assistant…", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        msg.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.addView(msg, Ui.weight(1));
        TextView send = Ui.circle(this, "➤", Ui.PRIMARY, Color.WHITE, 46, 16);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(46), dp(46));
        sl.leftMargin = dp(8);
        Runnable submit = () -> {
            String s = msg.getText().toString().trim();
            if (!s.isEmpty()) askAgent(s);
        };
        send.setOnClickListener(v -> submit.run());
        msg.setOnEditorActionListener((v, action, ev) -> {
            if (action == EditorInfo.IME_ACTION_SEND) {
                submit.run();
                return true;
            }
            return false;
        });
        input.addView(send, sl);
        col.addView(input);

        ScrollView sv = (ScrollView) col.getParent();
        sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
    }

    private Payment lastAgentProposal;

    /** Scripted agent: maps the request to one of the saved recipients. */
    private void askAgent(String question) {
        chat.add(new String[]{"me", question});
        lastAgentProposal = null;
        String q = question.toLowerCase(Locale.ROOT);
        Payment p = null;
        String reply;
        if (q.contains("rent") || q.contains("landlord")) {
            p = Store.PAYEES[0];
            reply = "Your December rent to Mihai Ionescu is due on the 5th. I've prepared the transfer below."
                    + (p.amount >= store.watchFrom()
                    ? " Because it's a larger amount, you'll confirm it on your watch with a quick ECG." : "");
        } else if (q.contains("electric") || q.contains("power") || q.contains("bill")) {
            p = Store.PAYEES[1];
            reply = "Your City Power bill for November is " + Ui.money(p.amount, p.currency) + ". Ready when you are.";
        } else if (q.contains("mom") || q.contains("mother") || q.contains("elena")) {
            p = Store.PAYEES[2];
            reply = "Sending " + Ui.money(p.amount, p.currency) + " to Elena Popescu for groceries. Here's the transfer.";
        } else if (q.contains("balance") || q.contains("how much")) {
            reply = "You have " + Ui.money(store.balance(), "EUR") + " available in your current account.";
        } else if (q.startsWith("hi") || q.startsWith("hello") || q.startsWith("hey") || q.contains("thank")) {
            reply = q.contains("thank") ? "You're welcome! Anything else I can do?"
                    : "Hi Ana! I can pay your bills or send money to your saved recipients.";
        } else {
            reply = "I can pay your rent and bills, send money to your saved recipients, or check your balance. "
                    + "Try one of the suggestions below.";
        }
        agentTyping = true;
        showAssistant();
        Payment proposal = p;
        final int g = gen;
        ui.postDelayed(() -> {
            agentTyping = false;
            chat.add(new String[]{"agent", reply});
            lastAgentProposal = proposal;
            if (g == gen) showAssistant();
        }, 1100);
    }

    private View bubble(String who, String text) {
        boolean me = "me".equals(who);
        TextView t = Ui.text(this, text, 15, me ? Color.WHITE : Ui.TEXT, false);
        t.setLineSpacing(dp(2), 1f);
        float r = dp(18), s = dp(4);
        t.setBackground(Ui.corners(me ? Ui.PRIMARY : Color.WHITE, r, r, me ? s : r, me ? r : s));
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        t.setMaxWidth(dp(260));
        LinearLayout wrap = Ui.hbox(this);
        wrap.setGravity(me ? Gravity.END | Gravity.BOTTOM : Gravity.START | Gravity.BOTTOM);
        wrap.setPadding(0, dp(4), 0, dp(4));
        if (!me) {
            TextView av = Ui.circle(this, "✦", Ui.PRIMARY_SOFT, Ui.PRIMARY, 28, 12);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(28), dp(28));
            lp.rightMargin = dp(8);
            wrap.addView(av, lp);
        }
        wrap.addView(t);
        return wrap;
    }

    private View proposalCard(Payment p) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "✦  Transfer prepared by your assistant", 12, Ui.PRIMARY, true));
        LinearLayout who = Ui.hbox(this);
        who.setPadding(0, dp(12), 0, 0);
        who.addView(Ui.circle(this, p.payee.substring(0, 1), Ui.PRIMARY_SOFT, Ui.PRIMARY, 40, 15));
        LinearLayout mid = Ui.vbox(this);
        mid.setPadding(dp(12), 0, 0, 0);
        mid.addView(Ui.text(this, p.payee, 15, Ui.TEXT, true));
        mid.addView(Ui.text(this, p.iban, 12, Ui.MUTED, false));
        who.addView(mid, Ui.weight(1));
        who.addView(Ui.text(this, Ui.money(p.amount, p.currency), 18, Ui.TEXT, true));
        card.addView(who);
        if (!p.reference.isEmpty()) {
            TextView ref = Ui.text(this, "Reference: " + p.reference, 13, Ui.MUTED, false);
            ref.setPadding(dp(52), dp(6), 0, 0);
            card.addView(ref);
        }
        card.addView(Ui.primaryButton(this, "Review and confirm", v -> showReview(p, AGENT_NAME)),
                Ui.margins(this, 0, 16, 0, 0));
        TextView no = Ui.text(this, "Not now", 14, Ui.MUTED, true);
        no.setGravity(Gravity.CENTER);
        no.setPadding(0, dp(12), 0, dp(2));
        no.setDefaultFocusHighlightEnabled(false);
        no.setOnClickListener(v -> {
            lastAgentProposal = null;
            chat.add(new String[]{"agent", "No problem, I've discarded it."});
            showAssistant();
        });
        card.addView(no);
        card.setLayoutParams(Ui.margins(this, 36, 6, 0, 6));
        return card;
    }

    // ------------------------------------------------------------------ more / demo settings

    private void showMore() {
        LinearLayout col = page(true, Ui.BG);
        TextView title = Ui.text(this, "More", 26, Ui.TEXT, true);
        title.setPadding(dp(4), dp(20), 0, dp(4));
        col.addView(title);

        col.addView(Ui.sectionTitle(this, "Profile"));
        LinearLayout prof = Ui.card(this);
        LinearLayout row = Ui.hbox(this);
        row.addView(Ui.circle(this, "AP", Ui.PRIMARY_SOFT, Ui.PRIMARY, 48, 16));
        LinearLayout mid = Ui.vbox(this);
        mid.setPadding(dp(12), 0, 0, 0);
        mid.addView(Ui.text(this, Store.HOLDER, 16, Ui.TEXT, true));
        mid.addView(Ui.text(this, Store.IBAN, 12, Ui.MUTED, false));
        row.addView(mid);
        prof.addView(row);
        col.addView(prof);

        col.addView(Ui.sectionTitle(this, "Security"));
        col.addView(humanKeyCard());

        col.addView(Ui.sectionTitle(this, "Demo settings"));
        LinearLayout demo = Ui.card(this);
        demo.addView(Ui.label(this, "Bank backend address"));
        EditText url = Ui.field(this, "http://192.168.x.x:8000", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(store.backendUrl());
        demo.addView(url);
        demo.addView(Ui.secondaryButton(this, "Save address", v -> {
            store.setBackendUrl(url.getText().toString());
            toast("Saved");
            showMore();
        }), Ui.margins(this, 0, 10, 0, 4));

        demo.addView(Ui.label(this, "Watch + ECG required from (€)"));
        EditText limit = Ui.field(this, "500", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        limit.setText(String.format(Locale.US, "%.0f", store.watchFrom()));
        demo.addView(limit);
        demo.addView(Ui.secondaryButton(this, "Save limit", v -> saveWatchFrom(limit.getText().toString())),
                Ui.margins(this, 0, 10, 0, 4));
        demo.addView(Ui.text(this, "Smaller payments are sent right away. The bank applies this until it restarts.",
                12, Ui.MUTED, false));

        demo.addView(switchRow("Fingerprint step on the phone", store.fingerprintStep(), store::setFingerprintStep));

        demo.addView(switchRow("Simulate phone malware", store.malware(), on -> {
            store.setMalware(on);
            showMore();
        }));
        if (store.malware()) {
            demo.addView(Ui.text(this, "The phone keeps showing what you entered, but the bank receives:", 13, Ui.RED, false));
            demo.addView(Ui.label(this, "Amount sent to the bank"));
            EditText mAmount = Ui.field(this, "8000", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            mAmount.setText(store.malwareAmount());
            demo.addView(mAmount);
            demo.addView(Ui.label(this, "Recipient sent to the bank"));
            EditText mPayee = Ui.field(this, "Unknown account", InputType.TYPE_CLASS_TEXT);
            mPayee.setText(store.malwarePayee());
            demo.addView(mPayee);
            demo.addView(Ui.secondaryButton(this, "Save malware settings", v -> {
                store.setMalwarePayment(mPayee.getText().toString().trim(), mAmount.getText().toString().trim());
                toast("Saved");
            }), Ui.margins(this, 0, 10, 0, 0));
        }

        demo.addView(switchRow("Use a stranger's ECG", store.ecgStranger(), store::setEcgStranger));
        demo.addView(Ui.text(this, "For large payments the bank checks your ECG. With this on, it is handed "
                + "someone else's ECG (from a public dataset) and should reject the payment.", 12, Ui.MUTED, false));

        demo.addView(Ui.label(this, "Attack demo"));
        demo.addView(Ui.secondaryButton(this, "Replay the last watch approval", v -> replayAttack()));
        demo.addView(Ui.text(this, "Start a new payment first, then press this while the watch is waiting. "
                + "The bank should reject the replayed signature.", 12, Ui.MUTED, false));

        demo.addView(Ui.secondaryButton(this, "Reset demo account", v -> {
            store.reset();
            chat.subList(1, chat.size()).clear();
            lastAgentProposal = null;
            toast("Account reset");
        }), Ui.margins(this, 0, 18, 0, 0));
        demo.addView(Ui.secondaryButton(this, "Log out", v -> showLogin()), Ui.margins(this, 0, 10, 0, 0));
        col.addView(demo);

        TextView v = Ui.text(this, "Demo app for the Human Key pitch · not a real bank · v" + BuildConfig.VERSION_NAME, 11, Ui.MUTED, false);
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(16), 0, 0);
        col.addView(v);
    }

    private void saveWatchFrom(String text) {
        double amount;
        try {
            amount = Double.parseDouble(text.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            toast("Enter an amount, e.g. 500");
            return;
        }
        if (amount < 0) {
            toast("Enter an amount, e.g. 500");
            return;
        }
        net.execute(() -> {
            String msg;
            try {
                double saved = new BankApi(store.backendUrl()).setWatchFrom(amount).getDouble("minAmount");
                store.setWatchFrom(saved);
                msg = "Saved: watch + ECG from " + Ui.money(saved, "EUR");
            } catch (Exception e) {
                msg = "Couldn't reach the bank. Check the backend address.";
            }
            String m = msg;
            ui.post(() -> {
                toast(m);
                showMore();
            });
        });
    }

    private View switchRow(String label, boolean on, Consumer<Boolean> changed) {
        LinearLayout row = Ui.hbox(this);
        row.setPadding(0, dp(14), 0, dp(4));
        row.addView(Ui.text(this, label, 15, Ui.TEXT, false), Ui.weight(1));
        Switch s = new Switch(this);
        s.setChecked(on);
        s.setOnCheckedChangeListener((b, checked) -> changed.accept(checked));
        row.addView(s);
        return row;
    }

    private void replayAttack() {
        net.execute(() -> {
            String msg;
            try {
                JSONObject r = new BankApi(store.backendUrl()).replayLastApproval();
                msg = "Replay → " + r.optString("outcome") + ": " + r.optString("reason");
            } catch (Exception e) {
                msg = "Replay failed: " + e.getMessage();
            }
            String m = msg;
            ui.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
        });
    }

    // ------------------------------------------------------------------ review

    private void showReview(Payment p, String agent) {
        LinearLayout col = page(false, Ui.BG);
        toolbar(col, "Review transfer", () -> showTab(agent != null ? "assistant" : "payments"));

        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.text(this, "You're sending", 14, Ui.MUTED, false));
        TextView amt = Ui.text(this, Ui.money(p.amount, p.currency), 34, Ui.TEXT, true);
        amt.setPadding(0, dp(4), 0, dp(4));
        card.addView(amt);
        card.addView(Ui.text(this, "to " + p.payee, 16, Ui.TEXT, false));
        col.addView(card, Ui.margins(this, 0, 8, 0, 0));

        LinearLayout details = Ui.card(this);
        details.addView(detailRow("Recipient", p.payee));
        details.addView(Ui.divider(this));
        details.addView(detailRow("IBAN", p.iban.isEmpty() ? "-" : p.iban));
        details.addView(Ui.divider(this));
        details.addView(detailRow("Reference", p.reference.isEmpty() ? "-" : p.reference));
        details.addView(Ui.divider(this));
        details.addView(detailRow("From", "Current account · " + Store.IBAN.substring(Store.IBAN.length() - 4)));
        if (agent != null) {
            details.addView(Ui.divider(this));
            details.addView(detailRow("Prepared by", agent));
        }
        col.addView(details, Ui.margins(this, 0, 12, 0, 0));

        LinearLayout info = Ui.hbox(this);
        info.setBackground(Ui.rounded(Ui.PRIMARY_SOFT, dp(12)));
        info.setPadding(dp(14), dp(12), dp(14), dp(12));
        info.addView(Ui.text(this, "◷", 20, Ui.PRIMARY, false));
        // Same rule as the bank (backend min_amount): smaller payments go through without the watch.
        double watchFrom = store.watchFrom();
        TextView it = Ui.text(this, p.amount >= watchFrom
                ? "You'll approve this payment on your watch with a quick ECG. "
                + "Make sure it shows the same amount and recipient."
                : "Payments under " + Ui.money(watchFrom, p.currency) + " are sent right away.",
                13, Ui.PRIMARY_DARK, false);
        it.setPadding(dp(12), 0, 0, 0);
        info.addView(it, Ui.weight(1));
        col.addView(info, Ui.margins(this, 0, 16, 0, 0));

        col.addView(Ui.primaryButton(this, "Confirm and send", v -> startVerification(p, agent)), Ui.margins(this, 0, 20, 0, 0));
    }

    private View detailRow(String k, String v) {
        LinearLayout row = Ui.hbox(this);
        row.setPadding(0, dp(12), 0, dp(12));
        row.addView(Ui.text(this, k, 14, Ui.MUTED, false), Ui.weight(1));
        TextView val = Ui.text(this, v, 14, Ui.TEXT, true);
        val.setGravity(Gravity.END);
        row.addView(val, Ui.weight(1.6f));
        return row;
    }

    // ------------------------------------------------------------------ verification flow

    /** One check in the confirmation flow. Call done() or fail() when finished. */
    private abstract class Step {
        final String title;
        final String subtitle;
        TextView icon, sub;
        ProgressBar spinner;
        Flow flow;

        Step(String title, String subtitle) {
            this.title = title;
            this.subtitle = subtitle;
        }

        abstract void run();

        void setSubtitle(String s) {
            sub.setText(s);
        }

        void done() {
            flow.stepDone(this);
        }

        void fail(String outcome, String reason) {
            flow.finish(outcome, reason, null);
        }
    }

    /** Runs the steps in order and shows their progress. */
    private final class Flow {
        final Payment shown, sent;
        final String agent;
        final List<Step> steps = new ArrayList<>();
        final int g;
        String requestId;
        JSONObject finishBank;   // the bank's view of the request once the watch approved it
        boolean finished;
        LinearLayout list;       // the card that shows the steps
        boolean noHumanKey;      // small payment: the bank approved it without the watch

        /** Adds a step the bank asked for while the flow is running (e.g. the ECG for a large payment). */
        void addStep(Step s) {
            s.flow = this;
            steps.add(s);
            list.addView(Ui.divider(MainActivity.this));
            list.addView(stepRow(s, steps.size()));
        }

        Flow(Payment shown, Payment sent, String agent, int g) {
            this.shown = shown;
            this.sent = sent;
            this.agent = agent;
            this.g = g;
        }

        boolean alive() {
            return g == gen && !finished;
        }

        void start(int i) {
            if (!alive()) return;
            if (i >= steps.size()) {
                String reason = finishBank != null ? finishBank.optString("reason", "Payment confirmed.") : "Payment confirmed.";
                finish("approved", reason, finishBank);
                return;
            }
            Step s = steps.get(i);
            s.icon.setVisibility(View.GONE);
            s.spinner.setVisibility(View.VISIBLE);
            s.sub.setTextColor(Ui.PRIMARY);
            s.run();
        }

        void stepDone(Step s) {
            if (!alive()) return;
            s.spinner.setVisibility(View.GONE);
            s.icon.setVisibility(View.VISIBLE);
            s.icon.setText("✓");
            s.icon.setTextColor(Color.WHITE);
            ((GradientDrawable) s.icon.getBackground()).setColor(Ui.GREEN);
            s.sub.setTextColor(Ui.MUTED);
            start(steps.indexOf(s) + 1);
        }

        void finish(String outcome, String reason, JSONObject bankView) {
            if (!alive()) return;
            finished = true;
            showResult(this, outcome, reason, bankView);
        }
    }

    private void startVerification(Payment shown, String agent) {
        Payment sent = store.malware() ? store.malwarePayment(shown) : shown;
        LinearLayout col = page(false, Ui.BG);
        Flow flow = new Flow(shown, sent, agent, gen);
        toolbar(col, "Confirm payment", () -> {
            flow.finished = true;
            showTab(agent != null ? "assistant" : "payments");
        });

        LinearLayout sum = Ui.card(this);
        sum.setGravity(Gravity.CENTER_HORIZONTAL);
        sum.addView(Ui.text(this, Ui.money(shown.amount, shown.currency), 30, Ui.TEXT, true));
        sum.addView(Ui.text(this, "to " + shown.payee, 15, Ui.TEXT, false));
        col.addView(sum, Ui.margins(this, 0, 8, 0, 0));

        // ---- the checks, in order. Add sonar / ECG / reflex steps here.
        if (store.fingerprintStep()) flow.steps.add(fingerprintStep());
        flow.steps.add(sendToBankStep());
        flow.steps.add(watchStep());

        LinearLayout list = Ui.card(this);
        flow.list = list;
        for (int i = 0; i < flow.steps.size(); i++) {
            Step s = flow.steps.get(i);
            s.flow = flow;
            if (i > 0) list.addView(Ui.divider(this));
            list.addView(stepRow(s, i + 1));
        }
        col.addView(list, Ui.margins(this, 0, 12, 0, 0));

        TextView cancel = Ui.secondaryButton(this, "Cancel", v -> onBack.run());
        col.addView(cancel, Ui.margins(this, 0, 20, 0, 0));

        flow.start(0);
    }

    private View stepRow(Step s, int number) {
        LinearLayout row = Ui.hbox(this);
        row.setPadding(0, dp(14), 0, dp(14));
        FrameLayout marker = new FrameLayout(this);
        s.icon = Ui.circle(this, String.valueOf(number), Ui.BG, Ui.MUTED, 34, 14);
        marker.addView(s.icon, new FrameLayout.LayoutParams(dp(34), dp(34)));
        s.spinner = new ProgressBar(this);
        s.spinner.setVisibility(View.GONE);
        marker.addView(s.spinner, new FrameLayout.LayoutParams(dp(34), dp(34)));
        row.addView(marker, new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout mid = Ui.vbox(this);
        mid.setPadding(dp(14), 0, 0, 0);
        mid.addView(Ui.text(this, s.title, 15, Ui.TEXT, true));
        s.sub = Ui.text(this, s.subtitle, 13, Ui.MUTED, false);
        mid.addView(s.sub);
        row.addView(mid, Ui.weight(1));
        return row;
    }

    private Step fingerprintStep() {
        return new Step("Confirm it's you", "Use your fingerprint or screen lock") {
            @Override
            void run() {
                biometric("Confirm payment", Ui.money(flow.shown.amount, flow.shown.currency) + " to " + flow.shown.payee,
                        () -> {
                            setSubtitle("Confirmed");
                            done();
                        }, msg -> fail("cancelled", "Identity check on the phone failed: " + msg));
            }
        };
    }

    private Step sendToBankStep() {
        return new Step("Securing your payment", "Connecting to Demo Bank") {
            @Override
            void run() {
                net.execute(() -> {
                    String id = null, error = null;
                    boolean ecg = false;
                    JSONObject reply = null;
                    try {
                        JSONObject r = new BankApi(store.backendUrl()).createPayment(
                                flow.agent != null ? flow.agent : "Ana (mobile app)", flow.sent,
                                store.malware() ? flow.shown : null, store.ecgStranger());
                        id = r.getString("id");
                        ecg = r.optBoolean("ecgRequired");
                        reply = r;
                    } catch (Exception e) {
                        error = e.getMessage();
                    }
                    String rid = id, err = error;
                    boolean needsEcg = ecg;
                    JSONObject bank = reply;
                    ui.post(() -> {
                        if (!flow.alive()) return;
                        if (rid == null) {
                            boolean noWatch = err != null && err.contains("no registered watch");
                            fail(noWatch ? "nowatch" : "error",
                                    noWatch ? "The bank has no watch registered for this account." : "Couldn't reach the bank: " + err);
                        } else {
                            flow.requestId = rid;
                            if (!bank.optBoolean("humanKeyRequired", true)) {
                                flow.noHumanKey = true;
                                flow.finishBank = bank;
                            }
                            if (needsEcg) flow.addStep(ecgStep());
                            setSubtitle("Secure connection established");
                            done();
                        }
                    });
                });
            }
        };
    }

    private Step watchStep() {
        return new Step("Approve on your watch", "Check the amount and recipient, then tap Approve") {
            long started;

            @Override
            void run() {
                if (flow.noHumanKey) {
                    setSubtitle("Not required for this amount");
                    done();
                    return;
                }
                started = SystemClock.elapsedRealtime();
                poll();
            }

            void poll() {
                if (!flow.alive()) return;
                if (SystemClock.elapsedRealtime() - started > WATCH_TIMEOUT_MS) {
                    fail("expired", "The watch didn't confirm in time.");
                    return;
                }
                net.execute(() -> {
                    JSONObject r = null;
                    try {
                        r = new BankApi(store.backendUrl()).request(flow.requestId);
                    } catch (Exception ignored) {
                        // keep polling; a short network hiccup shouldn't end the flow
                    }
                    JSONObject res = r;
                    ui.post(() -> {
                        if (!flow.alive()) return;
                        String status = res == null ? "pending" : res.optString("status", "pending");
                        if ("pending".equals(status)) {
                            ui.postDelayed(this::poll, 1000);
                        } else if ("approved".equals(status) || "awaiting_ecg".equals(status)) {
                            setSubtitle("Approved");
                            flow.finishBank = res;
                            done();
                        } else {
                            flow.finish(status, res.optString("reason"), res);
                        }
                    });
                });
            }
        };
    }

    /** Large payments: the user records an ECG on the watch and the bank compares it with the owner's. */
    private Step ecgStep() {
        return new Step("Verify with ECG", "Open the ECG app on your watch and rest a finger on the crown for 30 seconds") {
            long started;

            @Override
            void run() {
                started = SystemClock.elapsedRealtime();
                poll();
            }

            void poll() {
                if (!flow.alive()) return;
                if (SystemClock.elapsedRealtime() - started > WATCH_TIMEOUT_MS) {
                    fail("expired", "No ECG was recorded in time.");
                    return;
                }
                net.execute(() -> {
                    JSONObject r = null;
                    try {
                        r = new BankApi(store.backendUrl()).request(flow.requestId);
                    } catch (Exception ignored) {
                        // keep polling
                    }
                    JSONObject res = r;
                    ui.post(() -> {
                        if (!flow.alive()) return;
                        String status = res == null ? "awaiting_ecg" : res.optString("status", "awaiting_ecg");
                        if ("awaiting_ecg".equals(status)) {
                            String note = res == null ? "" : res.optString("ecgNote", "");
                            if (note.startsWith("ECG unusable")) {
                                setSubtitle("We couldn't read that ECG clearly. Keep your arm still and record it again.");
                            }
                            ui.postDelayed(this::poll, 1000);
                        } else if ("approved".equals(status)) {
                            setSubtitle("Verified");
                            flow.finishBank = res;
                            done();
                        } else {
                            flow.finish(status, res.optString("reason"), res);
                        }
                    });
                });
            }
        };
    }

    // ------------------------------------------------------------------ result

    private void showResult(Flow f, String outcome, String reason, JSONObject bankView) {
        if (bankView == null) bankView = f.finishBank;
        LinearLayout col = page(false, Ui.BG);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        String to = Ui.money(f.shown.amount, f.shown.currency) + " to " + f.shown.payee;

        String icon, title, message;
        int color, soft;
        switch (outcome) {
            case "approved":
                icon = "✓"; title = "Payment sent"; color = Ui.GREEN; soft = Ui.GREEN_SOFT;
                message = "The money is on its way to " + f.shown.payee + ".";
                break;
            case "delayed":
                icon = "⏸"; title = "Payment on hold"; color = Ui.AMBER; soft = Ui.AMBER_SOFT;
                message = "For your security, we're holding this payment for 24 hours. We'll let you know when it's released.";
                break;
            case "declined":
                icon = "✕"; title = "Payment declined"; color = Ui.MUTED; soft = Ui.LINE;
                message = "You declined this payment on your watch. No money has left your account.";
                break;
            case "expired":
                icon = "⏱"; title = "Confirmation timed out"; color = Ui.MUTED; soft = Ui.LINE;
                message = "We didn't receive your confirmation in time. No money has left your account.";
                break;
            case "cancelled":
                icon = "✕"; title = "Payment cancelled"; color = Ui.MUTED; soft = Ui.LINE;
                message = "No money has left your account.";
                break;
            case "nowatch":
                icon = "◷"; title = "Set up your watch first"; color = Ui.AMBER; soft = Ui.AMBER_SOFT;
                message = "Payments of " + Ui.money(store.watchFrom(), f.shown.currency) + " or more are approved on your watch. "
                        + "Open Human Key on your watch to connect it, then try again.";
                break;
            case "error":
                icon = "!"; title = "Something went wrong"; color = Ui.RED; soft = Ui.RED_SOFT;
                message = "We couldn't connect to Demo Bank. Please try again in a moment.";
                break;
            default:
                icon = "✕"; title = "Payment not sent"; color = Ui.RED; soft = Ui.RED_SOFT;
                message = "We couldn't verify that it's you, so we stopped this payment. No money has left your account.";
                break;
        }
        TextView big = Ui.circle(this, icon, soft, color, 96, 40);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), dp(96));
        lp.topMargin = dp(56);
        col.addView(big, lp);
        // For the team: the bank's technical reason stays one long-press away.
        String why = reason == null || reason.isEmpty() ? "No details." : reason;
        big.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this).setTitle("Details").setMessage(why).setPositiveButton("OK", null).show();
            return true;
        });
        TextView t = Ui.text(this, title, 24, Ui.TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(20), 0, dp(6));
        col.addView(t);
        TextView a = Ui.text(this, to, 16, Ui.TEXT, false);
        a.setGravity(Gravity.CENTER);
        col.addView(a);
        TextView m = Ui.text(this, message, 14, Ui.MUTED, false);
        m.setGravity(Gravity.CENTER);
        m.setLineSpacing(dp(2), 1f);
        m.setPadding(dp(16), dp(12), dp(16), 0);
        col.addView(m);

        // Malware reveal: what the bank actually received vs what the phone showed.
        boolean tampered = false;
        if (bankView != null) {
            double bankAmount = bankView.optDouble("amount", f.shown.amount);
            String bankPayee = bankView.optString("payee", f.shown.payee);
            if (Math.abs(bankAmount - f.shown.amount) > 0.001 || !bankPayee.equals(f.shown.payee)) {
                tampered = true;
                LinearLayout box = Ui.vbox(this);
                box.setBackground(Ui.outlined(Ui.RED_SOFT, Ui.RED, dp(1), dp(12)));
                box.setPadding(dp(16), dp(14), dp(16), dp(14));
                box.addView(Ui.text(this, "Suspicious activity on this phone", 15, Ui.RED, true));
                TextView d = Ui.text(this, "Your phone showed " + to + ", but the request we received was "
                        + Ui.money(bankAmount, f.shown.currency) + " to " + bankPayee
                        + ". Your watch showed the real payment. Please contact us before using this phone for banking.",
                        14, Ui.TEXT, false);
                d.setPadding(0, dp(4), 0, 0);
                box.addView(d);
                col.addView(box, Ui.margins(this, 0, 20, 0, 0));
            }
        }

        // Receipt for a completed payment
        if ("approved".equals(outcome)) {
            LinearLayout receipt = Ui.card(this);
            receipt.addView(detailRow("Amount", Ui.money(f.shown.amount, f.shown.currency)));
            receipt.addView(Ui.divider(this));
            receipt.addView(detailRow("To", f.shown.payee));
            if (!f.shown.reference.isEmpty()) {
                receipt.addView(Ui.divider(this));
                receipt.addView(detailRow("Reference", f.shown.reference));
            }
            receipt.addView(Ui.divider(this));
            receipt.addView(detailRow("Date", new SimpleDateFormat("d MMM yyyy, HH:mm", Locale.UK).format(new Date())));
            if (f.requestId != null) {
                receipt.addView(Ui.divider(this));
                receipt.addView(detailRow("Transaction ID", f.requestId.replace("req-", "").toUpperCase(Locale.ROOT)));
            }
            col.addView(receipt, Ui.margins(this, 0, 24, 0, 0));
        }

        if ("approved".equals(outcome)) {
            store.addTransaction(f.shown.payee, (f.shown.reference.isEmpty() ? "Transfer" : f.shown.reference) + " · today",
                    -f.shown.amount, true);
        } else if ("delayed".equals(outcome)) {
            store.addTransaction(f.shown.payee, "On hold for 24 h", 0, false);
        }

        // The assistant follows up in the chat when it prepared the payment.
        if (f.agent != null) {
            lastAgentProposal = null;
            String follow;
            switch (outcome) {
                case "approved": follow = "Done! " + to + " has been sent."; break;
                case "delayed": follow = "The payment to " + f.shown.payee + " is on hold for 24 hours as a safety measure."; break;
                default: follow = "The payment to " + f.shown.payee + " wasn't sent. Let me know if you'd like to try again."; break;
            }
            if (tampered) follow = "I've stopped that payment: someone tampered with this phone. Please contact the bank.";
            chat.add(new String[]{"agent", follow});
        }

        View spacer = new View(this);
        col.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));
        String home = f.agent != null ? "assistant" : "home";
        boolean retry = !"approved".equals(outcome) && !"delayed".equals(outcome) && !"declined".equals(outcome) && !tampered;
        if (retry) {
            col.addView(Ui.primaryButton(this, "Try again", v -> showReview(f.shown, f.agent)), Ui.margins(this, 0, 32, 0, 0));
            col.addView(Ui.secondaryButton(this, "Back", v -> showTab(home)), Ui.margins(this, 0, 12, 0, 0));
        } else {
            col.addView(Ui.primaryButton(this, "Done", v -> showTab(home)), Ui.margins(this, 0, 32, 0, 0));
        }
        onBack = () -> showTab(home);
    }
}
