package com.parekoy.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.parekoy.bot.AppUpdate;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 1.4 auto-updater. On app start (once per launch) and from More options, Check for updates:
 * reads the latest GitHub release (AppUpdate.GITHUB_REPO, 1.9.1), and when a newer version is there, shows its changelog first, then
 * Yes or No. Yes downloads the APK with a progress bar, checks it (the size and SHA-256 when
 * version.json gives them, that it is Parekoy, newer, and signed with the same key as this app),
 * and hands it to Android's installer. No asks again the next time the app opens.
 * A failed check or no network says nothing on start (it's only in the log). The bots keep
 * running the whole time; installing the update is what restarts the app, and saved servers stay.
 */
final class AppUpdater {
    private AppUpdater() { }

    private static boolean checkedThisLaunch;
    private static volatile boolean busy;
    private static volatile boolean downloading;
    private static final int ACTIVE = 0, CANCELLED = 1, HANDOFF = 2;

    /** On app start: quiet unless there's a newer version. */
    static void checkOnStart(Activity a) {
        if (checkedThisLaunch) return;
        checkedThisLaunch = true;
        check(a, false);
    }

    /** From More options: always says what it found. */
    static void checkNow(Activity a) { check(a, true); }

    private static void check(final Activity a, final boolean loud) {
        if (busy || downloading) { if (loud) toast(a, a.getString(R.string.upd_busy)); return; }
        busy = true;
        if (loud) toast(a, a.getString(R.string.upd_checking));
        final Context app = a.getApplicationContext();
        new Thread(() -> {
            try {
                // 2.8: a release may carry one APK per ABI plus a universal one; pick this phone's
                AppUpdate.Info i = AppUpdate.fetchLatest(Build.SUPPORTED_ABIS);
                PackageInfo me = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
                int myCode = Build.VERSION.SDK_INT >= 28 ? (int) me.getLongVersionCode() : me.versionCode;
                boolean newer = AppUpdate.newer(i, me.versionName, myCode);
                log(app, "Update check: " + i.from + " has " + i.version + (i.versionCode > 0 ? " (" + i.versionCode + ")" : "")
                        + "; this app is " + me.versionName + (newer ? " \u2014 newer one found" : " \u2014 up to date")
                        + (i.note.isEmpty() ? "" : " (" + i.note + ")"));
                a.runOnUiThread(() -> {
                    busy = false;
                    if (a.isFinishing() || a.isDestroyed()) return;
                    if (newer) ask(a, i, me.versionName);
                    else if (loud) toast(a, a.getString(R.string.upd_none, me.versionName));
                });
            } catch (AppUpdate.NoRelease e) {
                // 1.9.1: nothing released in the repository yet: the same as up to date
                log(app, "Update check: " + AppUpdate.GITHUB_REPO + " has no release yet \u2014 up to date");
                a.runOnUiThread(() -> {
                    busy = false;
                    if (loud && !a.isFinishing() && !a.isDestroyed()) {
                        String have = "";
                        try { have = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName; } catch (Exception ignored) { }
                        toast(a, a.getString(R.string.upd_none, have));
                    }
                });
            } catch (Throwable e) {
                log(app, "Update check failed: " + e.getMessage());
                a.runOnUiThread(() -> {
                    busy = false;
                    if (loud && !a.isFinishing() && !a.isDestroyed()) toast(a, a.getString(R.string.upd_check_failed, String.valueOf(e.getMessage())));
                });
            }
        }, "parekoy-update-check").start();
    }

    /** The changelog first, then Yes or No. */
    private static void ask(final Activity a, final AppUpdate.Info i, String have) {
        TextView tv = Ui.text(a, a.getString(R.string.upd_new_version, i.version, have) + "\n\n"
                + (i.changelog.isEmpty() ? a.getString(R.string.upd_no_changelog) : i.changelog)
                + "\n\n" + a.getString(R.string.upd_question));
        int pad = Ui.dp(a, 20);
        tv.setPadding(pad, Ui.dp(a, 12), pad, 0);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(a);
        sv.addView(tv);
        new Ui.Dialog(a)
                .setTitle(a.getString(R.string.upd_title, i.version))
                .setView(sv)
                .setPositiveButton(R.string.upd_yes, (d, w) -> startDownload(a, i))
                .setNegativeButton(R.string.upd_no, (d, w) -> log(a, "Update to " + i.version + " declined; asking again next time the app opens"))
                .show();
    }

    private static void startDownload(final Activity a, final AppUpdate.Info i) {
        // Android 8+: the app needs "Install unknown apps" once. Explain, then send them there.
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            new Ui.Dialog(a)
                    .setTitle(R.string.upd_perm_title)
                    .setMessage(R.string.upd_perm_text)
                    .setPositiveButton(R.string.upd_perm_open, (d, w) -> {
                        try {
                            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + a.getPackageName())));
                        } catch (Exception e) {
                            toast(a, a.getString(R.string.upd_perm_manual));
                        }
                        pending = i;
                    })
                    .setNegativeButton(R.string.cancel, null)
                    .show();
            return;
        }
        download(a, i);
    }

    /** Set while the user is in the "Install unknown apps" setting; resumed from MainActivity.onResume. */
    private static AppUpdate.Info pending;

    static void onResume(Activity a) {
        AppUpdate.Info i = pending;
        if (i == null) return;
        pending = null;
        if (Build.VERSION.SDK_INT < 26 || a.getPackageManager().canRequestPackageInstalls()) download(a, i);
        else toast(a, a.getString(R.string.upd_perm_still_off));
    }

    private static void download(final Activity a, final AppUpdate.Info i) {
        if (downloading) { toast(a, a.getString(R.string.upd_busy)); return; }
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(a, 20);
        box.setPadding(pad, pad, pad, pad);
        final TextView msg = Ui.text(a, a.getString(R.string.upd_downloading, i.version));
        // 1.9.1: no live region (it read every 1%); the percent is said every 10% instead (Speak)
        final ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        box.addView(msg);
        box.addView(bar);
        final java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(ACTIVE);
        final AlertDialog dlg = new Ui.Dialog(a)
                .setTitle(R.string.upd_title_dl)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(R.string.cancel, (d, w) -> state.compareAndSet(ACTIVE, CANCELLED))
                .show();
        final Context app = a.getApplicationContext();
        final int[] said = {0};
        Speak.say(a, msg, a.getString(R.string.upd_downloading, i.version));
        notifyProgress(app, i.version, 0, false, null);
        downloading = true;
        new Thread(() -> {
            File apk = new File(app.getCacheDir(), "update.apk");
            try {
                downloadTo(i, apk, () -> state.get() == CANCELLED, (pct, mb) -> a.runOnUiThread(() -> {
                    if (state.get() == CANCELLED) return;
                    bar.setProgress(pct);
                    msg.setText(a.getString(R.string.upd_downloading_pct, i.version, pct, mb));
                    // 1.9.1: spoken every 10%, and the percent in the notification
                    int st = Speak.step(pct, said[0]);
                    if (st > 0) {
                        said[0] = st;
                        Speak.say(a, msg, a.getString(R.string.upd_percent_said, st));
                        notifyProgress(app, i.version, st, false, null);
                    }
                }));
                if (state.get() == CANCELLED) return;
                a.runOnUiThread(() -> {
                    bar.setProgress(100);
                    msg.setText(R.string.upd_checking_file);
                });
                verify(app, i, apk);
                // A cancel during verification wins; after this point the system installer takes over.
                if (!state.compareAndSet(ACTIVE, HANDOFF)) return;
                log(app, "Update " + i.version + " downloaded and checked; opening Android's installer");
                a.runOnUiThread(() -> {
                    dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                    String done = a.getString(R.string.upd_download_complete);
                    msg.setText(done);
                    Speak.say(a, msg, done);
                    Speak.shutdownLater();
                    notifyProgress(app, i.version, 100, true, done);
                });
                Thread.sleep(1800);   // "Download complete" is said before the installer takes over
                a.runOnUiThread(() -> { try { dlg.dismiss(); } catch (Exception ignored) { } });
                install(app, apk);
            } catch (Throwable e) {
                log(app, "Update failed: " + e.getMessage());
                if (!state.compareAndSet(ACTIVE, HANDOFF) && state.get() == CANCELLED) return;
                final boolean key = e instanceof KeyMismatch;
                a.runOnUiThread(() -> {
                    String failed = key ? a.getString(R.string.upd_key_mismatch)
                            : a.getString(R.string.upd_download_failed_said, String.valueOf(e.getMessage()));
                    Speak.say(a, msg, failed);
                    Speak.shutdownLater();
                    notifyProgress(app, i.version, -1, true, failed);
                    try { dlg.dismiss(); } catch (Exception ignored) { }
                    if (!a.isFinishing() && !a.isDestroyed()) new Ui.Dialog(a).setTitle(R.string.upd_failed_title)
                            .setMessage(key ? failed : a.getString(R.string.upd_failed, String.valueOf(e.getMessage())))
                            .setPositiveButton(R.string.ok, null).show();
                });
            } finally {
                apk.delete();
                if (state.get() == CANCELLED) {
                    cancelProgress(app);
                    a.runOnUiThread(Speak::shutdownLater);
                }
                a.runOnUiThread(() -> downloading = false);
            }
        }, "parekoy-update-dl").start();
    }

    interface Progress { void on(int pct, String mb); }

    static final String DL_CHANNEL = "parekoy_update";
    static final int DL_NOTIFICATION = 4711;

    /** 1.9.1: the download's percent in a notification; done: the last one (complete or failed). */
    static void notifyProgress(Context c, String version, int pct, boolean done, String text) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            android.app.Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationChannel ch = new android.app.NotificationChannel(DL_CHANNEL,
                        c.getString(R.string.upd_title_dl), android.app.NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
                b = new android.app.Notification.Builder(c, DL_CHANNEL);
            } else {
                b = new android.app.Notification.Builder(c);
            }
            b.setSmallIcon(R.drawable.ic_note)
             .setContentTitle(c.getString(R.string.upd_title_dl))
             .setOnlyAlertOnce(true)
             .setContentText(text != null ? text : c.getString(R.string.upd_notification_pct, version, Math.max(0, pct)));
            if (!done) b.setOngoing(true).setProgress(100, Math.max(0, pct), false);
            else b.setAutoCancel(true);
            nm.notify(DL_NOTIFICATION, b.build());
        } catch (Throwable ignored) { }
    }

    static void cancelProgress(Context c) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(DL_NOTIFICATION);
        } catch (Throwable ignored) { }
    }

    static void downloadTo(AppUpdate.Info i, File out, java.util.function.BooleanSupplier cancelled, Progress p) throws Exception {
        // 2.16.1: an answer that says 200 but brings nothing back is a failed download, not a finished
        // one. GitHub serves release files through a redirect to a signed address on another host; a
        // phone whose network (a proxy, a VPN, a CDN hiccup) answers that redirect with an empty 200
        // used to end up with a 0-byte file, and the size check then told the user version.json
        // disagreed - which sounded like our data was wrong when the download was.
        // Now each route is tried twice, and a second route (GitHub's own asset address, which streams
        // the file instead of redirecting) is used before giving up.
        java.util.List<String> routes = new java.util.ArrayList<>();
        if (!i.apkUrl.isEmpty()) routes.add(i.apkUrl);
        if (!i.assetApiUrl.isEmpty()) routes.add(i.assetApiUrl);
        Exception last = null;
        for (String route : routes) {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (cancelled.getAsBoolean()) return;
                try {
                    fetchOnce(route, i, out, cancelled, p);
                    return;
                } catch (EmptyDownload e) {
                    last = e;                      // try the same route again, then the other one
                } catch (Exception e) {
                    last = e;
                    break;                         // 404, a redirect loop, no connection: next route
                }
            }
        }
        throw last == null ? new Exception("the update could not be downloaded") : last;
    }

    /** A download that answered 200 but delivered nothing, or less than the release says. */
    static final class EmptyDownload extends Exception {
        EmptyDownload(String m) { super(m); }
    }

    /** One route, following GitHub's redirects by hand. Throws when the file is not all there. */
    private static void fetchOnce(String startUrl, AppUpdate.Info i, File out,
                                  java.util.function.BooleanSupplier cancelled, Progress p) throws Exception {
        URL url = new URL(startUrl);
        for (int hop = 0; hop < 5; hop++) {
            if (cancelled.getAsBoolean()) return;
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            try {
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(false);
                // 2.16.1: ask for the bytes exactly as they are (no transparent decompression, which
                // is another way to be handed an empty stream), and say who is asking.
                c.setRequestProperty("Accept", "application/octet-stream");
                c.setRequestProperty("Accept-Encoding", "identity");
                c.setRequestProperty("User-Agent", "Parekoy/" + com.parekoy.bot.ParekoyBot.version());
                int code = c.getResponseCode();
                String next = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && next != null) {
                    url = new URL(url, next);
                    continue;
                }
                if (code != 200) throw new Exception("the APK download answered " + code);
                long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : i.size;
                long got = 0, lastShown = -1;
                if (cancelled.getAsBoolean()) return;
                try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while (!cancelled.getAsBoolean() && (n = in.read(buf)) > 0) {
                        if (cancelled.getAsBoolean()) return;
                        o.write(buf, 0, n);
                        got += n;
                        int pct = total > 0 ? (int) Math.min(100, got * 100 / total) : 0;
                        if (pct != lastShown) { lastShown = pct; p.on(pct, String.format(java.util.Locale.US, "%.1f", got / 1048576.0)); }
                    }
                }
                if (got == 0) throw new EmptyDownload("the update download came back empty");
                if (i.size > 0 && got != i.size)
                    throw new EmptyDownload("the update download stopped after " + got + " of " + i.size + " bytes");
                return;
            } finally { c.disconnect(); }
        }
        throw new Exception("the APK download kept redirecting");
    }

    /** The file's size and SHA-256 (when given), that it's Parekoy, newer, and signed with this app's key. */
    static void verify(Context app, AppUpdate.Info i, File apk) throws Exception {
        if (i.size > 0 && apk.length() != i.size)
            throw new Exception("the download is " + apk.length() + " bytes, but version.json says " + i.size);
        if (!i.sha256.isEmpty()) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder h = new StringBuilder();
            for (byte b : md.digest()) h.append(String.format("%02x", b));
            if (!h.toString().equals(i.sha256)) throw new Exception("the download's SHA-256 doesn't match version.json");
        }
        PackageManager pm = app.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo theirs = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (theirs == null) throw new Exception("the download isn't a working APK");
        if (!app.getPackageName().equals(theirs.packageName)) throw new Exception("the download isn't Parekoy (" + theirs.packageName + ")");
        PackageInfo mine = pm.getPackageInfo(app.getPackageName(), flags);
        long theirCode = Build.VERSION.SDK_INT >= 28 ? theirs.getLongVersionCode() : theirs.versionCode;
        long myCode = Build.VERSION.SDK_INT >= 28 ? mine.getLongVersionCode() : mine.versionCode;
        if (theirCode <= myCode) throw new Exception("the download is version " + theirs.versionName + ", not newer than this app");
        if (!sameSigner(mine, theirs)) throw new KeyMismatch();
    }

    /** 1.9.4: the Parekoy on the phone has another key than the update (seen on an Android 10
     *  phone whose copy came from elsewhere). Android never installs over a different key, so
     *  the message says how to move to the real one without losing the servers. */
    static final class KeyMismatch extends Exception {
        KeyMismatch() { super("the download is signed with a different key than the Parekoy on this phone"); }
    }

    /** 1.9.4: Android's installer refused because the keys differ. */
    static boolean isKeyConflict(int status, String m) {
        if (status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) return true;
        if (status != PackageInstaller.STATUS_FAILURE_CONFLICT || m == null) return false;
        String l = m.toLowerCase(java.util.Locale.ROOT);
        return l.contains("signature") || l.contains("update_incompatible") || l.contains("certificate");
    }

    @SuppressWarnings("deprecation")
    private static boolean sameSigner(PackageInfo a, PackageInfo b) {
        android.content.pm.Signature[] x, y;
        if (Build.VERSION.SDK_INT >= 28) {
            if (a.signingInfo == null || b.signingInfo == null) return false;
            x = a.signingInfo.getApkContentsSigners();
            y = b.signingInfo.getApkContentsSigners();
        } else {
            x = a.signatures;
            y = b.signatures;
        }
        if (x == null || y == null || x.length == 0 || x.length != y.length) return false;
        java.util.Set<String> s = new java.util.HashSet<>();
        for (android.content.pm.Signature g : x) s.add(g.toCharsString());
        for (android.content.pm.Signature g : y) if (!s.contains(g.toCharsString())) return false;
        return true;
    }

    /** Hands the APK to Android's installer (a PackageInstaller session; Android asks the user). */
    private static void install(Context app, File apk) throws Exception {
        PackageInstaller pi = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(app.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        int id = pi.createSession(sp);
        boolean committed = false;
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream o = s.openWrite("parekoy.apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                s.fsync(o);
            }
            Intent cb = new Intent(app, InstallResult.class);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent p = PendingIntent.getBroadcast(app, id, cb, fl);
            s.commit(p.getIntentSender());
            committed = true;
        } finally {
            if (!committed) try { pi.abandonSession(id); } catch (RuntimeException ignored) { }
        }
    }

    /** Android's installer reports here: the confirm screen to show, or how it went. */
    public static class InstallResult extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(confirm); } catch (Exception e) { log(c, "Couldn't open Android's installer: " + e.getMessage()); }
                }
                return;
            }
            if (st != PackageInstaller.STATUS_SUCCESS) {
                String m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                log(c, "Update not installed: " + (m == null ? "status " + st : m));
                if (isKeyConflict(st, m)) {
                    log(c, "The Parekoy on this phone has a different signing key than the update; see the message on screen");
                    Ui.toast(c, c.getString(R.string.upd_key_mismatch), Toast.LENGTH_LONG).show();
                    return;
                }
                if (st != PackageInstaller.STATUS_FAILURE_ABORTED)
                    Ui.toast(c, c.getString(R.string.upd_install_failed, m == null ? String.valueOf(st) : m), Toast.LENGTH_LONG).show();
            }
        }
    }

    private static void log(Context c, String s) {
        try { BotManager.get(c).appLog(s); } catch (Throwable ignored) { }
    }

    private static void toast(Context c, String s) { Ui.toast(c, s, Toast.LENGTH_LONG).show(); }
}
