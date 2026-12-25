package com.parekoy.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks the 0.6 main screen the way a TalkBack user meets it: what each row says, the
 * order focus moves in, the custom actions, the long-press menu, Delete's confirmation,
 * About, and Update yt-dlp without internet. Runs on the computer (Robolectric), not a phone.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MainScreenTest {

    private Context ctx;
    private ServerProfile gokbu;
    private ServerProfile home;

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
        // Skip the one-time storage question so it doesn't sit over the screen.
        ctx.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().putBoolean("asked_storage", true).apply();
        // Fresh BotManager for each test.
        Field f = BotManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
    }

    private MainActivity open() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        return c.get();
    }

    /** Views TalkBack would stop on, in the order it moves through them. */
    private static void spoken(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof android.widget.ScrollView) { // a scrolling container, not a stop
            spoken(((ViewGroup) v).getChildAt(0), out);
            return;
        }
        boolean speaks = v.isImportantForAccessibility()
                && (v.isClickable() || v.isFocusable() || v.getContentDescription() != null
                || (v instanceof TextView && ((TextView) v).getText().length() > 0));
        if (speaks && (v.isClickable() || v.isFocusable() || !(v instanceof ViewGroup))) {
            out.add(v);
            if (v.isClickable() || v.isFocusable()) return; // its children are read as part of it
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) spoken(g.getChildAt(i), out);
        }
    }

    private static String say(View v) {
        if (v.getContentDescription() != null) return v.getContentDescription().toString();
        return v instanceof TextView ? ((TextView) v).getText().toString() : v.toString();
    }

    private List<View> focusOrder(MainActivity a) {
        List<View> out = new ArrayList<>();
        spoken(a.getWindow().getDecorView().findViewById(android.R.id.content), out);
        return out;
    }

    private static List<String> texts(View v) {
        List<String> out = new ArrayList<>();
        if (v instanceof TextView) out.add(((TextView) v).getText().toString());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) out.addAll(texts(g.getChildAt(i)));
        }
        return out;
    }

    private View rowFor(MainActivity a, String name) {
        for (View v : focusOrder(a)) if (say(v).startsWith(name + ",")) return v;
        return null;
    }

    @Test
    public void serverListComesFirst_thenAboutAndUpdate() {
        MainActivity a = open();
        List<View> order = focusOrder(a);
        List<String> said = new ArrayList<>();
        for (View v : order) said.add(say(v));
        System.out.println("FOCUS ORDER (battery and storage boxes show until allowed):");
        for (String s : said) System.out.println("  " + s);
        assertEquals("New Server", said.get(0));
        assertEquals("More options", said.get(1));   // 0.11: right after New Server
        assertEquals("0 of 2 servers running", said.get(2)); // 1.5: the summary above the list
        assertTrue(said.get(3).startsWith("Gokbu, Stopped. gokbu.example.net, port 1666"));
        assertTrue(said.get(4).startsWith("my home, Stopped. blindtechno.com, port 1602"));
        assertEquals("About", said.get(said.size() - 2));
        assertEquals("Update yt-dlp", said.get(said.size() - 1));
        // The credit is not on the main screen.
        for (String t : texts(a.getWindow().getDecorView())) assertFalse(t, t.contains("Walter Miles"));
        // Visible row text
        View row = rowFor(a, "Gokbu");
        // 1.5: the status shows in words on its own line, with a symbol
        assertEquals(List.of("Gokbu", "\u25CB  Stopped", "gokbu.example.net:1666"), texts(row));
    }

    @Test
    public void talkBackSeesAListWithActions() {
        MainActivity a = open();
        View row = rowFor(a, "Gokbu");
        AccessibilityNodeInfo info = row.createAccessibilityNodeInfo();
        List<String> actions = new ArrayList<>();
        for (AccessibilityNodeInfo.AccessibilityAction act : info.getActionList()) {
            if (act.getLabel() != null) actions.add(act.getId() + "=" + act.getLabel());
        }
        System.out.println("ROW ACTIONS: " + actions);
        assertTrue(actions.contains(AccessibilityNodeInfo.ACTION_CLICK + "=Start"));
        assertTrue(actions.contains(AccessibilityNodeInfo.ACTION_LONG_CLICK + "=Options"));
        assertTrue(actions.contains(R.id.action_start_stop + "=Start"));
        assertTrue(actions.contains(R.id.action_edit + "=Edit"));
        assertTrue(actions.contains(R.id.action_log + "=Log"));
        assertTrue(actions.contains(R.id.action_delete + "=Delete"));
        assertTrue(info.isClickable());
        assertTrue(info.isLongClickable());
        assertNotNull(info.getCollectionItemInfo());
        assertEquals(1, info.getCollectionItemInfo().getRowIndex());

        AccessibilityNodeInfo listInfo = ((View) row.getParent()).createAccessibilityNodeInfo();
        assertEquals(ListView.class.getName(), listInfo.getClassName().toString());
        assertEquals(3, listInfo.getCollectionInfo().getRowCount());
    }

    @Test
    public void longPressMenu_andDeleteConfirms() {
        MainActivity a = open();
        View row = rowFor(a, "my home");
        assertTrue(row.performLongClick());
        AlertDialog menu = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        ShadowAlertDialog sm = Shadows.shadowOf(menu);
        List<String> items = new ArrayList<>();
        for (CharSequence c : sm.getItems()) items.add(c.toString());
        System.out.println("MENU " + sm.getTitle() + ": " + items);
        assertEquals("my home", sm.getTitle().toString());
        assertEquals(List.of("Start", "Edit", "Log", "Delete"), items);
        menu.dismiss();

        // TalkBack's Delete action asks first.
        assertTrue(row.performAccessibilityAction(R.id.action_delete, null));
        AlertDialog confirm = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        ShadowAlertDialog sc = Shadows.shadowOf(confirm);
        System.out.println("CONFIRM: " + sc.getTitle() + " / " + sc.getMessage());
        assertTrue(sc.getTitle().toString().contains("my home"));
        assertEquals(2, ServerStore.load(ctx).size());
        confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(2, ServerStore.load(ctx).size());

        assertTrue(row.performAccessibilityAction(R.id.action_delete, null));
        confirm = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(1, ServerStore.load(ctx).size());
        assertNull(rowFor(a, "my home"));
        assertNotNull(rowFor(a, "Gokbu"));
    }

    @Test
    public void editActionOpensTheForm() {
        MainActivity a = open();
        assertTrue(rowFor(a, "Gokbu").performAccessibilityAction(R.id.action_edit, null));
        Intent next = Shadows.shadowOf(a).getNextStartedActivity();
        assertEquals(ServerEditActivity.class.getName(), next.getComponent().getClassName());
        assertEquals(gokbu.id, next.getStringExtra(ServerEditActivity.EXTRA_ID));
        assertTrue(rowFor(a, "Gokbu").performAccessibilityAction(R.id.action_log, null));
        next = Shadows.shadowOf(a).getNextStartedActivity();
        assertEquals(LogActivity.class.getName(), next.getComponent().getClassName());
        // New Server row
        assertTrue(focusOrder(a).get(0).performClick());
        next = Shadows.shadowOf(a).getNextStartedActivity();
        assertEquals(ServerEditActivity.class.getName(), next.getComponent().getClassName());
        assertNull(next.getStringExtra(ServerEditActivity.EXTRA_ID));
    }

    @Test
    public void tapStarts_andRunningRowSaysRunning() throws Exception {
        MainActivity a = open();
        View row = rowFor(a, "Gokbu");
        assertTrue(row.performClick());
        Intent svc = Shadows.shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull("tapping a stopped server starts the bot service", svc);
        System.out.println("TAP started service: " + svc.getComponent().getShortClassName() + " " + svc.getExtras());

        // Pretend the bot is now connected (the service would do this on a phone).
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
                else if (ps[i] == ServerProfile.class) args[i] = gokbu;
            }
            running = k.newInstance(args);
        }
        Field rf = BotManager.class.getDeclaredField("running");
        rf.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> map = (Map<String, Object>) rf.get(m);
        map.put(gokbu.id, running);
        Field sf = BotManager.class.getDeclaredField("lastState");
        sf.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, String> st = (Map<String, String>) sf.get(m);
        st.put(gokbu.id, "Running in /Music/ on gokbu.example.net — Ezra Band - Walang Iba");
        a.changed();

        row = rowFor(a, "Gokbu");
        System.out.println("RUNNING ROW SAYS: " + say(row));
        System.out.println("RUNNING ROW SHOWS: " + texts(row));
        assertEquals("Gokbu", texts(row).get(0));
        assertEquals("\u25CF  Running", texts(row).get(1));
        assertEquals("In /Music/ on gokbu.example.net — Ezra Band - Walang Iba", texts(row).get(2));
        // 2.15: the name and the state share the first line now, so the state is the head row's
        // second child; its colour still says Running.
        android.view.ViewGroup head = (android.view.ViewGroup) ((android.view.ViewGroup) row).getChildAt(0);
        assertEquals(Ui.GREEN, ((android.widget.TextView) head.getChildAt(1)).getCurrentTextColor());
        assertTrue(allTexts(a.getWindow().getDecorView()).contains("1 of 2 servers running"));
        assertTrue(say(row).startsWith("Gokbu, Running."));
        AccessibilityNodeInfo info = row.createAccessibilityNodeInfo();
        List<String> actions = new ArrayList<>();
        for (AccessibilityNodeInfo.AccessibilityAction act : info.getActionList()) {
            if (act.getLabel() != null) actions.add(act.getId() + "=" + act.getLabel());
        }
        assertTrue(actions.contains(AccessibilityNodeInfo.ACTION_CLICK + "=Stop"));
        assertTrue(actions.contains(R.id.action_start_stop + "=Stop"));
        row.performLongClick();
        ShadowAlertDialog sm = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        assertEquals("Stop", sm.getItems()[0].toString());
    }

    @Test
    public void aboutShowsTheCredit() {
        MainActivity a = open();
        List<View> order = focusOrder(a);
        order.get(order.size() - 2).performClick();
        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        List<String> t = texts(d.getWindow().getDecorView());
        System.out.println("ABOUT: " + Shadows.shadowOf(d).getTitle() + " " + t);
        boolean credit = false;
        for (String s : t) if (s.equals("Created by Walter Miles the Great.")) credit = true;
        assertTrue(credit);
        // 1.9.22: was pinned to "Version 1.9.8", so it failed on every later build for no reason
        // 2.15: the About screen shows the app's own version now, not the bot core's constant.
        assertTrue(t.toString(), t.contains("Version " + MainActivity.appVersion(ctx)));
    }

    @Test
    public void updateWithoutInternetSaysSo() {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        Shadows.shadowOf(cm).setActiveNetworkInfo(null);
        MainActivity a = open();
        List<View> order = focusOrder(a);
        order.get(order.size() - 1).performClick();
        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        List<String> t = texts(d.getWindow().getDecorView());
        System.out.println("UPDATE OFFLINE: " + t);
        assertTrue(t.contains("Installed yt-dlp version: not checked yet"));
        assertTrue(t.contains("No internet connection. Connect to Wi-Fi or mobile data and try again."));
    }

    @Test
    public void savedServersFrom05CarryOver() {
        // What 0.5 stored: schema 2, empty Channel box (auto follow).
        ctx.getSharedPreferences("parekoy", Context.MODE_PRIVATE).edit().putString("servers",
                "[{\"schema\":2,\"id\":\"abc\",\"name\":\"Gokbu HQ\",\"host\":\"gokbu.example.net\",\"tcpPort\":1666,"
                        + "\"udpPort\":1666,\"encrypted\":false,\"nickname\":\"Parekoy\",\"username\":\"bot\","
                        + "\"password\":\"x\",\"channel\":\"\",\"channelPassword\":\"\",\"volume\":40,\"gender\":4096,\"autoplay\":true}]")
                .commit();
        MainActivity a = open();
        View row = rowFor(a, "Gokbu HQ");
        assertNotNull(row);
        ServerProfile p = ServerStore.get(ctx, "abc");
        assertEquals("", p.channel);
        assertTrue(p.autoplay);
    }

    @Test
    public void buttonsAreBigEnoughToTap() {
        MainActivity a = open();
        for (View v : focusOrder(a)) {
            if (v.isClickable()) {
                int min = Math.max(v.getMinimumHeight(), v.getHeight());
                System.out.println("  height " + min + "px  " + say(v));
            }
        }
        View row = rowFor(a, "Gokbu");
        float density = ctx.getResources().getDisplayMetrics().density;
        assertTrue(row.getMinimumHeight() >= 48 * density);
        // 2.15: New Server is a real button on the main screen now, still first in the focus order
        // and still big enough to tap.
        View first = focusOrder(a).get(0);
        assertTrue(first instanceof Button);
        assertTrue(first.getMinimumHeight() >= 48 * density);
    }

    static List<String> atfProblems(View root) { return atf(root); }

    /** Google's Accessibility Test Framework checks (labels, touch targets, contrast...). */
    private static List<String> atf(View root) {
        com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid h =
                com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
                        .newBuilder(root).build();
        List<String> problems = new ArrayList<>();
        for (com.google.android.apps.common.testing.accessibility.framework.AccessibilityHierarchyCheck c
                : com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
                .getAccessibilityHierarchyChecksForPreset(
                        com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset.LATEST)) {
            for (com.google.android.apps.common.testing.accessibility.framework.AccessibilityHierarchyCheckResult r
                    : c.runCheckOnHierarchy(h)) {
                if (r.getType() == com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType.ERROR
                        || r.getType() == com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType.WARNING) {
                    problems.add(r.getType() + " " + c.getClass().getSimpleName() + ": "
                            + r.getMessage(java.util.Locale.ENGLISH)
                            + (r.getElement() == null ? "" : " [" + r.getElement().getContentDescription() + " / " + r.getElement().getText() + "]"));
                }
            }
        }
        return problems;
    }

    @Test
    public void accessibilityTestFramework() {
        MainActivity a = open();
        List<String> main = atf(a.getWindow().getDecorView());
        System.out.println("ATF main screen: " + main.size() + " problems");
        for (String p : main) System.out.println("  ATF " + p);
        rowFor(a, "Gokbu").performLongClick();
        AlertDialog menu = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        List<String> m = atf(menu.getWindow().getDecorView());
        System.out.println("ATF long-press menu: " + m.size() + " problems");
        for (String p : m) System.out.println("  ATF " + p);
        menu.dismiss();
        List<View> order = focusOrder(a);
        order.get(order.size() - 2).performClick();
        AlertDialog about = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        List<String> ab = atf(about.getWindow().getDecorView());
        System.out.println("ATF About: " + ab.size() + " problems");
        for (String p : ab) System.out.println("  ATF " + p);
    }

    // ------------------------------------------------------------ 0.11: More options

    private View moreOptions(MainActivity a) {
        for (View v : focusOrder(a)) if ("More options".equals(say(v))) return v;
        return null;
    }

    @Test
    public void moreOptionsSitsBesideNewServer() {
        MainActivity a = open();
        View more = moreOptions(a);
        assertNotNull(more);
        assertTrue(more instanceof Button);
        View newRow = focusOrder(a).get(0);
        // Same line as New Server, to its right.
        assertTrue(more.getParent() == newRow.getParent());
        int[] n = new int[2], m = new int[2];
        newRow.getLocationOnScreen(n);
        more.getLocationOnScreen(m);
        System.out.println("NEW SERVER at x=" + n[0] + " w=" + newRow.getWidth() + "; MORE OPTIONS at x=" + m[0] + " w=" + more.getWidth());
        assertTrue(m[0] >= n[0] + newRow.getWidth() - 1);
        float density = ctx.getResources().getDisplayMetrics().density;
        assertTrue(more.getMinimumHeight() >= 48 * density);
        AccessibilityNodeInfo info = more.createAccessibilityNodeInfo();
        System.out.println("MORE OPTIONS node: class=" + info.getClassName() + " clickable=" + info.isClickable());
        assertEquals("android.widget.Button", info.getClassName().toString());
        assertTrue(info.isClickable());
        List<String> problems = atf(a.getWindow().getDecorView());
        System.out.println("ATF with More options: " + problems);
    }

    @Test
    public void moreOptions_importExport_twoChoices() {
        MainActivity a = open();
        assertTrue(moreOptions(a).performClick());
        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        ShadowAlertDialog sd = Shadows.shadowOf(d);
        System.out.println("MORE OPTIONS dialog: " + sd.getTitle() + " " + java.util.Arrays.toString(sd.getItems()));
        assertEquals("More options", sd.getTitle().toString());
        // The whole menu in order, so a missing or reordered entry fails here instead of on the phone.
        // 0.12: Import/Export first, then Setup Equalizer; 0.22: Merge Server (Bridge) right after it;
        // 0.26: Import cookies.txt; 1.1: Background running; 1.4: Proxy, Ahangify account, Check for
        // updates; 1.8: Gemini API key; 1.9: Language; 1.9.6: Backup and Restore.
        String[] expected = {"Import/Export", "Setup Equalizer", "Merge Server (Bridge)", "Import cookies.txt",
                "Background running", "Proxy", "Ahangify account", "Gemini API key", "Check for updates",
                "Language", "Backup and Restore"};
        assertEquals(11, sd.getItems().length);
        for (int i = 0; i < expected.length; i++)
            assertEquals("More options item " + i, expected[i], sd.getItems()[i].toString());
        sd.clickOnItem(0);
        ShadowLooper.idleMainLooper();
        AlertDialog d2 = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        ShadowAlertDialog s2 = Shadows.shadowOf(d2);
        System.out.println("IMPORT/EXPORT dialog: " + s2.getTitle() + " " + java.util.Arrays.toString(s2.getItems()));
        assertEquals("Import/Export", s2.getTitle().toString());
        assertEquals("Import .tt file", s2.getItems()[0].toString());
        assertEquals("Export .tt file", s2.getItems()[1].toString());
        // The list in the dialog is a ListView TalkBack reads item by item, with a Cancel button.
        ListView lv = d2.getListView();
        assertNotNull(lv);
        assertNotNull(d2.getButton(AlertDialog.BUTTON_NEGATIVE));
        // Import opens the phone's file picker.
        s2.clickOnItem(0);
        ShadowLooper.idleMainLooper();
        org.robolectric.shadows.ShadowActivity.IntentForResult ir = Shadows.shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(ir);
        System.out.println("IMPORT picker: " + ir.intent.getAction() + " type=" + ir.intent.getType() + " code=" + ir.requestCode);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, ir.intent.getAction());
        assertEquals(MainActivity.REQ_IMPORT_TT, ir.requestCode);
    }

    @Test
    public void moreOptions_setupEqualizer_opensTheScreen() {
        MainActivity a = open();
        assertTrue(moreOptions(a).performClick());
        ShadowAlertDialog sd = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        assertEquals("Setup Equalizer", sd.getItems()[1].toString());
        sd.clickOnItem(1);
        ShadowLooper.idleMainLooper();
        Intent started = Shadows.shadowOf(a).getNextStartedActivity();
        assertNotNull(started);
        System.out.println("SETUP EQUALIZER opens: " + started.getComponent().getClassName());
        assertEquals(EqualizerActivity.class.getName(), started.getComponent().getClassName());
    }

    // ------------------------------------------------------------ 0.26: Import cookies.txt
    @Test
    public void moreOptions_importCookies_opensPicker() {
        MainActivity a = open();
        assertTrue(moreOptions(a).performClick());
        ShadowAlertDialog sd = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        sd.clickOnItem(3);
        ShadowLooper.idleMainLooper();
        org.robolectric.shadows.ShadowActivity.IntentForResult ir = Shadows.shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(ir);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, ir.intent.getAction());
        assertEquals(MainActivity.REQ_IMPORT_COOKIES, ir.requestCode);
    }

    private String lastMessage() {
        ShadowAlertDialog s = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        return s.getTitle() + " | " + s.getMessage();
    }

    @Test
    public void importCookies_savesPrivately_andChecksTheFile() throws Exception {
        MainActivity a = open();
        java.io.File dest = CookiesTxt.file(a);
        dest.delete();
        // a cookies.txt without the Netscape first line, with CRLF line ends: saved with the line added
        java.io.File good = tmp("cookies.txt", ".youtube.com\tTRUE\t/\tTRUE\t1999999999\tPREF\tf6=1\r\n#HttpOnly_.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tabc\r\n");
        a.importCookies(android.net.Uri.fromFile(good));
        ShadowLooper.idleMainLooper();
        String m = lastMessage();
        System.out.println("COOKIES OK: " + m);
        assertTrue(m.startsWith("Import Successful"));
        assertTrue(m.contains("2 cookies"));
        assertFalse(m.contains("abc"));
        String saved = new String(java.nio.file.Files.readAllBytes(dest.toPath()), "UTF-8");
        assertTrue(saved.startsWith("# Netscape HTTP Cookie File\n"));
        assertFalse(saved.contains("\r"));
        assertTrue(dest.getAbsolutePath().startsWith(a.getNoBackupFilesDir().getAbsolutePath()));
        // not a cookies.txt: refused, and the saved one stays
        java.io.File bad = tmp("x.txt", "hello\nthis is not it\n");
        a.importCookies(android.net.Uri.fromFile(bad));
        ShadowLooper.idleMainLooper();
        m = lastMessage();
        System.out.println("COOKIES BAD: " + m);
        assertTrue(m.startsWith("Import Error"));
        assertEquals(saved, new String(java.nio.file.Files.readAllBytes(dest.toPath()), "UTF-8"));
        // too big
        java.io.File big = java.io.File.createTempFile("big", ".txt");
        java.nio.file.Files.write(big.toPath(), new byte[CookiesTxt.MAX_BYTES + 10]);
        a.importCookies(android.net.Uri.fromFile(big));
        ShadowLooper.idleMainLooper();
        assertTrue(lastMessage().contains("too big"));
        assertEquals(saved, new String(java.nio.file.Files.readAllBytes(dest.toPath()), "UTF-8"));
    }

    private static java.io.File tmp(String name, String content) throws Exception {
        java.io.File f = java.io.File.createTempFile("ttfile", name);
        if (content != null) java.nio.file.Files.write(f.toPath(), content.getBytes("UTF-8"));
        return f;
    }

    @Test
    public void exportOneServer_thenImportIt_roundTrip() throws Exception {
        gokbu.username = "parekoy";
        gokbu.password = "p&ss <word>";
        gokbu.nickname = "Parekoy DJ";
        gokbu.channel = "/Music/";
        gokbu.channelPassword = "ch1";
        gokbu.encrypted = true;
        gokbu.gender = 256;
        ServerStore.put(ctx, gokbu);
        MainActivity a = open();
        a.chooseExport();
        ShadowAlertDialog sd = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("EXPORT WHICH: " + sd.getTitle() + " " + java.util.Arrays.toString(sd.getItems()));
        assertEquals("Export which server?", sd.getTitle().toString());
        assertEquals("All servers in one file (2)", sd.getItems()[0].toString());
        assertEquals("Gokbu", sd.getItems()[1].toString());
        assertEquals("my home", sd.getItems()[2].toString());
        sd.clickOnItem(1);
        ShadowLooper.idleMainLooper();
        org.robolectric.shadows.ShadowActivity.IntentForResult ir = Shadows.shadowOf(a).getNextStartedActivityForResult();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, ir.intent.getAction());
        assertEquals("Gokbu.tt", ir.intent.getStringExtra(Intent.EXTRA_TITLE));
        assertEquals(MainActivity.REQ_EXPORT_TT, ir.requestCode);
        java.io.File out = tmp(".tt", null);
        Shadows.shadowOf(a).receiveResult(ir.intent, android.app.Activity.RESULT_OK,
                new Intent().setData(android.net.Uri.fromFile(out)));
        ShadowLooper.idleMainLooper();
        ShadowAlertDialog done = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("EXPORT DONE: " + done.getTitle() + " / " + done.getMessage());
        assertEquals("Export Successful", done.getTitle().toString());
        assertTrue(done.getMessage().toString().startsWith("1 server(s) exported."));
        String xml = new String(java.nio.file.Files.readAllBytes(out.toPath()), "UTF-8");
        System.out.println("EXPORTED FILE:\n" + xml);
        assertTrue(xml.contains("<address>gokbu.example.net</address>"));
        assertTrue(xml.contains("<password>p&amp;ss &lt;word&gt;</password>"));
        assertFalse(xml.contains("my home"));

        // Delete Gokbu, then import the file back.
        ServerStore.delete(ctx, gokbu.id);
        a.importTt(android.net.Uri.fromFile(out));
        ShadowLooper.idleMainLooper();
        ShadowAlertDialog imp = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("IMPORT DONE: " + imp.getTitle() + " / " + imp.getMessage());
        assertEquals("Import Successful", imp.getTitle().toString());
        assertEquals("1 server(s) imported from the .tt file.", imp.getMessage().toString());
        ServerProfile back = null;
        for (ServerProfile p : ServerStore.load(ctx)) if (p.name.equals("Gokbu")) back = p;
        assertNotNull(back);
        assertEquals("gokbu.example.net", back.host);
        assertEquals(1666, back.tcpPort);
        assertEquals(1666, back.udpPort);
        assertTrue(back.encrypted);
        assertEquals("parekoy", back.username);
        assertEquals("p&ss <word>", back.password);
        assertEquals("Parekoy DJ", back.nickname);
        assertEquals("/Music/", back.channel);
        assertEquals("ch1", back.channelPassword);
        assertEquals(256, back.gender);
        assertNotNull("the imported server shows in the list", rowFor(a, "Gokbu"));

        // Importing the same file again: skipped as a duplicate.
        a.importTt(android.net.Uri.fromFile(out));
        ShadowLooper.idleMainLooper();
        imp = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("IMPORT AGAIN: " + imp.getTitle() + " / " + imp.getMessage());
        assertEquals("Nothing Imported", imp.getTitle().toString());
        assertTrue(imp.getMessage().toString().contains("already exists, skipped (duplicate)."));
        assertEquals(2, ServerStore.load(ctx).size());
    }

    @Test
    public void exportAll_andNothingToExport() throws Exception {
        MainActivity a = open();
        a.chooseExport();
        ShadowAlertDialog sd = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        sd.clickOnItem(0);
        ShadowLooper.idleMainLooper();
        org.robolectric.shadows.ShadowActivity.IntentForResult ir = Shadows.shadowOf(a).getNextStartedActivityForResult();
        assertEquals("servers.tt", ir.intent.getStringExtra(Intent.EXTRA_TITLE));
        java.io.File out = tmp(".tt", null);
        Shadows.shadowOf(a).receiveResult(ir.intent, android.app.Activity.RESULT_OK,
                new Intent().setData(android.net.Uri.fromFile(out)));
        ShadowLooper.idleMainLooper();
        ShadowAlertDialog done = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("EXPORT ALL: " + done.getMessage());
        assertTrue(done.getMessage().toString().startsWith("2 server(s) exported."));
        String xml = new String(java.nio.file.Files.readAllBytes(out.toPath()), "UTF-8");
        assertEquals(2, xml.split("<host>", -1).length - 1);
        // Cancelled picker: nothing happens.
        ServerStore.delete(ctx, gokbu.id);
        ServerStore.delete(ctx, home.id);
        a.chooseExport();
        ShadowAlertDialog none = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("EXPORT NONE: " + none.getTitle() + " / " + none.getMessage());
        assertEquals("There are no saved servers to export yet.", none.getMessage().toString());
    }

    @Test
    public void importBrokenFile_saysWhy() throws Exception {
        MainActivity a = open();
        a.importTt(android.net.Uri.fromFile(tmp(".tt", "this is not xml")));
        ShadowLooper.idleMainLooper();
        ShadowAlertDialog d = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("BROKEN: " + d.getTitle() + " / " + d.getMessage());
        assertEquals("Nothing Imported", d.getTitle().toString());
        assertTrue(d.getMessage().toString().startsWith("Can't parse the file as XML"));
        a.importTt(android.net.Uri.fromFile(tmp(".tt", "<?xml version=\"1.0\"?><teamtalk version=\"5.0\"></teamtalk>")));
        ShadowLooper.idleMainLooper();
        d = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("NO HOST: " + d.getMessage());
        assertTrue(d.getMessage().toString().startsWith("No <host> entry found"));
        assertEquals(2, ServerStore.load(ctx).size());
    }

    private static String resource(String name) throws Exception {
        try (java.io.InputStream in = MainScreenTest.class.getClassLoader().getResourceAsStream(name)) {
            return new String(in.readAllBytes(), "UTF-8");
        }
    }

    /** A file the TeamTalk client's own code wrote (qtTeamTalk generateTTFile, built on Linux). */
    @Test
    public void importTeamTalkMadeFile() throws Exception {
        MainActivity a = open();
        String xml = resource("teamtalk-made.tt");
        assertTrue(xml.contains("<!DOCTYPE teamtalk>"));
        a.importTt(android.net.Uri.fromFile(tmp(".tt", xml)));
        ShadowLooper.idleMainLooper();
        ShadowAlertDialog d = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("TEAMTALK-MADE: " + d.getTitle() + " / " + d.getMessage());
        assertEquals("1 server(s) imported from the .tt file.", d.getMessage().toString());
        ServerProfile p = null;
        for (ServerProfile x : ServerStore.load(ctx)) if (x.name.equals("TeamTalk Made")) p = x;
        assertNotNull(p);
        System.out.println("TEAMTALK-MADE profile: " + p.toJson());
        assertEquals("127.0.0.1", p.host);
        assertEquals(10333, p.tcpPort);
        assertEquals(10334, p.udpPort);
        assertEquals("tester2", p.username);
        assertEquals("pw&<x>", p.password);
        assertEquals("Elle TT", p.nickname);
        assertEquals("/Music/", p.channel);
        assertEquals("chpw", p.channelPassword);
        assertEquals(256, p.gender);
        assertNotNull(rowFor(a, "TeamTalk Made"));
        // The Python PC version's own export (all servers in one file) imports too.
        a.importTt(android.net.Uri.fromFile(tmp(".tt", resource("python-export.tt"))));
        ShadowLooper.idleMainLooper();
        d = Shadows.shadowOf((AlertDialog) ShadowAlertDialog.getLatestDialog());
        System.out.println("PYTHON EXPORT: " + d.getTitle() + " / " + d.getMessage());
        // Its "Home" is blindtechno.com:1602 with no username, the same as "my home", so it's
        // skipped the way Python skips duplicates.
        assertEquals("1 server(s) imported from the .tt file.\n\n'blindtechno.com' (blindtechno.com) \u2014 already exists, skipped (duplicate).",
                d.getMessage().toString());
        assertEquals(4, ServerStore.load(ctx).size());
    }

    /** 1.5: every visible text on a screen. */
    private static List<String> allTexts(View v) {
        List<String> out = new ArrayList<>();
        if (v.getVisibility() != View.VISIBLE) return out;
        if (v instanceof android.widget.TextView && !(v instanceof android.widget.EditText)) out.add(((android.widget.TextView) v).getText().toString());
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) out.addAll(allTexts(g.getChildAt(i)));
        }
        return out;
    }
}
