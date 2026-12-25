package com.parekoy.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 2.15: renders the app's real screens to PNGs, so the look can be checked without a phone. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RenderShotsTest {

    static final int W = 822, H = 1782;
    private Context ctx;
    private ServerProfile gokbu, home;
    private final List<String> failed = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        ctx = ApplicationProvider.getApplicationContext();
        java.nio.file.Path ext = java.nio.file.Files.createTempDirectory("sdcard");
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(ext);
        gokbu = new ServerProfile();
        gokbu.name = "Gokbu";
        gokbu.host = "gokbu.example.net";
        gokbu.tcpPort = 1666;
        gokbu.udpPort = 1666;
        ServerStore.put(ctx, gokbu);
        home = new ServerProfile();
        home.name = "my home";
        home.host = "blindtechno.com";
        home.tcpPort = 1602;
        home.udpPort = 1602;
        ServerStore.put(ctx, home);
        ctx.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().putBoolean("asked_storage", true).apply();
        Field f = BotManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
        Extras.runningForTest = null;
    }

    // ---------------------------------------------------------------- rendering

    static Bitmap render(View v) {
        v.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, W, H);
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(0xFFF5F6F8);
        v.draw(c);
        return bmp;
    }

    /** 2.15: the contrast of every piece of text on the screen, from the view tree that drew it. */
    static void contrastReport(String screen, View root) {
        List<View> all = new ArrayList<>();
        collect(root, all);
        double min = 99;
        String worst = "";
        int n = 0;
        for (View v : all) {
            if (!(v instanceof android.widget.TextView)) continue;
            if (v.getVisibility() != View.VISIBLE) continue;
            CharSequence t = ((android.widget.TextView) v).getText();
            if (t == null || t.length() == 0) continue;
            int fg = ((android.widget.TextView) v).getCurrentTextColor();
            int bg = backgroundOf(v);
            double c = Ui.contrast(fg, bg);
            n++;
            if (c < min) { min = c; worst = t.toString(); }
            if (c < 3) System.out.println("LOW " + screen + " " + String.format(java.util.Locale.ENGLISH, "%.2f", c)
                    + ":1 fg=" + Integer.toHexString(fg) + " bg=" + Integer.toHexString(bg)
                    + " class=" + v.getClass().getSimpleName() + " \"" + t + "\"");
        }
        System.out.println("CONTRAST " + screen + " min=" + String.format(java.util.Locale.ENGLISH, "%.2f", min)
                + ":1 on " + n + " pieces of text, lowest: \"" + worst + "\"");
    }

    static int backgroundOf(View v) { return Contrast.backgroundOf(v); }

    static Integer colorOf(android.graphics.drawable.Drawable d) { return Contrast.colorOf(d); }

    static void save(Bitmap b, String name) throws Exception {
        File out = new File("/tmp/shots/" + name + ".png");
        out.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(out)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        }
        System.out.println("SHOT " + name);
    }

    void shot(String name, android.app.Activity a) {
        try {
            ShadowLooper.idleMainLooper();
            save(render(a.getWindow().getDecorView()), name);
            contrastReport(name, a.getWindow().getDecorView());
        } catch (Throwable t) {
            failed.add(name + ": " + t);
            System.out.println("FAILED " + name + ": " + t);
        }
    }

    void shotDialog(String name, Bitmap base, AlertDialog d) {
        try {
            View v = d.getWindow().getDecorView();
            v.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.AT_MOST));
            int w = Math.max(1, v.getMeasuredWidth()), h = Math.max(1, v.getMeasuredHeight());
            v.layout(0, 0, w, h);
            Bitmap out = base.copy(Bitmap.Config.ARGB_8888, true);
            Canvas c = new Canvas(out);
            c.drawColor(0x990B1220);
            c.save();
            c.translate((W - w) / 2f, (H - h) / 2f);
            v.draw(c);
            c.restore();
            save(out, name);
            contrastReport(name, d.getWindow().getDecorView());
        } catch (Throwable t) {
            failed.add(name + ": " + t);
            System.out.println("FAILED " + name + ": " + t);
        }
    }

    MainActivity openMain() {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        ShadowLooper.idleMainLooper();
        while (Shadows.shadowOf(a).getNextStartedActivity() != null) { }
        return a;
    }

    void pretendRunning(MainActivity a, ServerProfile p, String state) throws Exception {
        BotManager m = BotManager.get(ctx);
        Class<?> runningClass = null;
        for (Class<?> c : BotManager.class.getDeclaredClasses()) if (c.getSimpleName().equals("Running")) runningClass = c;
        Object running = null;
        for (Constructor<?> k : runningClass.getDeclaredConstructors()) {
            k.setAccessible(true);
            Class<?>[] ps = k.getParameterTypes();
            Object[] args = new Object[ps.length];
            for (int i = 0; i < ps.length; i++) {
                if (ps[i] == BotManager.class) args[i] = m;
                else if (ps[i] == ServerProfile.class) args[i] = p;
            }
            running = k.newInstance(args);
        }
        Field rf = BotManager.class.getDeclaredField("running");
        rf.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> map = (Map<String, Object>) rf.get(m);
        map.put(p.id, running);
        Field sf = BotManager.class.getDeclaredField("lastState");
        sf.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, String> st = (Map<String, String>) sf.get(m);
        st.put(p.id, state);
        a.changed();
    }

    // ---------------------------------------------------------------- screens

    @Test
    public void mainScreen() {
        MainActivity a = openMain();
        shot("g-main", a);
    }

    @Test
    public void mainScreenRunning() throws Exception {
        MainActivity a = openMain();
        pretendRunning(a, gokbu, "Running in /Music/ on gokbu.example.net \u2014 Ezra Band - Walang Iba");
        ShadowLooper.idleMainLooper();
        shot("g-main-running", a);
    }

    @Test
    public void moreOptionsDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        a.showMoreOptions();
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-more-options", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void importExportDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        a.showMoreOptions();
        ShadowLooper.idleMainLooper();
        Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog()).clickOnItem(0);
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-import-export", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void languageDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        a.showMoreOptions();
        ShadowLooper.idleMainLooper();
        Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog()).clickOnItem(9);
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-language", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void aboutDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        call(a, "showAbout");
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-about", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void updateDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        call(a, "showUpdate");
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-update", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void serverMenuDialog() {
        MainActivity a = openMain();
        Bitmap base = render(a.getWindow().getDecorView());
        View row = null;
        List<View> all = new ArrayList<>();
        collect(a.getWindow().getDecorView(), all);
        for (View v : all) {
            CharSequence d = v.getContentDescription();
            if (d != null && d.toString().startsWith("Gokbu,")) { row = v; break; }
        }
        if (row == null) { failed.add("dialog-server-menu: row not found"); return; }
        row.performLongClick();
        ShadowLooper.idleMainLooper();
        shotDialog("g-dialog-server-menu", base, (AlertDialog) ShadowAlertDialog.getLatestDialog());
    }

    static void call(Object o, String method) {
        try {
            java.lang.reflect.Method m = o.getClass().getDeclaredMethod(method);
            m.setAccessible(true);
            m.invoke(o);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void collect(View v, List<View> out) {
        out.add(v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    @Test
    public void newServerForm() {
        Intent i = new Intent(ctx, ServerEditActivity.class);
        ServerEditActivity a = Robolectric.buildActivity(ServerEditActivity.class, i).setup().get();
        shot("g-form-new-server", a);
    }

    @Test
    public void editServerForm() {
        Intent i = new Intent(ctx, ServerEditActivity.class).putExtra(ServerEditActivity.EXTRA_ID, gokbu.id);
        ServerEditActivity a = Robolectric.buildActivity(ServerEditActivity.class, i).setup().get();
        shot("g-form-edit-server", a);
    }

    @Test
    public void equalizer() {
        shot("g-screen-equalizer", Robolectric.buildActivity(EqualizerActivity.class).setup().get());
    }

    @Test
    public void log() {
        Intent i = new Intent(ctx, LogActivity.class).putExtra(LogActivity.EXTRA_SERVER, "Gokbu");
        shot("g-screen-log", Robolectric.buildActivity(LogActivity.class, i).setup().get());
    }

    @Test
    public void merge() {
        shot("g-screen-merge", Robolectric.buildActivity(MergeActivity.class).setup().get());
    }

    @Test
    public void proxy() {
        shot("g-screen-proxy", Robolectric.buildActivity(ProxyActivity.class).setup().get());
    }

    @Test
    public void gemini() {
        shot("g-screen-gemini", Robolectric.buildActivity(GeminiKeyActivity.class).setup().get());
    }

    @Test
    public void ahangify() {
        shot("g-screen-ahangify", Robolectric.buildActivity(AhangifyActivity.class).setup().get());
    }

    @Test
    public void backup() {
        shot("g-screen-backup", Robolectric.buildActivity(BackupActivity.class).setup().get());
    }

    @Test
    public void listen() {
        shot("g-screen-listen", Robolectric.buildActivity(ListenActivity.class).setup().get());
    }

    @Test
    public void serverView() {
        shot("g-screen-server-view", Robolectric.buildActivity(ServerViewActivity.class).setup().get());
    }

    @Test
    public void report() {
        System.out.println("RENDER FAILURES: " + failed);
    }
}
