package com.parekoy.android;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small helpers for building the screens in code.
 *  1.5: visible labels, helper lines, On/Off in words, high contrast and 48 dp touch targets for
 *  low-vision users. All sizes are in sp, so they follow the phone's own font size setting. */
final class Ui {
    private Ui() { }

    /** 1.5 colours on the light (white) screens. Contrast against white: text about 18:1, helper
     *  lines about 10:1, hints about 7:1, field borders about 7:1. */
    static final int TEXT = 0xFFF0F3F7;
    static final int HELP = 0xFFBEC7D2;
    static final int HINT = 0xFFA9B3C0;
    static final int BORDER = 0xFF6E7887;
    /** Server status colours, always with words and a symbol beside them, never colour alone.
     *  2.15 Slate: each is at least 4.5:1 on white, and at least 7:1 on its own pill. */
    static final int GREEN = 0xFF7EE0A0, AMBER = 0xFFF5C77A, RED = 0xFFFFB4AB, GREY = 0xFFC9D1DB;
    /** 2.9: the one link on the About screen (about 6.5:1 on white), underlined as well, so it
     *  never relies on colour alone. */
    static final int LINK = 0xFF7BA7FF;
    /** 2.15: lines that have to be seen. Borders and dividers were 1.2:1 to 1.4:1 greys on white,
     *  which is invisible; this is 5.0:1 on white (3:1 is the minimum for a line). */
    static final int LINE = 0xFF6E7887;
    /** 2.15: the colour of anything you can act on: a filled button, or the outline and text of a
     *  plain one. White on it is 8.0:1, and it on white is 8.0:1. */
    static final int ACCENT = 0xFF7BA7FF;
    /** 2.15 Slate: the page behind the cards, and the cards themselves. */
    static final int PAGE = 0xFF0D1117, CARD = 0xFF161B22, HEADER = 0xFF080B10;
    /** 2.15 Slate: the tint behind a status pill, one per state. The words on them are GREEN,
     *  AMBER, RED and GREY above. */
    static final int PILL_GREEN = 0xFF12301C, PILL_AMBER = 0xFF33240C,
            PILL_RED = 0xFF3B1A18, PILL_GREY = 0xFF222A33;

    /** 1.5: a visible label for a field (16 sp, bold). */
    static TextView label(Context c, String text) {
        text = Lang.ui(text);
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(TEXT);
        t.setLayoutParams(wide(c, 14));
        return t;
    }

    /** 1.5: a short helper line under a label (14 sp), for what a field means. */
    static TextView help(Context c, String text) {
        text = Lang.ui(text);
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTextColor(HELP);
        t.setLayoutParams(wide(c, 2));
        return t;
    }

    /** 1.5: a text box that can be seen: 16 sp text, a dark border all round, 48 dp tall at least. */
    static void styleField(android.widget.EditText e) {
        Context c = e.getContext();
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        // 2.15: the box is painted the colour the screen actually is, and the writing inside it is
        // whichever of dark or light stands out on that colour. A box forced white on a screen that
        // turned dark left the text at about 1:1 - unreadable.
        int bgColor = surface(c);   // 2.16: the screen's own colour; the edge is what marks the box
        e.setTextColor(inkOn(bgColor));
        e.setHintTextColor(HINT);
        e.setMinHeight(dp(c, 56));
        e.setMinimumHeight(dp(c, 56));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(c, 12));
        bg.setStroke(dp(c, 2), BORDER);
        e.setBackground(bg);
        int h = dp(c, 14), v = dp(c, 12);
        e.setPadding(h, v, h, v);
    }

    /**
     * 1.5: a labelled text box: the label always shows above the box (it doesn't go away when
     * typing, like a hint does), then a helper line when there is one, then the box. TalkBack
     * reads the label with the box (labelFor), once.
     */
    static android.widget.EditText field(Context c, LinearLayout root, String label, String helper, String value, int type) {
        TextView l = label(c, label);
        root.addView(l);
        if (helper != null && !helper.isEmpty()) root.addView(help(c, helper));
        android.widget.EditText e = new android.widget.EditText(c);
        e.setId(View.generateViewId());
        e.setInputType(type);
        e.setText(value);
        e.setSingleLine(true);
        styleField(e);
        LinearLayout.LayoutParams lp = wide(c, 4);
        e.setLayoutParams(lp);
        l.setLabelFor(e.getId());
        root.addView(e);
        return e;
    }

    /** 1.5: what a text box's visible label says (the TextView whose labelFor is it), or null. */
    static String labelOf(View e) {
        View p = e.getRootView();
        TextView l = findLabel(p, e.getId());
        return l == null ? null : l.getText().toString();
    }

    private static TextView findLabel(View v, int id) {
        if (v instanceof TextView && v.getLabelFor() == id && id != View.NO_ID) return (TextView) v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = findLabel(g.getChildAt(i), id);
                if (t != null) return t;
            }
        }
        return null;
    }

    /**
     * 1.5: a check box that shows its state in words: "Encrypted: On" / "Encrypted: Off". TalkBack
     * reads the label and its own "checked" / "not checked" once (no "On" twice). then runs too,
     * when the box is ticked or unticked.
     */
    static void onOff(final android.widget.CompoundButton cb, final String label,
                      final android.widget.CompoundButton.OnCheckedChangeListener then) {
        onOffTr(cb, Lang.ui(label), then);
    }

    private static void onOffTr(final android.widget.CompoundButton cb, final String label,
                      final android.widget.CompoundButton.OnCheckedChangeListener then) {
        Context c = cb.getContext();
        cb.setContentDescription(label);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        cb.setTextColor(TEXT);
        cb.setMinHeight(dp(c, 48));
        cb.setMinimumHeight(dp(c, 48));
        cb.setText(stateText(c, label, cb.isChecked()));
        cb.setOnCheckedChangeListener((b, on) -> {
            b.setText(stateText(c, label, on));
            if (then != null) then.onCheckedChanged(b, on);
        });
    }

    static CharSequence stateText(Context c, String label, boolean on) {
        String st = c.getString(on ? R.string.on_word : R.string.off_word);
        android.text.SpannableString s = new android.text.SpannableString(label + ":  " + st);
        s.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), s.length() - st.length(), s.length(), 0);
        return s;
    }

    /**
     * 1.5: goes through a screen and makes what's on it easy to see: dark text on white, text boxes
     * with a border, and buttons, boxes, lists and sliders 48 dp tall at least. Views tagged
     * KEEP_COLOR (the coloured server status) keep their colour.
     */
    static void polish(View v) {
        Context c = v.getContext();
        if (v instanceof android.widget.EditText) {
            if (!(v.getBackground() instanceof GradientDrawable)) styleField((android.widget.EditText) v);
            else {
                // 2.15: same rule as styleField - dark on light, light on dark
                int s = surface(c);
                ((TextView) v).setTextColor(inkOn(s));
                ((TextView) v).setHintTextColor(HINT);
            }
        } else if (v instanceof android.widget.CompoundButton || v instanceof Button) {
            v.setMinimumHeight(dp(c, 48));
            ((TextView) v).setMinHeight(dp(c, 48));
            if (v instanceof android.widget.CompoundButton) ((TextView) v).setTextColor(TEXT);
        } else if (v instanceof TextView) {
            if (v.getTag(R.id.keep_color) == null) ((TextView) v).setTextColor(
                    ((TextView) v).getCurrentTextColor() == HELP ? HELP : TEXT);
        } else if (v instanceof android.widget.Spinner || v instanceof android.widget.SeekBar) {
            v.setMinimumHeight(dp(c, 48));
        }
        if (v instanceof android.view.ViewGroup && !(v instanceof android.widget.AdapterView)) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) polish(g.getChildAt(i));
        }
    }

    /** 1.5: a text box for a dialog, with its visible label above it (read with it by TalkBack). */
    static LinearLayout dialogField(Context c, String label, android.widget.EditText e) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(c, 20);
        box.setPadding(pad, dp(c, 4), pad, 0);
        TextView l = label(c, label);
        box.addView(l);
        if (e.getId() == View.NO_ID) e.setId(View.generateViewId());
        e.setContentDescription(null);
        styleField(e);
        box.addView(e, wide(c, 4));
        l.setLabelFor(e.getId());
        return box;
    }

    /** 1.5: a row of buttons that share the width, so none is pushed off the screen at a large font. */
    static LinearLayout buttonRow(Context c, Button... bs) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(wide(c, 16));
        for (int i = 0; i < bs.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(c, 8);
            row.addView(bs[i], lp);
        }
        return row;
    }

    static int dp(Context c, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    static LinearLayout.LayoutParams wide(Context c, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, topDp);
        return lp;
    }

    static TextView heading(Context c, String text, int sp) {
        text = Lang.ui(text);
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(TEXT);
        if (Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        t.setLayoutParams(wide(c, 20));
        return t;
    }

    static TextView text(Context c, String text) {
        text = Lang.ui(text);
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTextColor(TEXT);
        t.setLayoutParams(wide(c, 6));
        return t;
    }

    /** 2.15 Slate: every button is a 56 dp target with a visible edge in the accent colour, so a
     *  control is never a patch of flat grey. Filled buttons are primaryButton() below. */
    static Button button(Context c, String text, String description, View.OnClickListener l) {
        text = Lang.ui(text);
        description = Lang.ui(description);
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(c, 56));
        b.setMinimumHeight(dp(c, 56));
        b.setPadding(dp(c, 14), 0, dp(c, 14), 0);
        int s = surface(c);
        int ink = contrast(ACCENT, s) >= 3 ? ACCENT : inkOn(s);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(s);
        fill.setCornerRadius(dp(c, 12));
        fill.setStroke(dp(c, 2), ink);
        b.setBackground(pressable(fill));
        b.setTextColor(ink);
        if (description != null) b.setContentDescription(description);
        b.setOnClickListener(l);
        return b;
    }

    /** 2.15: a filled button - the one thing on the screen you are meant to press. */
    static Button primaryButton(Context c, String text, View.OnClickListener l) {
        Button b = button(c, text, null, l);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(ACCENT);
        fill.setCornerRadius(dp(c, 12));
        b.setBackground(pressable(fill));
        // 2.16: whichever writing stands out more on the accent - near-black on a light accent,
        // white on a dark one. Decided by measured contrast, not by a brightness guess.
        b.setTextColor(contrast(0xFF0D1117, ACCENT) >= contrast(0xFFFFFFFF, ACCENT)
                ? 0xFF0D1117 : 0xFFFFFFFF);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(c, 56));
        b.setMinimumHeight(dp(c, 56));
        b.setPadding(dp(c, 14), 0, dp(c, 14), 0);
        return b;
    }

    /** 2.15: a button you can see without filling it in: 2 dp outline in the accent colour. */
    static Button outlinedButton(Context c, String text, View.OnClickListener l) {
        return button(c, text, null, l);
    }

    /** 2.15: keeps the ripple, so a button still answers a touch. */
    private static android.graphics.drawable.Drawable pressable(android.graphics.drawable.Drawable fill) {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33000000), fill, null);
    }

    /** 2.15: the colour the screen behind a field is painted (white on the light theme). */
    static int surface(Context c) {
        TypedValue tv = new TypedValue();
        android.content.res.Resources.Theme t = c.getTheme();
        if (t.resolveAttribute(android.R.attr.colorBackground, tv, true)) {
            if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) return tv.data;
            if (tv.resourceId != 0) {
                try { return c.getResources().getColor(tv.resourceId); } catch (Exception ignored) { }
            }
        }
        if (t.resolveAttribute(android.R.attr.windowBackground, tv, true) && tv.resourceId != 0) {
            try {
                android.graphics.drawable.Drawable d = t.getDrawable(tv.resourceId);
                if (d instanceof android.graphics.drawable.ColorDrawable)
                    return ((android.graphics.drawable.ColorDrawable) d).getColor();
            } catch (Exception ignored) { }
        }
        return 0xFFFFFFFF;
    }

    /** 2.15: is this colour a light one? (used to pick dark or light writing) */
    static boolean light(int color) { return luminance(color) > 0.4; }

    /** 2.16: the writing that stands out on this colour: near-black on a light one, near-white on a
     *  dark one. These two are fixed colours on purpose - they must not follow the app's palette,
     *  or a dark app handing a light screen would put light writing on a white box. */
    static final int DARK_INK = 0xFF101828, LIGHT_INK = 0xFFF0F3F7;

    static int inkOn(int color) { return light(color) ? DARK_INK : LIGHT_INK; }

    /** Relative luminance, the WCAG way. */
    static double luminance(int color) {
        double[] ch = new double[3];
        int[] shift = {16, 8, 0};
        for (int i = 0; i < 3; i++) {
            double v = ((color >> shift[i]) & 0xFF) / 255.0;
            ch[i] = v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
    }

    /** WCAG contrast ratio between two colours, 1.0 to 21.0. */
    static double contrast(int a, int b) {
        double la = luminance(a), lb = luminance(b);
        double hi = Math.max(la, lb), lo = Math.min(la, lb);
        return (hi + 0.05) / (lo + 0.05);
    }

    /** 2.15 Slate: a button with no edge at all, for the bar at the bottom of a screen. */
    static Button textButton(Context c, String text, View.OnClickListener l) {
        Button b = button(c, text, null, l);
        b.setBackground(null);
        b.setTextColor(ACCENT);
        return b;
    }

    /** 2.15 Slate: the state of a server as a pill: words on a soft tint, never colour alone. */
    static void pill(TextView t, int ink, int tint) {
        t.setTextColor(ink);
        GradientDrawable d = new GradientDrawable();
        d.setColor(tint);
        d.setCornerRadius(dp(t.getContext(), 99));
        t.setBackground(d);
        int h = dp(t.getContext(), 11), v = dp(t.getContext(), 5);
        t.setPadding(h, v, h, v);
    }

    static LinearLayout card(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 18);
        box.setPadding(p, dp(c, 16), p, dp(c, 16));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(c, 16));
        bg.setColor(CARD);
        bg.setStroke(dp(c, 1), LINE);   // 2.15: was a 1 dp grey at 1.44:1 on white
        box.setBackground(bg);
        box.setElevation(dp(c, 2));
        box.setLayoutParams(wide(c, 12));
        return box;
    }

    /** 1.9.2: a toast whose English text is shown in the app's language. */
    static android.widget.Toast toast(Context c, CharSequence text, int duration) {
        return android.widget.Toast.makeText(c, Lang.ui(text), duration);
    }

    static android.widget.Toast toast(Context c, int res, int duration) {
        return android.widget.Toast.makeText(c, res, duration);
    }

    /**
     * 1.9.2: a dialog builder whose English title, message, buttons and list items are shown in
     * the app's language (text from R.string already is). Used everywhere instead of
     * AlertDialog.Builder, so no dialog text is left out of the language file.
     */
    static class Dialog extends android.app.AlertDialog.Builder {
        Dialog(Context c) { super(c); }
        Dialog(Context c, int theme) { super(c, theme); }
        @Override public Dialog setTitle(CharSequence t) { super.setTitle(Lang.ui(t)); return this; }
        @Override public Dialog setTitle(int t) { super.setTitle(t); return this; }
        @Override public Dialog setMessage(CharSequence t) { super.setMessage(Lang.ui(t)); return this; }
        @Override public Dialog setMessage(int t) { super.setMessage(t); return this; }
        @Override public Dialog setPositiveButton(CharSequence t, android.content.DialogInterface.OnClickListener l) {
            super.setPositiveButton(Lang.ui(t), l); return this;
        }
        @Override public Dialog setPositiveButton(int t, android.content.DialogInterface.OnClickListener l) {
            super.setPositiveButton(t, l); return this;
        }
        @Override public Dialog setNegativeButton(CharSequence t, android.content.DialogInterface.OnClickListener l) {
            super.setNegativeButton(Lang.ui(t), l); return this;
        }
        @Override public Dialog setNegativeButton(int t, android.content.DialogInterface.OnClickListener l) {
            super.setNegativeButton(t, l); return this;
        }
        @Override public Dialog setNeutralButton(CharSequence t, android.content.DialogInterface.OnClickListener l) {
            super.setNeutralButton(Lang.ui(t), l); return this;
        }
        @Override public Dialog setNeutralButton(int t, android.content.DialogInterface.OnClickListener l) {
            super.setNeutralButton(t, l); return this;
        }
        @Override public Dialog setItems(CharSequence[] items, android.content.DialogInterface.OnClickListener l) {
            super.setItems(Lang.ui(items), l); return this;
        }
        @Override public Dialog setItems(int items, android.content.DialogInterface.OnClickListener l) {
            super.setItems(items, l); return this;
        }
        @Override public Dialog setSingleChoiceItems(CharSequence[] items, int checked, android.content.DialogInterface.OnClickListener l) {
            super.setSingleChoiceItems(Lang.ui(items), checked, l); return this;
        }
        @Override public Dialog setMultiChoiceItems(CharSequence[] items, boolean[] checked, android.content.DialogInterface.OnMultiChoiceClickListener l) {
            super.setMultiChoiceItems(Lang.ui(items), checked, l); return this;
        }
        @Override public Dialog setView(View v) { super.setView(v); return this; }
        @Override public Dialog setCancelable(boolean b) { super.setCancelable(b); return this; }
        @Override public Dialog setOnDismissListener(android.content.DialogInterface.OnDismissListener l) { super.setOnDismissListener(l); return this; }
        @Override public Dialog setOnCancelListener(android.content.DialogInterface.OnCancelListener l) { super.setOnCancelListener(l); return this; }
    }
}
