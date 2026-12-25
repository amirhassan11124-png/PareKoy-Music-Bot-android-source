package com.parekoy.android;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.parekoy.bot.ParekoyBot;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps track of the bots that are running, one per saved server. */
public final class BotManager {

    public interface Listener { void changed(); }

    /**
     * 2.11: the yt-dlp prompt. Called on the main thread when the check on opening the app finds a
     * newer build on the user's channel; the screen asks whether to update now or later.
     */
    public interface YtDlpPrompt { void ytDlpUpdateAvailable(String installed, String newest,
                                                             com.parekoy.bot.YtDlpUpdater.Channel channel); }

    private final List<YtDlpPrompt> prompts = new CopyOnWriteArrayList<>();

    public void addYtDlpPrompt(YtDlpPrompt p) { if (p != null && !prompts.contains(p)) prompts.add(p); }

    public void removeYtDlpPrompt(YtDlpPrompt p) { prompts.remove(p); }

    private static final int MAX_LOG = 300;
    /** Log lines that belong to the whole app (yt-dlp updates) rather than one server. */
    static final String APP = "App";
    private static BotManager instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Running> running = new HashMap<>();

    /** 0.21: running servers for the extra screens: {id, title}, connected ones only. */
    public synchronized java.util.List<String[]> connectedBots() {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        for (Map.Entry<String, Running> e : running.entrySet()) {
            Running r = e.getValue();
            if (r.bot != null && r.bot.isRunning()) out.add(new String[]{e.getKey(), r.profile.title()});
        }
        out.sort((a, b) -> a[1].compareToIgnoreCase(b[1]));
        return out;
    }

    public synchronized ParekoyBot botFor(String id) {
        Running r = running.get(id);
        return r == null ? null : r.bot;
    }

    public synchronized java.util.List<ParekoyBot> allBots() {
        java.util.List<ParekoyBot> out = new java.util.ArrayList<>();
        for (Running r : running.values()) if (r.bot != null) out.add(r.bot);
        return out;
    }
    private final Map<String, String> lastState = new HashMap<>();
    private final LinkedList<String> log = new LinkedList<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private volatile boolean toolsReady;
    private volatile boolean ytDlpUpdated;
    /** 2.11: the launch check runs once per app start; the prompt comes from it. */
    private volatile boolean ytDlpChecked;

    private final class Running {
        final ServerProfile profile;
        volatile ParekoyBot bot;
        volatile boolean stopRequested;
        Thread thread;
        Running(ServerProfile p) { profile = p; }
    }

    private static volatile Context appCtx;

    /** 1.9: the application context, for Lang.ui() (null before the app has started). */
    static Context appContext() { return appCtx; }

    static void setAppContext(Context c) { appCtx = c.getApplicationContext(); }

    /** 1.9.3: the manager if it was made, else null (never makes one). */
    static synchronized BotManager peek() { return instance; }

    public static synchronized BotManager get(Context c) {
        if (instance == null) instance = new BotManager(c.getApplicationContext());
        return instance;
    }

    private BotManager(Context app) {
        this.app = app;
        EqStore.load(app);   // 0.12: the equalizer every bot uses, saved like Python's global_settings.json
        ProxyStore.apply(app, this); // 1.4: the Proxy setting, before anything goes to YouTube
        GeminiKeyStore.apply(app);   // 1.8: the Gemini API key for gm
        warmUp();              // 1.4: the slow setup starts when the app opens, not on the first Start
    }

    private volatile boolean warming;

    /**
     * 1.8: the lock for unpacking yt-dlp and ffmpeg and for the yt-dlp update check. Up to 1.7
     * that was BotManager.class, which is also the lock of BotManager.get(): while the start-up
     * update check waited on GitHub (8 seconds on a Galaxy A04s), every screen that opened and
     * called get() on the main thread waited with it, so the app took that long to show up.
     * Nothing on the main thread takes this lock.
     */
    private static final Object TOOLS = new Object();

    /**
     * 1.4 first start. Before 1.4, the first Start after opening the app waited for yt-dlp and
     * ffmpeg to be checked or unpacked and for the yt-dlp update check (Python starting on the
     * phone, then GitHub) before it even connected. Now that all runs here, in the background, as
     * soon as the app opens; Start connects and logs in at once. A song asked for before it's done
     * waits for the tools (AndroidPlatform.awaitTools) instead of failing.
     */
    void warmUp() {
        if (warming) return;
        warming = true;
        Thread t = new Thread(() -> {
            long t0 = android.os.SystemClock.elapsedRealtime();
            try {
                // TeamTalk's library too, so the first connect doesn't load it
                try { Class.forName("dk.bearware.TeamTalk5"); } catch (Throwable ignored) { }
                synchronized (TOOLS) {
                    try {
                        unpackTools();
                    } catch (Throwable e) {
                        AndroidPlatform.toolsFailed("couldn't unpack yt-dlp or ffmpeg (" + e.getMessage() + ")");
                        addLog(APP, "Could not unpack yt-dlp or ffmpeg: " + e.getMessage());
                        return;
                    }
                    addLog(APP, "yt-dlp and ffmpeg ready in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
                    if (!ytDlpChecked) {
                        // 2.11: ask, don't install. A newer build becomes the Update now / Later
                        // prompt; until 2.10 this updated yt-dlp without saying anything.
                        checkYtDlp();
                    }
                }
            } finally {
                warming = false;
            }
        }, "parekoy-warmup");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        t.start();
    }

    // ------------------------------------------------------------------ listeners

    public void addListener(Listener l) { listeners.add(l); }

    public void removeListener(Listener l) { listeners.remove(l); }

    private void changed() {
        main.post(() -> { for (Listener l : listeners) l.changed(); });
    }

    // ------------------------------------------------------------------ state

    public synchronized boolean isRunning(String id) { return running.containsKey(id); }

    public synchronized int runningCount() { return running.size(); }

    /** What the screen shows for this server: Stopped, Connecting..., Running in /, and so on. */
    public synchronized String state(String id) {
        String s = lastState.get(id);
        if (!running.containsKey(id)) {
            return s != null && s.startsWith("Stopped") ? s : "Stopped";
        }
        return s == null ? "Starting..." : s;
    }

    public synchronized List<String> runningTitles() {
        List<String> out = new ArrayList<>();
        for (Running r : running.values()) out.add(r.profile.title());
        return out;
    }

    public synchronized String logText() {
        StringBuilder b = new StringBuilder();
        for (String l : log) b.append(l).append('\n');
        return b.toString();
    }

    /**
     * The log lines for one server, plus the app's own lines (yt-dlp updates).
     * Null for everything.
     */
    public synchronized List<String> logLines(String server) {
        List<String> out = new ArrayList<>();
        for (String l : log) {
            if (server == null) { out.add(l); continue; }
            String rest = l.length() > 9 ? l.substring(9) : l;
            if (rest.startsWith(server + ": ") || rest.startsWith(APP + ": ")) out.add(l);
        }
        return out;
    }

    private void addLog(String server, String line) {
        synchronized (this) {
            String l = time.format(new Date()) + " " + server + ": " + line;
            log.add(l);
            SessionLog.add(l);   // 1.8: kept on disk too, for the next crash report
            while (log.size() > MAX_LOG) log.removeFirst();
        }
        changed();
    }

    Context context() { return app; }

    /** 1.1: a line in the log that belongs to the whole app. */
    public void appLog(String line) { addLog(APP, line); }

    /** 1.1: the phone switched networks; bots waiting to reconnect do it now. */
    public void networkChanged() {
        for (ParekoyBot b : allBots()) b.networkChanged();
    }

    /** 1.4: when Start was tapped, per server, to log how long it took to be in the channel. */
    private final Map<String, Long> startTapAt = new java.util.concurrent.ConcurrentHashMap<>();

    private void setState(String id, String s) {
        synchronized (this) { lastState.put(id, s); }
        Long t0 = s != null && s.startsWith("Running in") ? startTapAt.remove(id) : null;
        if (t0 != null) addLog(APP, "Start to logged in and in the channel: " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
        SessionLog.servers(runningTitles());   // 1.8: for the crash report
        // 1.1: a server is up again, so the count of self-restores in a row starts over
        if (s != null && s.startsWith("Running in") && BgStore.restores(app) > 0) BgStore.setRestores(app, 0);
        changed();
        BotService.refreshNotification(app);
    }

    // ------------------------------------------------------------------ start and stop

    /** Starts the bot for this server. Call through BotService so the phone keeps it alive. */
    synchronized void start(final ServerProfile p) {
        if (running.containsKey(p.id)) return;
        final Running r = new Running(p);
        running.put(p.id, r);
        SessionLog.servers(runningTitles());
        startTapAt.put(p.id, android.os.SystemClock.elapsedRealtime());
        lastState.put(p.id, "Starting...");
        BgStore.setRunning(app, p.id, true); // 1.1: brought back if the phone closes the app
        final String name = p.title();
        r.thread = new Thread(() -> runBot(r, name), "bot-" + name);
        r.thread.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: whichever thread pressed Start
        r.thread.start();
        ExitLog.botsChanged(app, running.size());   // 1.9.2: kept once a minute while bots run
        changed();
    }

    private void runBot(Running r, String name) {
        String id = r.profile.id;
        try {
            if (!prepareTools(id, name)) return;
            if (r.stopRequested) return;
            AndroidPlatform pf = new AndroidPlatform(app, new AndroidPlatform.Events() {
                @Override public void log(String line) { addLog(name, line); }
                @Override public void state(String state) { setState(id, state); }
                @Override public void autoplay(boolean on) {
                    r.profile.autoplay = on;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.autoplay = on;
                        ServerStore.put(app, saved);
                    }
                }
                @Override public void ytm(boolean on) {
                    r.profile.ytm = on;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.ytm = on;
                        ServerStore.put(app, saved);
                    }
                }
                @Override public void timeAnnounce(int minutes, int pack) {
                    r.profile.timeAnnounce = minutes;
                    r.profile.timePack = pack;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.timeAnnounce = minutes;
                        saved.timePack = pack;
                        ServerStore.put(app, saved);
                    }
                }
                @Override public void volume(int volume) {
                    // The server's volume box keeps the last v, so Start, rs, a reconnect and
                    // reopening the app all come back at it.
                    r.profile.volume = volume;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.volume = volume;
                        ServerStore.put(app, saved);
                    }
                }
                @Override public void crossfade(double seconds) {
                    // Python saves crossfade_seconds with the server, so xf survives a restart.
                    r.profile.crossfade = seconds;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.crossfade = seconds;
                        ServerStore.put(app, saved);
                    }
                }
                @Override public void quit() { quitApp(name); }
                @Override public void resume(String state) {
                    if (state != null && r.stopRequested) return; // being stopped: nothing to bring back
                    BgStore.saveResume(app, id, state);
                }
                @Override public void resumeQueue(String queue) {
                    if (queue != null && r.stopRequested) return;
                    BgStore.saveResumeQueue(app, id, queue);
                }
                @Override public void status(String status) {
                    r.profile.status = status;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) {
                        saved.status = status;
                        ServerStore.put(app, saved);
                    }
                }
                // 1.9.1: cn, setmotd, cl and cm save to the server's profile, so Edit server shows them
                @Override public void nickname(String nick) {
                    r.profile.nickname = nick;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) { saved.nickname = nick; ServerStore.put(app, saved); }
                }
                @Override public void motd(String motd) {
                    r.profile.motd = motd;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) { saved.motd = motd; ServerStore.put(app, saved); }
                }
                @Override public void language(String language) {
                    r.profile.language = language;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) { saved.language = language; ServerStore.put(app, saved); }
                }
                @Override public void channelReplies(boolean on) {
                    r.profile.channelReplies = on;
                    ServerProfile saved = ServerStore.get(app, id);
                    if (saved != null) { saved.channelReplies = on; ServerStore.put(app, saved); }
                }
            });
            com.parekoy.bot.BotConfig cfg = r.profile.toConfig();
            cfg.playlistDir = Storage.playlistDir(app).getAbsolutePath();
            cfg.sharedDir = Storage.sharedRoot().getAbsolutePath();
            cfg.storageAccess = Storage.hasAccess(app);
            cfg.resumeState = BgStore.resume(app, id); // 1.1: the song the phone interrupted, if any
            cfg.resumeQueue = BgStore.resumeQueue(app, id);
            ParekoyBot bot = new ParekoyBot(cfg, pf);
            bot.premium.announceEvents = Extras.announce(app, id);
            r.bot = bot;
            if (r.stopRequested) return;
            bot.run();
        } catch (Throwable t) {
            addLog(name, "Stopped by an error: " + t);
            synchronized (this) { lastState.put(id, "Stopped: " + t.getMessage()); }
        } finally {
            boolean none;
            // 1.1: it ended while the app was alive (stopped, qq, Exit, or an error), so it isn't
            // brought back; only a bot the phone killed with the app stays on the list
            BgStore.setRunning(app, id, false);
            if (r.stopRequested) { BgStore.saveResume(app, id, null); BgStore.saveResumeQueue(app, id, null); }
            synchronized (this) {
                running.remove(id);
                SessionLog.servers(runningTitles());
                String s = lastState.get(id);
                if (s == null || !s.startsWith("Stopped")) lastState.put(id, "Stopped");
                none = running.isEmpty();
                ExitLog.botsChanged(app, running.size());
            }
            addLog(name, "Bot stopped");
            changed();
            if (none) BotService.stopWhenIdle(app);
            else BotService.refreshNotification(app);
        }
    }

    public void stop(String id) {
        Running r;
        synchronized (this) { r = running.get(id); }
        if (r == null) return;
        r.stopRequested = true;
        BgStore.setRunning(app, id, false);
        BgStore.saveResume(app, id, null);
        BgStore.saveResumeQueue(app, id, null);
        ParekoyBot b = r.bot;
        // 0.22, like Python's BotManager.stop: a bridged server takes its bridge down first (both sides)
        if (b != null && b.premium.bridged()) b.premium.stopBridge();
        if (b != null) b.shutdown();
        setState(id, "Stopping...");
    }

    public void stopAll() {
        List<String> ids;
        synchronized (this) { ids = new ArrayList<>(running.keySet()); }
        for (String id : ids) stop(id);
    }

    /**
     * Exit (Yes in the exit question): tells every bot to stop, waits up to ms for them to log
     * out and disconnect, then stops the always-loaded yt-dlp and the foreground service.
     * Returns true when every bot had stopped in time. Call it off the main thread.
     */
    public boolean exitAll(long ms) {
        List<Thread> threads = new ArrayList<>();
        synchronized (this) {
            for (Running r : running.values()) if (r.thread != null) threads.add(r.thread);
        }
        int n = threads.size();
        if (n > 0) addLog(APP, "Exit: stopping " + n + " server" + (n == 1 ? "" : "s"));
        stopAll();
        long end = System.currentTimeMillis() + ms;
        for (Thread t : threads) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) break;
            try { t.join(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        boolean all = runningCount() == 0;
        ParekoyBot.stopYtWorker();
        BotService.stopService(app);
        addLog(APP, all ? "Exit: everything stopped" : "Exit: a server was still stopping; closing anyway");
        return all;
    }

    /** How the app process ends after qq; the screen tests swap it out. */
    static Runnable quitProcess = () -> android.os.Process.killProcess(android.os.Process.myPid());
    private volatile boolean quitting;

    /**
     * 0.24, qq typed on a server (Python: reply, stop(), sleep 2 s, os._exit(0), which ends every
     * bot and the program). That bot has stopped and waited 2 s; now the other servers stop too
     * (logged out cleanly, the same as Exit), the screens close and the app's process ends.
     */
    void quitApp(String from) {
        if (quitting) return;
        quitting = true;
        addLog(APP, "qq on " + from + ": closing the app");
        new Thread(() -> {
            exitAll(8000);
            main.post(() -> {
                try {
                    android.app.ActivityManager am = (android.app.ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) for (android.app.ActivityManager.AppTask t : am.getAppTasks()) t.finishAndRemoveTask();
                } catch (Throwable ignored) { }
                main.postDelayed(quitProcess, 400);
            });
        }, "parekoy-qq").start();
    }

    /** The yt-dlp version last seen (shown on the Update yt-dlp screen before it checks). */
    public String knownYtDlpVersion() {
        return app.getSharedPreferences("parekoy", Context.MODE_PRIVATE).getString("ytdlp_version", null);
    }

    /** 1.9.1: the yt-dlp update channel chosen on the Update yt-dlp screen (Stable unless changed).
     *  The update at app start and "Check for updates" both use it. */
    public com.parekoy.bot.YtDlpUpdater.Channel ytDlpChannel() {
        return com.parekoy.bot.YtDlpUpdater.Channel.of(
                app.getSharedPreferences("parekoy", Context.MODE_PRIVATE).getString("ytdlp_channel", "stable"));
    }

    public void setYtDlpChannel(com.parekoy.bot.YtDlpUpdater.Channel c) {
        if (c == null) c = com.parekoy.bot.YtDlpUpdater.Channel.STABLE;
        if (c == ytDlpChannel()) return;
        app.getSharedPreferences("parekoy", Context.MODE_PRIVATE).edit().putString("ytdlp_channel", c.key()).apply();
        ytDlpUpdated = false;   // the next check installs that channel's newest
        addLog(APP, "yt-dlp update channel set to " + c.label());
    }

    private void rememberYtDlpVersion(String v) {
        if (v != null) app.getSharedPreferences("parekoy", Context.MODE_PRIVATE).edit().putString("ytdlp_version", v).apply();
    }

    private AndroidPlatform versionPlatform() {
        return new AndroidPlatform(app, new AndroidPlatform.Events() {
            @Override public void log(String line) { addLog(APP, line); }
            @Override public void state(String state) { }
        });
    }

    /** Unpacks Python, yt-dlp and ffmpeg (once per app install or app update). */
    private boolean unpackTools() throws Exception {
        synchronized (TOOLS) {
            if (toolsReady) return true;
            YoutubeDL.getInstance().init(app);
            FFmpeg.getInstance().init(app);
            toolsReady = true;
            AndroidPlatform.toolsReady();
            return true;
        }
    }

    /** What the Update yt-dlp screen hears while it works and when it's done. */
    public interface UpdateListener {
        void progress(String line);
        void done(com.parekoy.bot.YtDlpUpdater.Outcome outcome, boolean workerRestarted, int runningBots);
    }

    /**
     * The Update yt-dlp button: updates the yt-dlp file all bots use to the newest release,
     * then restarts the shared yt-dlp worker so running bots use it from their next song.
     * Runs in the background; the listener is called on the main thread.
     */
    public void updateYtDlp(final UpdateListener l) {
        Thread t = new Thread(() -> {
            try {
                if (!toolsReady) {
                    main.post(() -> l.progress(Lang.str(app, R.string.ytdlp_unpacking)));
                    unpackTools();
                }
            } catch (Throwable e) {
                final com.parekoy.bot.YtDlpUpdater.Outcome o = failed("couldn't unpack yt-dlp (" + e.getMessage() + ").");
                addLog(APP, o.message());
                main.post(() -> l.done(o, false, runningCount()));
                return;
            }
            main.post(() -> l.progress(Lang.str(app, R.string.ytdlp_checking)));
            final com.parekoy.bot.YtDlpUpdater.Outcome o;
            synchronized (TOOLS) {
                o = runUpdate();
            }
            final boolean restarted = o.kind == com.parekoy.bot.YtDlpUpdater.Kind.UPDATED
                    && com.parekoy.bot.ParekoyBot.restartYtWorker();
            final int n = runningCount();
            main.post(() -> l.done(o, restarted, n));
        }, "update-yt-dlp");
        t.start();
    }

    private static com.parekoy.bot.YtDlpUpdater.Outcome failed(String why) {
        return com.parekoy.bot.YtDlpUpdater.failure(why);
    }

    /**
     * 2.11: the check on opening the app. It only asks GitHub which build the user's channel has;
     * nothing is downloaded here, and a failure is silent (the next start asks again). Called with
     * TOOLS held by warmUp.
     */
    private void checkYtDlp() {
        ytDlpChecked = true;
        final com.parekoy.bot.YtDlpUpdater.Check c = com.parekoy.bot.YtDlpUpdater.check(
                AndroidPlatform.ytDlpFile(app), versionPlatform()::ytDlpVersion, ytDlpChannel());
        if (c.installed != null) rememberYtDlpVersion(c.installed);
        if (!c.newer()) return;
        addLog(APP, "yt-dlp " + c.newest + " is out on the " + c.channel.label() + " channel; asking whether to update");
        main.post(() -> {
            for (YtDlpPrompt p : prompts) p.ytDlpUpdateAvailable(c.installed, c.newest, c.channel);
        });
    }

    /** Checks GitHub and updates yt-dlp if a newer release is out. Call with TOOLS held. */
    private com.parekoy.bot.YtDlpUpdater.Outcome runUpdate() {
        final AndroidPlatform pf = versionPlatform();
        com.parekoy.bot.YtDlpUpdater.Outcome o = com.parekoy.bot.YtDlpUpdater.update(
                AndroidPlatform.ytDlpFile(app), pf::ytDlpVersion, ytDlpChannel());
        switch (o.kind) {
            case UPDATED: rememberYtDlpVersion(o.to); ytDlpUpdated = true; break;
            case UP_TO_DATE: rememberYtDlpVersion(o.to); ytDlpUpdated = true; break;
            default: rememberYtDlpVersion(o.from); break;
        }
        addLog(APP, o.message());
        return o;
    }

    /**
     * Unpacks Python, yt-dlp and ffmpeg the first time, and checks for a newer yt-dlp once per
     * launch, because YouTube changes often and an old yt-dlp stops finding songs.
     */
    private boolean prepareTools(String id, String name) {
        // 1.4: nothing to wait for here. The tools are got ready in the background since the app
        // opened (warmUp); if that failed, it's tried again now, still without holding up the connect.
        if (!toolsReady) {
            addLog(name, "yt-dlp and ffmpeg are still getting ready; connecting now, songs wait for them");
            warmUp();
        }
        return true;
    }
}
