package com.parekoy.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 1.5: the screens for low-vision users, at the phone's largest font (200%) on a narrow screen
 * (the largest display size: 320 dp wide). Every text box has a visible label tied to it, check
 * boxes say On or Off, text is dark on white (7:1 or more), buttons and boxes are 48 dp tall,
 * nothing is cut off or pushed off the side, and the long screens scroll. It saves a picture of
 * each screen in app/build/a11y-shots. Runs on the computer (Robolectric), not a phone.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w320dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class Access15Test {

    private Context ctx;
    private ServerProfile gokbu;

    @Before
    public void setUp() throws Exception {
        RuntimeEnvironment.setFontScale(2.0f); // Android 14's largest font size
        ctx = ApplicationProvider.getApplicationContext();
        java.nio.file.Path ext = java.nio.file.Files.createTempDirectory("sdcard");
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(ext);
        gokbu = new ServerProfile();
        gokbu.name = "Gokbu Music Lounge";
        gokbu.host = "gokbu.example.net";
        gokbu.tcpPort = 10333;
        gokbu.udpPort = 10333;
        gokbu.motd = "Welcome to the lounge";
        ServerStore.put(ctx, gokbu);
        ServerProfile home = new ServerProfile();
        home.name = "my home";
        home.host = "blindtechno.com";
        home.tcpPort = 1602;
        home.udpPort = 1602;
        ServerStore.put(ctx, home);
        ctx.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().putBoolean("asked_storage", true).apply();
        Field f = BotManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
        MainActivity.exitProcess = () -> { };
    }

    // ---- helpers ----

    private static void collect(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        out.add(v);
        if (v instanceof ViewGroup && !(v instanceof android.widget.AdapterView)) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    private static double lum(int c) {
        double[] ch = {Color.red(c) / 255.0, Color.green(c) / 255.0, Color.blue(c) / 255.0};
        for (int i = 0; i < 3; i++) ch[i] = ch[i] <= 0.03928 ? ch[i] / 12.92 : Math.pow((ch[i] + 0.055) / 1.055, 2.4);
        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
    }

    static double contrast(int fg, int bg) {
        double a = lum(fg) + 0.05, b = lum(bg) + 0.05;
        return Math.max(a, b) / Math.min(a, b);
    }

    private float dp(float v) { return v * ctx.getResources().getDisplayMetrics().density; }

    /** Lays the screen out at the narrow width, checks it, saves a picture. Returns the problems. */
    private List<String> check(Activity a, String name, boolean mustScroll) throws Exception {
        ShadowLooper.idleMainLooper();
        View root = a.getWindow().getDecorView();
        int w = ctx.getResources().getDisplayMetrics().widthPixels;
        int h = ctx.getResources().getDisplayMetrics().heightPixels;
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, w, h);
        List<View> all = new ArrayList<>();
        collect(root.findViewById(android.R.id.content), all); // the screen itself, not the system title bar
        List<String> bad = new ArrayList<>();
        boolean scrolls = false;
        Set<String> spoken = new HashSet<>();
        float scale = ctx.getResources().getConfiguration().fontScale;
        assertEquals(2.0f, scale, 0.01f);
        for (View v : all) {
            if (v instanceof ScrollView) scrolls = true;
            // nothing pushed off the right side
            int[] at = new int[2];
            v.getLocationInWindow(at);
            if (v.getWidth() > 0 && at[0] + v.getWidth() > w + 1 && !(v.getParent() instanceof android.widget.HorizontalScrollView))
                bad.add(name + ": off the side: " + desc(v));
            if (v instanceof EditText) {
                EditText e = (EditText) v;
                String l = Ui.labelOf(e);
                if (l == null || l.isEmpty()) bad.add(name + ": text box with no visible label: " + desc(v));
                if (e.getContentDescription() != null) bad.add(name + ": text box has a TalkBack name as well as its label (read twice): " + desc(v));
                if (e.getHeight() < dp(48) - 1) bad.add(name + ": text box under 48 dp: " + desc(v));
                // 2.16: against the colour the box is actually drawn on, not against white
                if (Contrast.ratio(e) < 7) bad.add(name + ": low contrast text box: " + desc(v));
                if (Ui.contrast(e.getCurrentHintTextColor(), Contrast.backgroundOf(v)) < 4.5)
                    bad.add(name + ": low contrast hint: " + desc(v));
            } else if (v instanceof CompoundButton) {
                String t = ((TextView) v).getText().toString();
                if (v instanceof CheckBox && !(t.endsWith("On") || t.endsWith("Off"))) bad.add(name + ": check box without On/Off: " + t);
                if (v instanceof CheckBox && !t.endsWith(((CheckBox) v).isChecked() ? "On" : "Off")) bad.add(name + ": check box says the wrong state: " + t);
                if (v.getHeight() < dp(48) - 1) bad.add(name + ": under 48 dp: " + t);
            } else if (v instanceof Button) {
                if (v.getHeight() < dp(48) - 1) bad.add(name + ": button under 48 dp: " + ((Button) v).getText());
            }
            if (v instanceof TextView && !(v instanceof EditText)) {
                TextView t = (TextView) v;
                CharSequence s = t.getText();
                if (s == null || s.length() == 0) continue;
                // sizes in sp: at 200% the text is twice its sp size; 14 sp at least
                // (Android 14 grows big text less than small text at 200%, so compare in pixels)
                float min = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.9f, ctx.getResources().getDisplayMetrics());
                if (t.getTextSize() < min) bad.add(name + ": text under 14 sp: " + s + " (" + t.getTextSize() + " px < " + min + ")");
                if (!(v instanceof Button) && Contrast.ratio(t) < 7)
                    bad.add(name + ": contrast " + String.format("%.1f", Contrast.ratio(t)) + ":1: " + s);
                // cut off: the text needs more lines than the box shows, or is ellipsized
                android.text.Layout lay = t.getLayout();
                if (lay != null && t.getHeight() > 0) {
                    int need = lay.getHeight() + t.getCompoundPaddingTop() + t.getCompoundPaddingBottom();
                    if (need > t.getHeight() + 2) bad.add(name + ": cut off (" + need + " > " + t.getHeight() + "): " + s);
                    for (int i = 0; i < lay.getLineCount(); i++)
                        if (lay.getEllipsisCount(i) > 0) bad.add(name + ": shortened with ...: " + s);
                }
            }
            CharSequence cd = v.getContentDescription();
            if (cd != null && v.isImportantForAccessibility() && (v.isFocusable() || v.isClickable())) {
                if (!spoken.add(cd.toString() + "@" + System.identityHashCode(v.getParent()))) bad.add(name + ": read twice: " + cd);
            }
        }
        if (mustScroll && !scrolls) bad.add(name + ": doesn't scroll");
        shot(root, name);
        return bad;
    }

    private static String desc(View v) {
        String l = v instanceof EditText ? Ui.labelOf(v) : null;
        return v.getClass().getSimpleName() + (l != null ? " '" + l + "'" : "")
                + (v instanceof TextView ? " \"" + ((TextView) v).getText() + "\"" : "");
    }

    /** Draws the whole screen, the part scrolled out of view too, into a PNG. */
    private void shot(View root, String name) throws Exception {
        ScrollView sv = null;
        List<View> all = new ArrayList<>();
        collect(root, all);
        for (View v : all) if (v instanceof ScrollView) { sv = (ScrollView) v; break; }
        View draw = sv != null ? sv.getChildAt(0) : root;
        int w = Math.max(1, draw.getWidth()), h = Math.max(1, draw.getHeight());
        Bitmap b = Bitmap.createBitmap(w, Math.min(h, 20000), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.WHITE);
        draw.draw(c);
        File dir = new File("build/a11y-shots");
        dir.mkdirs();
        try (FileOutputStream o = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        }
        System.out.println("SHOT " + name + " " + w + "x" + h);
    }

    private static void assertNone(List<String> bad) {
        for (String s : bad) System.out.println("PROBLEM " + s);
        assertTrue(bad.size() + " problems, first: " + (bad.isEmpty() ? "" : bad.get(0)), bad.isEmpty());
    }

    // ---- the screens ----

    @Test
    public void editServer_everyBoxHasAVisibleLabelAndHelp() throws Exception {
        Intent i = new Intent(ctx, ServerEditActivity.class).putExtra(ServerEditActivity.EXTRA_ID, gokbu.id);
        ServerEditActivity e = Robolectric.buildActivity(ServerEditActivity.class, i).setup().get();
        List<String> bad = check(e, "edit-server", true);
        List<View> all = new ArrayList<>();
        collect(e.getWindow().getDecorView(), all);
        List<String> labels = new ArrayList<>();
        for (View v : all) if (v instanceof EditText) labels.add(Ui.labelOf(v));
        System.out.println("EDIT SERVER LABELS: " + labels);
        assertEquals(List.of("Server name", "Host or IP", "TCP port", "UDP port", "Nickname", "Username", "Password",
                "MOTD (welcome message)", "Status message", "Channel", "Channel password", "Volume", "Bot admins"), labels);
        List<String> texts = new ArrayList<>();
        for (View v : all) if (v instanceof TextView && !(v instanceof EditText)) texts.add(((TextView) v).getText().toString());
        assertTrue(texts.contains("TCP port, usually 10333."));
        assertTrue(texts.contains("Encrypted:  Off"));
        assertTrue(texts.contains("Gender"));
        // the label stays while typing (it's not a hint)
        for (View v : all) if (v instanceof EditText && "Host or IP".equals(Ui.labelOf(v))) ((EditText) v).setText("x.example.org");
        assertTrue(texts.contains("Host or IP"));
        // the check boxes (encrypted; 1.9.1: send replies to the channel) say their state in words
        List<String> boxes = new ArrayList<>();
        for (View v : all) if (v instanceof CheckBox) {
            String name = String.valueOf(v.getContentDescription());
            boxes.add(name);
            boolean was = ((CheckBox) v).isChecked();
            ((CheckBox) v).setChecked(true);
            assertEquals(name + ":  On", ((CheckBox) v).getText().toString());
            ((CheckBox) v).setChecked(false);
            assertEquals(name + ":  Off", ((CheckBox) v).getText().toString());
            ((CheckBox) v).setChecked(was);
        }
        assertEquals(List.of("Encrypted", "Send replies to the channel"), boxes);
        assertNone(bad);
    }

    @Test
    public void newServer() throws Exception {
        ServerEditActivity e = Robolectric.buildActivity(ServerEditActivity.class).setup().get();
        assertNone(check(e, "new-server", true));
    }

    @Test
    public void serverListShowsWhichAreRunning() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        List<String> bad = check(a, "server-list", true);
        List<View> all = new ArrayList<>();
        collect(a.getWindow().getDecorView(), all);
        List<String> texts = new ArrayList<>();
        for (View v : all) if (v instanceof TextView) texts.add(((TextView) v).getText().toString());
        System.out.println("MAIN TEXTS: " + texts);
        assertTrue(texts.contains("0 of 2 servers running"));
        assertTrue(texts.contains("Gokbu Music Lounge"));
        assertTrue(texts.contains("\u25CB  Stopped"));
        assertTrue(texts.contains("gokbu.example.net:10333"));
        assertNone(bad);
    }

    @Test
    public void proxyScreen() throws Exception {
        ProxyActivity p = Robolectric.buildActivity(ProxyActivity.class).setup().get();
        List<String> bad = check(p, "proxy", true);
        List<View> all = new ArrayList<>();
        collect(p.getWindow().getDecorView(), all);
        List<String> labels = new ArrayList<>();
        for (View v : all) if (v instanceof EditText) labels.add(Ui.labelOf(v));
        System.out.println("PROXY LABELS: " + labels);
        assertEquals(4, labels.size());
        assertNone(bad);
    }

    @Test
    public void ahangifyScreen() throws Exception {
        AhangifyActivity p = Robolectric.buildActivity(AhangifyActivity.class).setup().get();
        assertNone(check(p, "ahangify", true));
    }

    static String labelFor(android.app.Activity a, View v) {
        StringBuilder b = new StringBuilder();
        java.util.ArrayDeque<View> q = new java.util.ArrayDeque<>();
        q.add(a.getWindow().getDecorView());
        while (!q.isEmpty()) {
            View x = q.poll();
            if (x instanceof android.widget.TextView && x.getLabelFor() == v.getId() && v.getId() != View.NO_ID) b.append(((android.widget.TextView) x).getText());
            if (x instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) x).getChildCount(); i++) q.add(((android.view.ViewGroup) x).getChildAt(i));
        }
        return b.toString();
    }

    @Test
    public void equalizerScreen() throws Exception {
        EqualizerActivity p = Robolectric.buildActivity(EqualizerActivity.class).setup().get();
        assertNone(check(p, "equalizer", true));
    }

    @Test
    public void listenAndMergeScreens() throws Exception {
        ListenActivity l = Robolectric.buildActivity(ListenActivity.class).setup().get();
        l.controls.setVisibility(View.VISIBLE);
        List<String> bad = check(l, "listen", true);
        MergeActivity m = Robolectric.buildActivity(MergeActivity.class).setup().get();
        m.controls.setVisibility(View.VISIBLE);
        bad.addAll(check(m, "merge", true));
        assertNone(bad);
    }
}
