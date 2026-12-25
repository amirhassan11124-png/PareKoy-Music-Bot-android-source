package com.parekoy.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.TypedArray;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.widget.Toast;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.parekoy.bot.ParekoyBot;
import com.parekoy.bot.YtDlpUpdater;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The main screen (0.6), laid out like the TeamTalk app's server list and the Python
 * Parekoy window: New Server at the top, then the saved servers one per row.
 *
 * - Tap a server to start it; it then reads "Gokbu — Running". Tap it again to stop it,
 *   like Enter or double-click on the Python version's Saved Servers list.
 * - Long-press a server (TalkBack: double-tap and hold) for Start or Stop, Edit, Log and
 *   Delete. The same four are TalkBack custom actions on every server row.
 * - About and Update yt-dlp sit at the very bottom. The credit shows only in About.
 */
public class MainActivity extends Activity implements BotManager.Listener {

    /** 1.9: screens follow the language picked in More options (else the phone's). */
    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private BotManager manager;
    private LinearLayout list;
    private TextView emptyView;
    private Button stopAllButton;
    private LinearLayout batteryBox;
    private LinearLayout storageBox;
    private Button moreButton;
    private Button newServerButton;
    /** The servers an export is writing, while the phone's file picker is open. */
    private ArrayList<String> pendingExport;
    static final int REQ_IMPORT_TT = 11;
    static final int REQ_EXPORT_TT = 12;
    static final int REQ_IMPORT_COOKIES = 13;
    private List<ServerProfile> profiles = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();

    /** One saved server's row: the name with its state, and a detail line under it. */
    private static final class Row {
        ServerProfile p;
        LinearLayout view;
        TextView title;
        TextView status;   // 1.5: Running / Stopped / Connecting... in words, with a symbol and colour
        TextView detail;
        boolean running;
    }

    /** 1.5: "2 of 5 servers running", above the list. */
    private TextView summary;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        shownLang = Lang.code(this);
        manager = BotManager.get(this);
        manager.addYtDlpPrompt(ytDlpPromptListener);   // 2.11: the update prompt, if one is out
        setTitle(R.string.app_name);

        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);

        // The list scrolls; About and Update yt-dlp stay at the very bottom.
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, Ui.dp(this, 12));
        scroll.addView(content);
        screen.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int side = Ui.dp(this, 20);          // 2.15 Slate: 20 dp side margins
        list.setPadding(side, Ui.dp(this, 8), side, 0);
        list.setContentDescription(getString(R.string.servers_list));
        list.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                // TalkBack says "list, N items" and "item 2 of N", like on a real list.
                info.setClassName("android.widget.ListView");
                info.setCollectionInfo(AccessibilityNodeInfo.CollectionInfo.obtain(1 + rows.size(), 1, false));
            }
        });
        content.addView(list);

        emptyView = Ui.text(this, getString(R.string.no_servers));
        int pad = Ui.dp(this, 20);
        emptyView.setPadding(pad, Ui.dp(this, 8), pad, 0);
        content.addView(emptyView);

        LinearLayout extras = new LinearLayout(this);
        extras.setOrientation(LinearLayout.VERTICAL);
        extras.setPadding(pad, 0, pad, 0);
        content.addView(extras);

        stopAllButton = Ui.button(this, getString(R.string.stop_all_servers), null, v -> {
            manager.stopAll();
            v.announceForAccessibility(getString(R.string.stop_all_servers));
        });
        stopAllButton.setLayoutParams(Ui.wide(this, 12));
        extras.addView(stopAllButton);

        // Setup the bot needs; each box goes away once it's done.
        batteryBox = Ui.card(this);
        batteryBox.addView(Ui.text(this, getString(R.string.battery_hint)));
        batteryBox.addView(Ui.button(this, getString(R.string.battery), null, v -> askBattery()));
        extras.addView(batteryBox);

        storageBox = Ui.card(this);
        storageBox.addView(Ui.text(this, getString(R.string.storage_hint)));
        storageBox.addView(Ui.button(this, getString(R.string.storage), null, v -> askStorage()));
        extras.addView(storageBox);

        extrasBox = new LinearLayout(this);
        extrasBox.setOrientation(LinearLayout.VERTICAL);
        extrasBox.setLayoutParams(Ui.wide(this, 16));
        extras.addView(extrasBox);
        refreshExtras();

        // Bottom bar: About, and Update yt-dlp beside it.
        View divider = new View(this);
        divider.setBackgroundColor(Ui.LINE);   // 2.15: was 1.24:1 on white
        screen.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Ui.CARD);
        int bp = Ui.dp(this, 10);
        bar.setPadding(bp, bp / 2, bp, bp / 2);
        Button about = Ui.textButton(this, getString(R.string.about), v -> showAbout());
        Button update = Ui.textButton(this, getString(R.string.update_ytdlp), v -> showUpdate());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(about, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        half2.leftMargin = bp;
        bar.addView(update, half2);
        screen.addView(bar);

        setContentView(screen);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        // First run: make the Parekoy folder, and ask once for the access a shared folder needs
        Storage.playlistDir(this);
        boolean storageAsked = false;   // 1.9.3: then the memory note waits for the next start
        if (!Storage.hasAccess(this) && !getPreferences(MODE_PRIVATE).getBoolean("asked_storage", false)) {
            storageAsked = true;
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked_storage", true).apply();
            new Ui.Dialog(this)
                    .setTitle(R.string.storage)
                    .setMessage(R.string.storage_hint)
                    .setPositiveButton(R.string.allow, (d, w) -> askStorage())
                    .setNegativeButton(R.string.not_now, null)
                    .show();
        }
        // 1.1: a crash report from last time, and the servers the phone closed in the background
        try {
            File report = CrashLog.pending(this);   // a Java crash, written as it happened
            if (report != null) showCrash(report);
            else checkExitRecords();
        } catch (Throwable e) {
            manager.appLog("Couldn't check for a crash report: " + e);
        }
        // 1.9.3: a phone with 4 GB or less: how many bots it can run (once per app version)
        // (not over the storage question or a crash report: one dialog at a time for TalkBack)
        if (savedInstanceState == null && crashDialog == null && !storageAsked) maybeShowRamNote();
        if (savedInstanceState == null && manager.runningCount() == 0 && !BgStore.running(this).isEmpty()) {
            Ui.toast(this, R.string.restoring, Toast.LENGTH_SHORT).show();
            BotService.restore(this);
        }
    }

    // ---------------------------------------------------------------- 1.9.3: phone memory

    /** For the tests. */
    AlertDialog ramDialog;

    /** The memory note: shown once per app version, on a phone with 4 GB or less. */
    void maybeShowRamNote() {
        if (!LowRam.warns()) return;
        int ver = 0;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Throwable ignored) { }
        android.content.SharedPreferences sp = getPreferences(MODE_PRIVATE);
        if (sp.getInt("ram_note_version", 0) == ver) return;
        sp.edit().putInt("ram_note_version", ver).apply();
        String msg = getString(R.string.ram_note, LowRam.gbText(LowRam.boxGb), LowRam.suggestedBots());
        if (LowRam.lean) msg += "\n\n" + getString(R.string.ram_note_lean);
        ramDialog = new Ui.Dialog(this)
                .setTitle(R.string.ram_title)
                .setMessage(msg)
                .setPositiveButton(R.string.ok, null)
                .show();
        focusMessage(ramDialog);
    }

    /** TalkBack and Jieshuo start on the dialog's message, then OK is one swipe away. */
    static void focusMessage(AlertDialog d) {
        try {
            final View m = d.findViewById(android.R.id.message);
            if (m != null) m.postDelayed(() -> m.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null), 300);
        } catch (Throwable ignored) { }
    }

    /** Starting one more bot than the phone can safely run: a short note, never a block. */
    private String tooManyNote(boolean wasRunning) {
        if (wasRunning || !LowRam.warns()) return null;
        int n = LowRam.suggestedBots();
        if (n <= 0 || manager.runningCount() + 1 <= n) return null;
        return getString(R.string.ram_too_many, n);
    }

    // ---------------------------------------------------------------- 1.1: crash report, background running

    /** For the tests. */
    AlertDialog crashDialog, backgroundDialog;
    static volatile Thread exitCheck;
    /** 1.9.6: the language this screen was built in. */
    String shownLang;

    /**
     * 1.8: Android's records of how the app ended (a native crash, "not responding") are read off
     * the main thread: the crash record can be big and slow to read on a slow phone, and the
     * screen shouldn't wait for it. A new report is offered when it's ready.
     */
    private void checkExitRecords() {
        final android.content.Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                CrashLog.checkLastExit(app);
            } catch (Throwable e) {
                manager.appLog("Couldn't check for a crash report: " + e);
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || crashDialog != null) return;
                File report = CrashLog.pending(this);
                if (report != null) showCrash(report);
            });
        }, "parekoy-exit-check");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        exitCheck = t;
        t.start();
    }

    void showCrash(final File report) {
        CrashLog.clearPending(this); // offered once
        crashDialog = new Ui.Dialog(this)
                .setTitle(R.string.crash_title)
                .setMessage(getString(R.string.crash_message, report.getAbsolutePath()))
                .setPositiveButton(R.string.crash_share, (d, w) -> shareCrash(report))
                .setNeutralButton(R.string.crash_show, (d, w) -> message(report.getName(), CrashLog.read(report)))
                .setNegativeButton(R.string.close, null)
                .show();
    }

    private void shareCrash(File report) {
        String text = CrashLog.read(report);
        if (text.length() > 60000) text = text.substring(0, 60000) + "\n[cut short; the whole report is in " + report.getAbsolutePath() + "]";
        Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.crash_share_subject) + " - " + Build.MANUFACTURER + " " + Build.MODEL)
                .putExtra(Intent.EXTRA_TEXT, text);
        if (!Phones.start(this, Intent.createChooser(i, getString(R.string.crash_share_subject)))) {
            message(report.getName(), text);
        }
    }

    /** Battery optimization and the phone maker's own auto-start / background settings. */
    void showBackground() {
        AlertDialog.Builder b = new Ui.Dialog(this)
                .setTitle(R.string.background_running)
                .setMessage(Phones.tips(this))
                .setNegativeButton(R.string.bg_later, null);
        if (!Phones.batteryUnrestricted(this)) b.setPositiveButton(R.string.bg_allow_battery, (d, w) -> askBattery());
        else b.setPositiveButton(R.string.bg_open_app_info, (d, w) -> Phones.openAppInfo(this));
        b.setNeutralButton(Phones.hasAutoStartScreen() ? R.string.bg_open_autostart : R.string.bg_open_app_info,
                (d, w) -> { if (Phones.hasAutoStartScreen()) Phones.openAutoStart(this); else Phones.openAppInfo(this); });
        backgroundDialog = b.show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 1.9.6: a restore can change the app's language while this screen is in the background
        if (shownLang != null && !shownLang.equals(Lang.code(this))) { recreate(); return; }
        manager.addListener(this);
        buildList();
        refresh();
        refreshExtras();
        AppUpdater.onResume(this);       // 1.4: back from "Install unknown apps"
        AppUpdater.checkOnStart(this);   // 1.4: once per launch, quiet unless there's a newer version
    }

    @Override
    protected void onPause() {
        manager.removeListener(this);
        super.onPause();
    }

    @Override public void changed() { refresh(); }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 2) refresh();
    }

    // ---------------------------------------------------------------- the list

    private void buildList() {
        profiles = ServerStore.load(this);
        list.removeAllViews();
        rows.clear();

        // 2.15: New Server and More options are real buttons across the top of the main screen, so
        // neither is hidden behind a menu and both are obvious at a glance. Same order, same words,
        // same place in the focus order (New Server first, More options right after it).
        newServerButton = Ui.primaryButton(this, getString(R.string.new_server),
                v -> startActivity(new Intent(this, ServerEditActivity.class)));
        newServerButton.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCollectionItemInfo(AccessibilityNodeInfo.CollectionItemInfo.obtain(0, 1, 0, 1, false));
            }
        });
        moreButton = Ui.outlinedButton(this, getString(R.string.more_options), v -> showMoreOptions());
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        top.addView(newServerButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = Ui.dp(this, 8);
        top.addView(moreButton, mlp);
        list.addView(top);
        summary = new TextView(this);
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        summary.setTypeface(Typeface.DEFAULT_BOLD);
        summary.setTextColor(Ui.HELP);
        summary.setLetterSpacing(0.02f);
        summary.setPadding(Ui.dp(this, 2), Ui.dp(this, 18), Ui.dp(this, 2), Ui.dp(this, 6));
        summary.setTag(R.id.keep_color, Boolean.TRUE);
        summary.setVisibility(profiles.isEmpty() ? View.GONE : View.VISIBLE);
        list.addView(summary);

        for (int i = 0; i < profiles.size(); i++) {
            final ServerProfile p = profiles.get(i);
            final Row r = new Row();
            r.p = p;
            r.view = rowView();
            r.title = rowTitle();
            r.status = new TextView(this);
            r.status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            r.status.setTypeface(Typeface.DEFAULT_BOLD);
            r.status.setTag(R.id.keep_color, Boolean.TRUE);
            r.detail = new TextView(this);
            r.detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            r.detail.setTextColor(Ui.HELP);
            r.detail.setPadding(0, Ui.dp(this, 6), 0, 0);
            // 2.15 Slate: the name and its state on one line, the address under them.
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(r.title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = Ui.dp(this, 10);
            head.addView(r.status, slp);
            r.view.addView(head);
            r.view.addView(r.detail);
            r.view.setLongClickable(true);
            r.view.setOnClickListener(v -> toggle(p));
            r.view.setOnLongClickListener(v -> { showMenu(p); return true; });
            final int index = i + 1;
            r.view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    boolean on = manager.isRunning(p.id);
                    info.setCollectionItemInfo(AccessibilityNodeInfo.CollectionItemInfo.obtain(index, 1, 0, 1, false));
                    // "Double-tap to start" / "Double-tap to stop", "double-tap and hold for options"
                    info.addAction(new AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,
                            getString(on ? R.string.stop : R.string.start)));
                    info.addAction(new AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            getString(R.string.options)));
                    info.addAction(new AccessibilityAction(R.id.action_start_stop,
                            getString(on ? R.string.stop : R.string.start)));
                    info.addAction(new AccessibilityAction(R.id.action_edit, getString(R.string.edit)));
                    info.addAction(new AccessibilityAction(R.id.action_log, getString(R.string.log_action)));
                    info.addAction(new AccessibilityAction(R.id.action_delete, getString(R.string.delete)));
                }

                @Override
                public boolean performAccessibilityAction(View host, int action, Bundle args) {
                    if (action == R.id.action_start_stop) { toggle(p); return true; }
                    if (action == R.id.action_edit) { edit(p); return true; }
                    if (action == R.id.action_log) { showLog(p); return true; }
                    if (action == R.id.action_delete) { confirmDelete(p); return true; }
                    return super.performAccessibilityAction(host, action, args);
                }
            });
            rows.add(r);
            list.addView(r.view);
        }
        emptyView.setVisibility(profiles.isEmpty() ? View.VISIBLE : View.GONE);
        Ui.polish(list); // 1.5: dark text, 48 dp buttons
    }

    private LinearLayout rowView() {
        // 2.15 Slate: each server is its own white card, so the list reads as blocks, not lines.
        LinearLayout v = Ui.card(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setMinimumHeight(Ui.dp(this, 64));
        v.setClickable(true);
        v.setFocusable(true);
        TypedArray a = obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackground});
        android.graphics.drawable.Drawable press = a.getDrawable(0);
        a.recycle();
        if (press != null) v.setForeground(press);   // keeps the card, adds the touch feedback
        return v;
    }

    private TextView rowTitle() {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Ui.TEXT);
        t.setLetterSpacing(-0.005f);
        return t;
    }

    private View divider() {
        View d = new View(this);
        d.setBackgroundColor(Ui.LINE);   // 2.15: was 1.15:1 on white
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
        lp.leftMargin = Ui.dp(this, 16);
        d.setLayoutParams(lp);
        d.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return d;
    }

    private void refresh() {
        int runningNow = 0;
        for (Row r : rows) {
            ServerProfile p = r.p;
            boolean on = manager.isRunning(p.id);
            String state = manager.state(p.id);
            String address = p.address();
            String spokenAddress = getString(R.string.desc_address, p.host, p.tcpPort)
                    + (p.udpPort != p.tcpPort ? getString(R.string.desc_udp, p.udpPort) : "");
            // 1.5: the status in words on its own line, with a symbol and a colour as extra cues
            // (never the colour alone); TalkBack reads the same words.
            String word;
            String mark;
            int color;
            String detail;
            String spokenDetail;
            if (on) {
                if (state.startsWith("Stopping")) { word = getString(R.string.st_stopping); mark = "\u25A0"; color = Ui.GREY; }
                else if (state.startsWith("Reconnecting")) { word = getString(R.string.st_reconnecting); mark = "\u21BB"; color = Ui.AMBER; }
                else if (state.startsWith("Connecting") || state.startsWith("Starting")) { word = getString(R.string.st_connecting); mark = "\u25D0"; color = Ui.AMBER; }
                else { word = getString(R.string.st_running); mark = "\u25CF"; color = Ui.GREEN; runningNow++; }
                String where = state.startsWith("Running in ") ? Lang.fmt("In {0}", state.substring("Running in ".length())) : Lang.ui(state);
                detail = where.equals(word) || state.startsWith("Starting") ? address : where;
                spokenDetail = detail.equals(address) ? spokenAddress : detail;
            } else {
                word = getString(R.string.st_stopped);
                boolean error = state.startsWith("Stopped:");
                mark = error ? "\u26A0" : "\u25CB";
                color = error ? Ui.RED : Ui.GREY;
                if (error) word = Lang.ui(state);
                detail = address;
                spokenDetail = spokenAddress;
            }
            setIfChanged(r.title, p.title());
            setIfChanged(r.status, mark + "  " + word);
            if (r.status.getCurrentTextColor() != color) {
                // 2.15 Slate: the words stay, and they now sit on a soft tint of the same state.
                int tint = color == Ui.GREEN ? Ui.PILL_GREEN
                        : color == Ui.AMBER ? Ui.PILL_AMBER
                        : color == Ui.RED ? Ui.PILL_RED : Ui.PILL_GREY;
                Ui.pill(r.status, color, tint);
            }
            setIfChanged(r.detail, detail);
            String desc = getString(R.string.desc_row, p.title(), word, spokenDetail);
            if (!desc.contentEquals(r.view.getContentDescription() == null ? "" : r.view.getContentDescription())) {
                r.view.setContentDescription(desc);
            }
            r.running = on;
        }
        if (summary != null) {
            String sm = getString(R.string.running_summary, runningNow, rows.size());
            setIfChanged(summary, sm);
            summary.setTextColor(runningNow > 0 ? Ui.GREEN : Ui.HELP);
        }
        stopAllButton.setVisibility(manager.runningCount() > 1 ? View.VISIBLE : View.GONE);
        batteryBox.setVisibility(ignoringBattery() ? View.GONE : View.VISIBLE);
        storageBox.setVisibility(Storage.hasAccess(this) ? View.GONE : View.VISIBLE);
    }

    /** 2.15: the installed app's version name, e.g. 2.15. */
    static String appVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return ParekoyBot.version();
        }
    }

    private static void setIfChanged(TextView t, String s) {
        if (!s.contentEquals(t.getText())) t.setText(s);
    }

    // ---------------------------------------------------------------- actions

    private Row rowFor(ServerProfile p) {
        for (Row r : rows) if (r.p.id.equals(p.id)) return r;
        return null;
    }

    private void toggle(ServerProfile p) {
        Row r = rowFor(p);
        if (manager.isRunning(p.id)) {
            manager.stop(p.id);
            if (r != null) r.view.announceForAccessibility(getString(R.string.stopped_announce, p.title()));
        } else {
            String tooMany = tooManyNote(false);   // 1.9.3
            BotService.startBot(this, p.id);
            String said = getString(R.string.started_announce, p.title());
            if (r != null) r.view.announceForAccessibility(tooMany == null ? said : said + ". " + tooMany);
            if (tooMany != null) {
                android.view.accessibility.AccessibilityManager am =
                        (android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
                // with a screen reader the announcement above says it; without one, a toast shows it
                if (am == null || !am.isTouchExplorationEnabled()) Ui.toast(this, tooMany, Toast.LENGTH_LONG).show();
            }
            // 1.1: the first Start on a phone that still optimizes battery shows how to keep the bot running
            if (!BgStore.tipShown(this) && !Phones.batteryUnrestricted(this)) {
                BgStore.setTipShown(this);
                showBackground();
            }
        }
        refresh();
    }

    private void edit(ServerProfile p) {
        startActivity(new Intent(this, ServerEditActivity.class).putExtra(ServerEditActivity.EXTRA_ID, p.id));
    }

    private void showLog(ServerProfile p) {
        startActivity(new Intent(this, LogActivity.class).putExtra(LogActivity.EXTRA_SERVER, p.title()));
    }

    // ---------------------------------------------------------------- 0.11: More options

    /** For the tests. */
    AlertDialog moreDialog;

    /** More options: Import/Export, (0.12) Setup Equalizer, and (0.22) Merge Server (Bridge) next to it. */
    void showMoreOptions() {
        String[] items = {getString(R.string.import_export), getString(R.string.setup_equalizer),
                getString(R.string.merge_server), getString(R.string.import_cookies),
                getString(R.string.background_running), getString(R.string.proxy),
                getString(R.string.ahangify_account), getString(R.string.gemini_key), getString(R.string.check_updates),
                getString(R.string.language), getString(R.string.backup_restore)};
        moreDialog = new Ui.Dialog(this)
                .setTitle(R.string.more_options)
                .setItems(items, (d, which) -> {
                    if (which == 0) showImportExport();
                    else if (which == 1) startActivity(new Intent(this, EqualizerActivity.class));
                    else if (which == 2) Extras.openMerge(this);   // 0.22: next to Setup Equalizer
                    else if (which == 3) pickCookiesFile();         // 0.26: Python's Import cookies.txt
                    else if (which == 4) showBackground();          // 1.1: battery and auto-start help
                    else if (which == 5) startActivity(new Intent(this, ProxyActivity.class));    // 1.4
                    else if (which == 6) startActivity(new Intent(this, AhangifyActivity.class)); // 1.4
                    else if (which == 7) startActivity(new Intent(this, GeminiKeyActivity.class)); // 1.8
                    else if (which == 8) AppUpdater.checkNow(this); // 1.4
                    else if (which == 9) showLanguage();            // 1.9
                    else startActivity(new Intent(this, BackupActivity.class)); // 1.9.6
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** For the tests. */
    AlertDialog languageDialog;

    /** 1.9: Language. 1.9.1: English (built in) and each translation file in Parekoy/language;
     *  no "Phone language" any more. */
    void showLanguage() {
        Lang.loadFolder(this);   // a file just copied in shows up
        final String[] codes = Lang.codes();
        String[] items = new String[codes.length];
        String cur = Lang.code(this);
        int sel = 0;
        for (int i = 0; i < codes.length; i++) {
            items[i] = Lang.name(codes[i]);
            if (codes[i].equals(cur)) sel = i;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 4), p, 0);
        java.io.File dir = Lang.folder(this);
        box.addView(Ui.text(this, getString(R.string.language_folder_help, dir == null ? "Parekoy/language" : dir.getPath())));
        languageDialog = new Ui.Dialog(this)
                .setTitle(R.string.language)
                .setSingleChoiceItems(items, sel, (d, which) -> {
                    d.dismiss();
                    String code = codes[which];
                    Lang.choose(this, code);   // reads the file again, also when it's the same language
                    recreate();   // every screen opened from now on is in the new language
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        languageDialog.setView(box);
        languageDialog.show();
    }

    /** Import/Export: Import .tt file, Export .tt file. */
    void showImportExport() {
        String[] items = {getString(R.string.import_tt), getString(R.string.export_tt)};
        new Ui.Dialog(this)
                .setTitle(R.string.import_export)
                .setItems(items, (d, which) -> {
                    if (which == 0) pickImportFile(); else chooseExport();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void pickImportFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // .tt has no file type of its own on Android, so every file is shown.
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_IMPORT_TT);
        } catch (android.content.ActivityNotFoundException e) {
            message(getString(R.string.import_title_none), getString(R.string.no_file_picker));
        }
    }

    /** 0.26: Python's on_import_cookies: pick a cookies.txt (Netscape format). */
    private void pickCookiesFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");   // a .txt can come as text/plain or as no type at all
        try {
            startActivityForResult(i, REQ_IMPORT_COOKIES);
        } catch (android.content.ActivityNotFoundException e) {
            message(getString(R.string.cookies_error_title), getString(R.string.no_file_picker));
        }
    }

    /** Copies the cookies.txt into the app's private storage, in place of the old one. */
    void importCookies(Uri uri) {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("the file could not be opened");
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
                if (buf.size() > CookiesTxt.MAX_BYTES) throw new java.io.IOException(getString(R.string.cookies_too_big));
            }
            String text = CookiesTxt.normalize(buf.toByteArray());
            if (text == null) throw new java.io.IOException(getString(R.string.cookies_not_netscape));
            CookiesTxt.save(CookiesTxt.file(this), text);
            message(getString(R.string.cookies_ok_title), getString(R.string.cookies_ok, CookiesTxt.count(text)));
        } catch (Exception e) {
            message(getString(R.string.cookies_error_title), getString(R.string.cookies_error, String.valueOf(e.getMessage())));
        }
    }

    /** Export: all servers in one file (like the Python version), or one server. */
    void chooseExport() {
        final List<ServerProfile> all = ServerStore.load(this);
        if (all.isEmpty()) {
            message(getString(R.string.export_tt), getString(R.string.export_none));  // Python's wording
            return;
        }
        String[] items = new String[all.size() + 1];
        items[0] = getString(R.string.export_all, all.size());
        for (int i = 0; i < all.size(); i++) items[i + 1] = all.get(i).title();
        new Ui.Dialog(this)
                .setTitle(R.string.export_which)
                .setItems(items, (d, which) -> {
                    ArrayList<String> ids = new ArrayList<>();
                    String name;
                    if (which == 0) {
                        for (ServerProfile p : all) ids.add(p.id);
                        name = "servers.tt";
                    } else {
                        ServerProfile p = all.get(which - 1);
                        ids.add(p.id);
                        name = TtFile.fileName(p);
                    }
                    pickExportFile(ids, name);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void pickExportFile(ArrayList<String> ids, String name) {
        pendingExport = ids;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/octet-stream");   // keeps the .tt name as it is
        i.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_EXPORT_TT);
        } catch (android.content.ActivityNotFoundException e) {
            pendingExport = null;
            message(getString(R.string.export_error_title), getString(R.string.no_file_picker));
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (code == REQ_IMPORT_COOKIES) {
            if (uri != null) importCookies(uri);
            return;
        }
        if (code != REQ_IMPORT_TT && code != REQ_EXPORT_TT) return;
        if (code == REQ_IMPORT_TT) {
            if (uri != null) importTt(uri);
        } else {
            ArrayList<String> ids = pendingExport;
            pendingExport = null;
            if (uri != null && ids != null) exportTt(uri, ids);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (pendingExport != null) out.putStringArrayList("pendingExport", pendingExport);
    }

    @Override
    protected void onRestoreInstanceState(Bundle in) {
        super.onRestoreInstanceState(in);
        if (pendingExport == null) pendingExport = in.getStringArrayList("pendingExport");
    }

    /** Python import_tt_file: each new host becomes a saved server; then one message says how it went. */
    void importTt(Uri uri) {
        byte[] bytes;
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("the file can't be opened");
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 4 * 1024 * 1024) throw new java.io.IOException("the file is too big for a .tt file");
            }
            bytes = bo.toByteArray();
        } catch (Exception e) {
            message(getString(R.string.import_title_none), getString(R.string.import_read_error,
                    e.getMessage() == null ? e.toString() : e.getMessage()));
            return;
        }
        TtFile.Result r = TtFile.read(bytes, ServerStore.load(this));
        if (r.error != null) {
            message(getString(R.string.import_title_none), r.error);
            return;
        }
        for (ServerProfile p : r.added) ServerStore.put(this, p);
        buildList();
        refresh();
        StringBuilder msg = new StringBuilder(getString(R.string.import_count, r.added.size()));
        if (!r.notes.isEmpty()) {
            msg.append("\n");
            for (String note : r.notes) msg.append("\n").append(Lang.ui(note));   // 1.9
        }
        message(getString(r.added.isEmpty() ? R.string.import_title_none : R.string.import_title_ok), msg.toString());
    }

    void exportTt(Uri uri, List<String> ids) {
        List<ServerProfile> chosen = new ArrayList<>();
        for (ServerProfile p : ServerStore.load(this)) if (ids.contains(p.id)) chosen.add(p);
        if (chosen.isEmpty()) {
            message(getString(R.string.export_tt), getString(R.string.export_none));
            return;
        }
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new java.io.IOException("the file can't be written");
            out.write(TtFile.write(chosen).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            message(getString(R.string.export_error_title), getString(R.string.export_error,
                    e.getMessage() == null ? e.toString() : e.getMessage()));
            return;
        }
        String where = displayName(uri);
        message(getString(R.string.export_title_ok), getString(R.string.export_count, chosen.size())
                + (where == null ? "" : "\n\n" + getString(R.string.export_saved_to, where)));
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return uri.getLastPathSegment();
    }

    private void message(String title, String text) {
        new Ui.Dialog(this)
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton(R.string.ok, null)
                .show();
    }

    /** Long press: Start or Stop, Edit, Log, Delete. */
    private void showMenu(final ServerProfile p) {
        final boolean on = manager.isRunning(p.id);
        String[] items = {
                getString(on ? R.string.stop : R.string.start),
                getString(R.string.edit),
                getString(R.string.log_action),
                getString(R.string.delete)};
        new Ui.Dialog(this)
                .setTitle(p.title())
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: toggle(p); break;
                        case 1: edit(p); break;
                        case 2: showLog(p); break;
                        default: confirmDelete(p); break;
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmDelete(final ServerProfile p) {
        final boolean on = manager.isRunning(p.id);
        String msg = getString(R.string.delete_message);
        if (on) msg = getString(R.string.delete_running, p.title()) + " " + msg;
        new Ui.Dialog(this)
                .setTitle(getString(R.string.delete_title, p.title()))
                .setMessage(msg)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    if (manager.isRunning(p.id)) manager.stop(p.id);
                    ServerStore.delete(this, p.id);
                    buildList();
                    refresh();
                    list.announceForAccessibility(getString(R.string.deleted_announce, p.title()));
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------- Exit (Back)

    /** How the app process ends after Yes; the screen tests swap it out. */
    static Runnable exitProcess = () -> android.os.Process.killProcess(android.os.Process.myPid());
    AlertDialog exitDialog;
    private boolean exiting;
    int minimized; // how many times Minimize was pressed (screen tests)

    /** Back (button or gesture) on the server list asks before leaving. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        showExitDialog();
    }

    void showExitDialog() {
        if (exiting || (exitDialog != null && exitDialog.isShowing())) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 8), pad, Ui.dp(this, 8));
        final AlertDialog[] d = new AlertDialog[1];
        Button yes = Ui.button(this, getString(R.string.exit_yes), null, v -> { d[0].dismiss(); exitApp(); });
        Button no = Ui.button(this, getString(R.string.exit_no), null, v -> d[0].dismiss());
        Button min = Ui.button(this, getString(R.string.exit_minimize), null, v -> { d[0].dismiss(); minimized++; moveTaskToBack(true); });
        yes.setId(R.id.exit_yes);
        no.setId(R.id.exit_no);
        min.setId(R.id.exit_minimize);
        for (Button b : new Button[]{yes, no, min}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(this, 6);
            b.setMinHeight(Ui.dp(this, 48));
            box.addView(b, lp);
        }
        d[0] = new Ui.Dialog(this)
                .setTitle(R.string.exit_question)
                .setView(box)
                .setCancelable(true) // Back again, or a tap outside: same as No
                .create();
        exitDialog = d[0];
        d[0].show();
        // TalkBack reads the window title when the dialog opens: make it the question
        if (d[0].getWindow() != null) d[0].getWindow().setTitle(getString(R.string.exit_question));
    }

    /** Yes: stop every bot cleanly (log out, disconnect, yt-dlp, the foreground service),
     *  then close the app. */
    private void exitApp() {
        exiting = true;
        final AlertDialog wait = new Ui.Dialog(this)
                .setTitle(R.string.app_name)
                .setMessage(R.string.exiting)
                .setCancelable(false)
                .create();
        wait.show();
        list.announceForAccessibility(getString(R.string.exiting));
        new Thread(() -> {
            manager.exitAll(8000);
            runOnUiThread(() -> {
                if (wait.isShowing()) wait.dismiss();
                finishAndRemoveTask();
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(exitProcess, 400);
            });
        }, "parekoy-exit").start();
    }

    // ---------------------------------------------------------------- 2.11: yt-dlp update prompt

    /** For the tests. */
    AlertDialog ytDlpPrompt;
    private boolean ytDlpPromptShown;

    private final BotManager.YtDlpPrompt ytDlpPromptListener = this::ytDlpUpdateAvailable;

    @Override
    protected void onDestroy() {
        manager.removeYtDlpPrompt(ytDlpPromptListener);
        super.onDestroy();
    }

    /**
     * 2.11: opening the app asks GitHub which yt-dlp the user's channel has, and when it is newer
     * than the one on the phone this asks whether to update. Update now runs the updater that is
     * already on the Update yt-dlp screen; Later closes it and the next start asks again.
     */
    void ytDlpUpdateAvailable(String installed, String newest, YtDlpUpdater.Channel channel) {
        if (isFinishing() || ytDlpPromptShown) return;
        if (ytDlpPrompt != null && ytDlpPrompt.isShowing()) return;
        // One dialog at a time: a crash report or the memory note has the screen.
        if (crashDialog != null && crashDialog.isShowing()) return;
        if (ramDialog != null && ramDialog.isShowing()) return;
        ytDlpPromptShown = true;
        String ch = getString(channel == YtDlpUpdater.Channel.NIGHTLY ? R.string.ytdlp_nightly : R.string.ytdlp_stable);
        ytDlpPrompt = new Ui.Dialog(this)
                .setTitle(R.string.ytdlp_new_title)
                .setMessage(getString(R.string.ytdlp_new_message, installed, newest, ch))
                .setPositiveButton(R.string.ytdlp_update_now, (d, w) -> showUpdate())
                .setNegativeButton(R.string.ytdlp_later, null)
                .show();
        focusMessage(ytDlpPrompt);
    }

    // ---------------------------------------------------------------- About

    private void showAbout() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, Ui.dp(this, 8));
        sv.addView(box);
        TextView text = Ui.text(this, getString(R.string.about_text));
        box.addView(text);
        // 2.15: the app's own version, the one the launcher and the update check use, so the About
        // screen can never show a stale number again.
        TextView version = Ui.text(this, getString(R.string.version_line, appVersion(this)));
        version.setId(R.id.about_version);
        box.addView(version);
        // 2.9: where the source code is, next to the version. One focus stop, underlined, 48 dp,
        // and a spoken label that says what it opens: a bare URL reads as gibberish in TalkBack.
        TextView source = Ui.text(this, getString(R.string.about_source));
        source.setTextColor(Ui.LINK);
        source.setPaintFlags(source.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        source.setFocusable(true);
        source.setClickable(true);
        source.setMinHeight(Ui.dp(this, 48));
        source.setGravity(Gravity.CENTER_VERTICAL);
        source.setContentDescription(getString(R.string.about_source_desc));
        source.setLayoutParams(Ui.wide(this, 4));
        source.setOnClickListener(v -> openSource());
        box.addView(source);
        TextView credits = Ui.text(this, getString(R.string.credits));
        credits.setTypeface(Typeface.DEFAULT_BOLD);
        credits.setLayoutParams(Ui.wide(this, 16));
        box.addView(credits);
        AlertDialog[] dlg = new AlertDialog[1];
        Extras.TapCounter taps = new Extras.TapCounter(() -> Extras.askPassword(this, () -> {
            if (dlg[0] != null) dlg[0].dismiss();
            refreshExtras();
        }));
        aboutTaps = taps;
        // every line answers a tap the same way, so the version line doesn't stand out
        text.setOnClickListener(v -> { });
        version.setOnClickListener(v -> taps.tap());
        credits.setOnClickListener(v -> { });
        dlg[0] = new Ui.Dialog(this)
                .setTitle(R.string.about_title)
                .setView(sv)
                .setPositiveButton(R.string.close, null)
                .setOnDismissListener(d -> taps.reset())
                .show();
    }

    /** For the tests. */
    Extras.TapCounter aboutTaps;

    /** 2.9: the source code link on the About screen. */
    static final String SOURCE_URL = "https://github.com/Walter0506/PareKoy-Music-Bot-android-source";

    private void openSource() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL)));
        } catch (Exception e) {
            Ui.toast(this, getString(R.string.about_source_no_browser), Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- 0.21 extras (hidden until unlocked)

    private LinearLayout extrasBox;

    private void refreshExtras() {
        if (extrasBox == null) return;
        extrasBox.removeAllViews();
        if (Extras.listenUnlocked(this))
            extrasBox.addView(Ui.button(this, "Premium Feature", null,
                    v -> startActivity(new android.content.Intent(this, ListenActivity.class))));
        // 0.22: Merge Server (Bridge) is in More options now, not here
        extrasBox.setVisibility(extrasBox.getChildCount() > 0 ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------- Update yt-dlp

    private boolean updating;

    private void showUpdate() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, Ui.dp(this, 8));
        final TextView version = Ui.text(this, installedLine(manager.knownYtDlpVersion()));
        box.addView(version);
        // 1.9.1: the update channel, Stable or Nightly. TalkBack and Jieshuo read the group's label,
        // then each choice with "selected" / "not selected".
        final TextView chLabel = Ui.text(this, getString(R.string.ytdlp_channel_label));
        chLabel.setLayoutParams(Ui.wide(this, 12));
        box.addView(chLabel);
        final android.widget.RadioGroup group = new android.widget.RadioGroup(this);
        group.setOrientation(android.widget.RadioGroup.VERTICAL);
        group.setContentDescription(getString(R.string.ytdlp_channel_label));
        final android.widget.RadioButton stable = new android.widget.RadioButton(this);
        stable.setId(View.generateViewId());
        stable.setText(getString(R.string.ytdlp_channel_stable));
        stable.setMinHeight(Ui.dp(this, 48));
        final android.widget.RadioButton nightly = new android.widget.RadioButton(this);
        nightly.setId(View.generateViewId());
        nightly.setText(getString(R.string.ytdlp_channel_nightly));
        nightly.setMinHeight(Ui.dp(this, 48));
        group.addView(stable);
        group.addView(nightly);
        group.check(manager.ytDlpChannel() == YtDlpUpdater.Channel.NIGHTLY ? nightly.getId() : stable.getId());
        box.addView(group);
        final TextView status = Ui.text(this, "");
        status.setLayoutParams(Ui.wide(this, 12));
        // TalkBack reads each new status line by itself.
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(status);
        final Button check = Ui.button(this, getString(R.string.ytdlp_check_now), null, null);
        check.setLayoutParams(Ui.wide(this, 8));
        box.addView(check);
        ytDlpStable = stable;
        ytDlpNightly = nightly;
        ytDlpCheck = check;
        final AlertDialog dialog = new Ui.Dialog(this)
                .setTitle(R.string.update_ytdlp)
                .setView(box)
                .setPositiveButton(R.string.close, null)
                .show();
        final Runnable run = () -> runYtDlpUpdate(dialog, version, status);
        check.setOnClickListener(v -> run.run());
        group.setOnCheckedChangeListener((g, id) -> {
            YtDlpUpdater.Channel c = id == nightly.getId() ? YtDlpUpdater.Channel.NIGHTLY : YtDlpUpdater.Channel.STABLE;
            if (c == manager.ytDlpChannel()) return;
            manager.setYtDlpChannel(c);
            status.setText(getString(c == YtDlpUpdater.Channel.NIGHTLY ? R.string.ytdlp_channel_now_nightly
                    : R.string.ytdlp_channel_now_stable));
            run.run();
        });
        run.run();
    }

    /** For the tests. */
    android.widget.RadioButton ytDlpStable, ytDlpNightly;
    Button ytDlpCheck;

    /** "Installed yt-dlp: 2025.11.12.232901 (Nightly)". */
    private String installedLine(String v) {
        if (v == null) return getString(R.string.ytdlp_installed_unknown);
        YtDlpUpdater.Channel c = YtDlpUpdater.channelOf(v);
        return getString(R.string.ytdlp_installed_channel, v, getString(c == YtDlpUpdater.Channel.NIGHTLY
                ? R.string.ytdlp_nightly : R.string.ytdlp_stable));
    }

    private void runYtDlpUpdate(final AlertDialog dialog, final TextView version, final TextView status) {
        if (!online()) {
            status.setText(getString(R.string.ytdlp_offline));
            return;
        }
        if (updating) {
            status.setText(getString(R.string.ytdlp_busy));
            return;
        }
        updating = true;
        status.setText(getString(R.string.ytdlp_checking));
        manager.updateYtDlp(new BotManager.UpdateListener() {
            @Override public void progress(String line) {
                status.setText(line);
            }

            @Override public void done(YtDlpUpdater.Outcome o, boolean restarted, int runningBots) {
                updating = false;
                String now = o.kind == YtDlpUpdater.Kind.UPDATED || o.kind == YtDlpUpdater.Kind.UP_TO_DATE ? o.to : o.from;
                if (now != null) version.setText(installedLine(now));
                String msg = o.kind == YtDlpUpdater.Kind.NO_INTERNET ? getString(R.string.ytdlp_offline)
                        : o.message(Lang::fmt, getString(o.channel == YtDlpUpdater.Channel.NIGHTLY
                                ? R.string.ytdlp_nightly : R.string.ytdlp_stable));
                if (o.kind == YtDlpUpdater.Kind.UPDATED) {
                    if (restarted) msg += " " + getString(R.string.ytdlp_restarted);
                    else if (runningBots > 0) msg += " " + getString(R.string.ytdlp_restart_servers);
                    else msg += " " + getString(R.string.ytdlp_next_start);
                }
                status.setText(msg);
                if (!dialog.isShowing()) {
                    Ui.toast(MainActivity.this, msg, android.widget.Toast.LENGTH_LONG).show();
                }
                // the channel changed while this check ran: check again on the new one
                if (o.channel != manager.ytDlpChannel() && dialog.isShowing()) runYtDlpUpdate(dialog, version, status);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private boolean online() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return true;
        NetworkInfo n = cm.getActiveNetworkInfo();
        return n != null && n.isConnected();
    }

    // ---------------------------------------------------------------- setup

    private void askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            // 1.1: a phone without one of these screens used to close the app here
            if (!Phones.start(this, new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())))
                    && !Phones.start(this, new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))) {
                Phones.openAppInfo(this);
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE}, 2);
        }
    }

    private boolean ignoringBattery() {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void askBattery() {
        Phones.askBattery(this); // 1.1: never closes the app when the phone lacks the screen
    }
}
