package com.razvan.bankdemo;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.NumberFormat;
import java.util.Locale;

/** Small view kit so the app looks like a banking app without any libraries. */
final class Ui {

    static final int PRIMARY = 0xFF0B2F8F;
    static final int PRIMARY_DARK = 0xFF061E5E;
    static final int PRIMARY_SOFT = 0xFFE8EEFB;
    static final int BG = 0xFFF2F4F8;
    static final int CARD = Color.WHITE;
    static final int TEXT = 0xFF14181F;
    static final int MUTED = 0xFF6B7280;
    static final int LINE = 0xFFE5E7EB;
    static final int GREEN = 0xFF1E8E4E;
    static final int GREEN_SOFT = 0xFFE3F4EA;
    static final int RED = 0xFFC62828;
    static final int RED_SOFT = 0xFFFBE5E2;
    static final int AMBER = 0xFFB7791F;
    static final int AMBER_SOFT = 0xFFFDF1DC;

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private Ui() {
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    /** Top-to-bottom gradient, for headers. */
    static GradientDrawable gradient(int from, int to) {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{from, to});
    }

    /** Rounded rectangle with its own radius per corner: top-left, top-right, bottom-right, bottom-left. */
    static GradientDrawable corners(int color, float tl, float tr, float br, float bl) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadii(new float[]{tl, tl, tr, tr, br, br, bl, bl});
        return d;
    }

    static GradientDrawable outlined(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable d = rounded(fill, radiusPx);
        d.setStroke(strokePx, stroke);
        return d;
    }

    static TextView text(Context c, CharSequence s, float sp, int color, boolean medium) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(MEDIUM);
        return t;
    }

    static LinearLayout vbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout hbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w);
    }

    static LinearLayout.LayoutParams margins(Context c, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        return lp;
    }

    /** White rounded card with padding. */
    static LinearLayout card(Context c) {
        LinearLayout l = vbox(c);
        l.setBackground(rounded(CARD, dp(c, 16)));
        l.setElevation(dp(c, 1));
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    static TextView sectionTitle(Context c, String s) {
        TextView t = text(c, s, 16, TEXT, true);
        t.setPadding(dp(c, 4), dp(c, 20), dp(c, 4), dp(c, 8));
        return t;
    }

    static TextView primaryButton(Context c, String label, View.OnClickListener l) {
        TextView b = text(c, label, 16, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(rounded(PRIMARY, dp(c, 12)));
        b.setPadding(dp(c, 16), dp(c, 15), dp(c, 16), dp(c, 15));
        b.setOnClickListener(l);
        return b;
    }

    static TextView secondaryButton(Context c, String label, View.OnClickListener l) {
        TextView b = text(c, label, 16, PRIMARY, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(outlined(CARD, PRIMARY, dp(c, 1), dp(c, 12)));
        b.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14));
        b.setOnClickListener(l);
        return b;
    }

    static TextView chip(Context c, String label, View.OnClickListener l) {
        TextView b = text(c, label, 14, PRIMARY, true);
        b.setBackground(rounded(PRIMARY_SOFT, dp(c, 18)));
        b.setPadding(dp(c, 14), dp(c, 9), dp(c, 14), dp(c, 9));
        b.setOnClickListener(l);
        return b;
    }

    /** Circle with a letter or symbol, used as avatar / icon. */
    static TextView circle(Context c, String s, int bg, int fg, int sizeDp, float sp) {
        TextView t = text(c, s, sp, fg, true);
        t.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(bg);
        t.setBackground(d);
        int size = dp(c, sizeDp);
        t.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return t;
    }

    static EditText field(Context c, String hint, int inputType) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setTextColor(TEXT);
        e.setHintTextColor(0xFF9CA3AF);
        e.setSingleLine(inputType != (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE));
        e.setBackground(outlined(CARD, LINE, dp(c, 1), dp(c, 10)));
        e.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        return e;
    }

    static TextView label(Context c, String s) {
        TextView t = text(c, s, 13, MUTED, false);
        t.setPadding(dp(c, 2), dp(c, 14), 0, dp(c, 6));
        return t;
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 0.5f))));
        return v;
    }

    static String money(double amount, String currency) {
        NumberFormat f = NumberFormat.getNumberInstance(Locale.GERMANY);
        f.setMinimumFractionDigits(2);
        f.setMaximumFractionDigits(2);
        String sym = "EUR".equals(currency) ? "€" : currency;
        return f.format(amount) + " " + sym;
    }

    static String signedMoney(double amount, String currency) {
        return (amount > 0 ? "+" : "−") + money(Math.abs(amount), currency);
    }
}
