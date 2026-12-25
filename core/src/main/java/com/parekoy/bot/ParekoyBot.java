package com.parekoy.bot;

import dk.bearware.AudioBlock;
import dk.bearware.Channel;
import dk.bearware.Codec;
import dk.bearware.ClientError;
import dk.bearware.ClientErrorMsg;
import dk.bearware.ClientEvent;
import dk.bearware.ClientFlag;
import dk.bearware.FileTransfer;
import dk.bearware.FileTransferStatus;
import dk.bearware.IntPtr;
import dk.bearware.RemoteFile;
import dk.bearware.StreamType;
import dk.bearware.TTMessage;
import dk.bearware.TeamTalk5;
import dk.bearware.TextMessage;
import dk.bearware.TextMsgType;
import dk.bearware.User;
import dk.bearware.UserAccount;
import dk.bearware.ServerProperties;
import dk.bearware.UserRight;
import dk.bearware.UserState;
import dk.bearware.UserType;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Parekoy for Android, prototype: YouTube playback only.
 * Commands and replies match the Parekoy NVGT build (bot.nvgt): p, q, n, s, v, un.
 * 0.3 adds rf (radio), dl (upload the song as an MP3) and fw (follow), copied from
 * the Python Parekoy Music Bot 3.3.
 * The next song (the head of the queue, or autoplay's pick) is looked up while the
 * current one plays, so it starts as soon as the current one ends.
 * Everything below runs on the bot's own thread; yt-dlp lookups run on a worker
 * and post their result back.
 */
public class ParekoyBot implements Runnable, Player.Sink, Player.Listener {

    public static final String VERSION = "1.9.29";
    /** 2.15: what the app tells the user and other people it is. The Android app sets this to its
     *  own version at startup (the one the launcher and the update check use), so the About screen,
     *  the log and the TeamTalk client name can never drift from the installed app. The desktop
     *  test keeps the core's own version. */
    private static volatile String appVersion = VERSION;

    public static void setAppVersion(String v) {
        if (v != null && v.trim().length() > 0) appVersion = v.trim();
    }

    /** The version to show a person: the app's, or the core's on the desktop. */
    public static String version() { return appVersion; }

    /** 1.0: what other TeamTalk users see as this bot's client (Python: BOT_CLIENT_NAME =
     *  "Parekoy Music Bot V3.3", sent in doLogin). TeamTalk's own Version field is the SDK's. */
    public static String clientName() { return "Parekoy Version " + appVersion; }

    /**
     * yt-dlp was updated while bots run: restart the shared yt-dlp worker so every bot uses
     * the new version from its next song on. Returns false when no bot was running.
     */
    public static boolean restartYtWorker() { return YtWorker.restart(); }
    public static final String CREDITS = "Created by Walter Miles the Great.";
    static final int STATUS_MODE = 4096;
    static final int MAX_QUEUE_SHOWN = 15;

    private final BotConfig cfg;
    private final Platform pf;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final ExecutorService lookups = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "parekoy-lookup");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: not the low priority of the thread that made it
        return t;
    });
    /** Looks up the next song ahead of time, apart from the user's own requests. */
    private final ExecutorService prefetcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "parekoy-prefetch");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: not the low priority of the thread that made it
        return t;
    });
    private final Player player;
    private volatile boolean running = true;
    /** 0.24: qq was typed; when the bot has stopped, the whole app closes (Python os._exit). */
    private volatile boolean quitRequested;
    private volatile TeamTalk5 tt;

    // connection state (bot thread)
    private volatile boolean inChannel;
    private boolean connecting;
    private long handshakeDeadline, joinDeadline;
    /** 1.9.22: how long a connect, a login or the first channel join may go unanswered before the
     *  bot gives up on it and tries again (it used to wait forever, with the screen saying
     *  "Connecting..." and nothing playing). Generous, so a slow server is not cut off too early. */
    private static final long HANDSHAKE_TIMEOUT_NS = java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
    private static final long JOIN_TIMEOUT_NS = java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
    private long reconnectAt;
    private int reconnectDelay = 5000;
    private int loginCmd = -1, joinCmd = -1;
    private String lastError = "";

    // playback state (bot thread)
    private int volume;
    private Track current;          // playing now
    private Track loading;          // being looked up or starting
    private Replier loadingReply;   // who to tell when it starts or fails (null: nobody)
    private int loadSeq;
    private long loadStartedAt;     // when the song now loading was asked for (for the log)
    /** 0.26: s was pressed while x had the song paused: the song s moves on to starts paused. */
    private boolean holdOnStart;
    /** 0.9, Python's PlaylistManager: the queue holds the playing song too, at pmIndex (-1: none). */
    private final List<Track> queue = new ArrayList<>();
    /** 1.2 b: the songs that played before the one on now (newest last), as requests to play again. */
    private final java.util.ArrayDeque<Track> history = new java.util.ArrayDeque<>();
    /** 1.2 b: songs b stepped back from (the next one first); n and the end of a song play these
     *  before the queue goes on, so n returns to where b started, like a media player. */
    private final java.util.ArrayDeque<Track> forward = new java.util.ArrayDeque<>();
    /** 1.2: the last song (or station) that started. */
    private Track lastStarted;
    static final int HISTORY_MAX = 50;
    /** 1.1: the song and queue saved before the phone closed the app, played once the bot is back in its channel. */
    private Map<String, Object> resumePending;
    private long nextResumeSave;
    // 1.1 watchdog: the last song that stalled, when, and stalls of TeamTalk itself
    private long nextWatchdog;
    private String stallKey = "";
    private long stallAt;
    private final java.util.ArrayDeque<Long> ttStalls = new java.util.ArrayDeque<>();
    /** Two stalls of one song within this time: the song is skipped. */
    static final long STALL_AGAIN_MS = 180_000;
    private String lastResumeSaved = "";
    private long lastQueueSig = Long.MIN_VALUE;
    private String resumeQueueText = "";
    private int pmIndex = -1;
    private int pmMode = 2;            // Python: 2 once, 3 repeat one, 4 repeat all
    private boolean pmShuffle;
    private final java.util.Random rng = new java.util.Random();
    // Python search_results / search_index / _search_keyword: n and b move along these.
    private List<YouTube.MixEntry> searchResults = new ArrayList<>();
    private int searchIndex;
    private String searchKeyword = "";
    private String lastSearch = "";    // "yt", "bili" or "ap" (1.3): the list nn and bb move along
    private int searchSeq;
    // Python _interrupted_queue: a u link played over the queue, which comes back after it.
    private List<Track> intQueue;
    private int intIndex = -1;
    private Track intItem;
    private double intPos;
    // Python crossfade: the song the queue moved on to while the one playing fades out.
    private Track xfItem;
    /** 1.5: the song someone asked for that's opening (and blends in) while the song on now plays on. */
    private Player.Session blendSession;
    private boolean lastWasYouTube;
    private Player.Session xfFrom;
    private boolean xfStarted;

    // st, lock, rs (bot thread) - Python 3.3 custom_status, locked, _pending_rs
    private String customStatus;
    private boolean locked;
    private final List<String> admins = new ArrayList<>();
    private final Map<Integer, Object[]> rsState = new HashMap<>(); // uid -> {step, seconds, label}
    private int rsSeq;                  // a newer rs countdown replaces an older one
    private boolean rsBroadcastFailed;  // log a refused broadcast only once per countdown
    private final java.util.Set<Integer> rsBroadcastCmds = new java.util.HashSet<>();
    private boolean rsRestarting;       // waiting the 5 seconds between disconnect and reconnect

    // autoplay (bot thread)
    private boolean autoplay;
    /** 0.17, Python search_provider == "ytm": song searches and autoplay use YouTube Music. */
    private volatile boolean ytm;
    private Track autoNext;            // looked-up pick for when the queue runs out
    private boolean autoBusy;          // a pick is being looked up
    private boolean autoWaiting;       // the song ended and we're waiting for that pick
    private int autoFails;
    private String lastPlayedId = "";
    private String lastPlayedTitle = "";
    /** 0.9, Python autoplay_history: every video played or picked while this server runs, never trimmed. */
    private final java.util.LinkedHashSet<String> played = new java.util.LinkedHashSet<>();
    /** 0.9: the same songs by name (the DJ master list's way of matching), so another upload of a
     *  song that already played (its lyric video, audio or live version) doesn't come back either. */
    private final java.util.Set<String> playedKeys = new java.util.HashSet<>();
    private String mixSeed = "";
    private List<YouTube.MixEntry> mixCache = new ArrayList<>();
    /** 0.15: the artists of the last songs that played (newest last), so autoplay moves on to other artists. */
    private final java.util.ArrayDeque<String> recentArtists = new java.util.ArrayDeque<>();
    static final int AUTO_ARTIST_MEMORY = 6;
    /** 0.15: the Mixes of the last few songs, newest last, so a Mix full of one artist can borrow from the others. */
    private final java.util.LinkedHashMap<String, List<YouTube.MixEntry>> mixLists = new java.util.LinkedHashMap<>();
    private final Map<Integer, StringBuilder> partial = new HashMap<>();

    // rf: the radio list being played (n moves along it), like Python's search_results
    private Radio.Listing radioList;
    private int radioFails;

    // dl: MP3s being made and uploaded
    /** u/p with a playlist or channel link: fetching every entry can take a while, so it gets its
     *  own thread and doesn't hold up song lookups. */
    private final ExecutorService listFetcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "parekoy-playlist-link");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: not the low priority of the thread that made it
        return t;
    });
    /** 1.0: p's search for n/b runs beside the song's own lookup, like Python's two phases (it
     *  used to wait in line before it on lookups), and its first title is p's "Now Playing". */
    private final ExecutorService searches = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "parekoy-search");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: not the low priority of the thread that made it
        return t;
    });
    private final ExecutorService downloads = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "parekoy-download");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);   // 1.9.2: not the low priority of the thread that made it
        return t;
    });
    private static final class Upload {
        String path, name;
        int chan, cmd;
        Replier reply;
        /** "mp3" (dl: removed from the channel after 5 minutes), "playlist" (glp), "zip" (dlp),
         *  "wattpad" (wp: removed from the channel after 3 minutes). */
        String kind = "mp3";
        Runnable onDone;      // dlp: its own reply when the zip is up
        Runnable onFail;      // dlp: clean-up when the zip didn't go up
    }
    private final Map<String, Upload> uploads = new HashMap<>(); // by the local file path
    static final long WP_KEEP_MS = Long.getLong("parekoy.wpKeepMs", 180_000L); // Python: 3 minutes

    /** 0.13 wp: Python's wattpad_state for one user. */
    private static final class WpState {
        String step = "WAITING_LINK", url, format;
        boolean images;
    }
    private final Map<Integer, WpState> wpState = new HashMap<>();

    /** 0.14 ly: Python's lyrics_state for one user. */
    private static final class LyState {
        String step, lyrics, title;
        List<String[]> sourcesFound; // {name, text}, while it waits for the source
    }
    private final Map<Integer, LyState> lyricsState = new HashMap<>();
    /** 0.16, Python bring_state: an admin's br or rv menu, waiting for the number they pick. */
    private final Map<Integer, BringState> bringState = new HashMap<>();

    /** 0.16: one channel with people in it, for br and rv (Python's sources entries). */
    static final class BringSource {
        int id;
        String name;
        final List<Integer> uids = new ArrayList<>();
        final List<String> names = new ArrayList<>();
    }

    static final class BringState {
        List<BringSource> channels;
        int targetCid;
        boolean reverse; // Python mode "reverse" (rv), else "bring"
    }
    /** Python last_search_query: what each user last played with p, for ly with nothing after it. */
    private final Map<Integer, String> lastSearchQuery = new HashMap<>();
    static final long DL_KEEP_MS = Long.getLong("parekoy.dlKeepMs", 300_000L); // Python removes the upload after 5 minutes

    // fw: the user the bot follows from channel to channel
    private int followUid;
    private int followRequester;
    private String followName = "";
    private int followPendingCid, followFailedCid, followJoinCmd = -1;
    private long followPendingAt, followMissingSince, nextFollowTick;
    static final long FOLLOW_JOIN_WAIT_MS = 4000;

    // 0.23, Python _autopause_loop: pause while nobody else is in the bot's channel, resume when
    // someone comes in. First check 5 s after start, then every 3 s.
    private boolean autoPaused;
    private long nextAutoPauseTick;
    static final long AUTOPAUSE_FIRST_MS = 5000, AUTOPAUSE_EVERY_MS = 3000;

    // auto follow: on when the server's Channel (join) box is empty, like Python's
    // _auto_follow_crowd_loop. The bot goes where the people are.
    private boolean autoFollow;
    private int afLastKnown;          // the channel the bot was last seen in (0: not yet)
    private int afPinned;             // put here by someone: stay while people are here
    private long afPinnedAt;          // when it was pinned (a grace time starts then)
    private long afEmptySince;        // the pinned channel has been empty since then
    private int afPendingCid, afJoinCmd = -1; // our own move, on its way
    private long afPendingAt, nextAfTick;
    private final Map<Integer, Long> afFailed = new HashMap<>(); // channel -> try again after
    private String afRejoinPath = "";  // after a reconnect: the channel to go back to
    private String afLastReport = "";  // the last "why it stayed" line, so it isn't logged again
    private boolean afCantSeeAll;      // the account can't see users in other channels
    static final long AF_TICK_MS = Long.getLong("parekoy.afTickMs", 3000L);
    static final long AF_PIN_GRACE_MS = Long.getLong("parekoy.afGraceMs", 20000L);
    static final long AF_EMPTY_CONFIRM_MS = 5000;
    static final long AF_JOIN_WAIT_MS = 5000;
    static final long AF_RETRY_MS = 60000;

    // il: the Bilibili.tv results being played (n moves along them), like Python's search_results
    private List<Bilibili.Result> biliList;
    private int biliIndex;
    // 2.12: the SoundCloud and Dailymotion results being played (nn and bb move along them)
    private List<YouTube.MixEntry> scList;
    private int scIndex;
    private List<YouTube.MixEntry> dmList;
    private int dmIndex;
    private List<Aparat.Result> apList;      // 1.3: ap's results, for nn and bb
    private List<Filo.Result> flList;        // 1.9: fl's results, for nn and bb
    private int flIndex;
    private int apIndex;
    private List<Ahangify.Result> ahList;    // 1.4: ah's results, for nn and bb
    private List<AdultVideo.Result> adultList;
    private int adultIndex;
    private AdultVideo.Site adultSite;
    private int ahAutoTries;                 // 1.7: other copies tried by itself for this search
    private final java.util.Set<String> ahTriedSongs = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private int ahRealTries;                 // 1.8.1: copies that really failed (not the same file again) // 1.8.1: song ids tried for this search
    private String ahFirstErr;               // 1.8.1: why the first copy failed
    private int ahIndex;

    // playlists (pl, ad, pln, del, glp, dlp): the next message of that user answers a question
    private Playlists playlists;
    private static final class PlState {
        String step;              // ADDING, CREATING, CREATING_AND_ADDING, PLAYING, GETTING, DELETING, DELETING_SELECT_TRACK
        String playlist;          // DELETING_SELECT_TRACK: the playlist picked
        Map<String, Object> track; // ADDING: the song to add
    }
    private final Map<Integer, PlState> plState = new HashMap<>();
    /** Python's _pending_playlist_confirm: the questions after u/p with a YouTube playlist link. */
    private static final class LinkState {
        String step = "choose_action"; // choose_action, choose_existing, confirm_new_name
        String url, title, suggested;
        List<String[]> videos;      // {link, title}
    }
    private final Map<Integer, LinkState> linkState = new HashMap<>();
    private static final class DlpState {
        String step = "choose_playlist";
        String name;
        List<Map<String, Object>> tracks;
        String media;
    }
    private final Map<Integer, DlpState> dlpState = new HashMap<>();
    private boolean dlpBusy;
    static final long DLP_KEEP_MS = Long.getLong("parekoy.dlpKeepMs", 2_700_000L); // Python: 45 minutes
    static final long GLTT_KEEP_MS = Long.getLong("parekoy.glttKeepMs", 180_000L); // 1.0, Python _gltt_cleanup: 3 minutes

    // small timers run on the bot thread
    private final List<Object[]> timers = new ArrayList<>();
    /** Guess the Song session; every selected video/song is reserved before playback. */
    private final GuessSongGame guessSong = new GuessSongGame();
    private long guessSessionGeneration;
    private long guessEndingToken;
    /** DJ show state is independent of the Guess the Song session. */
    private final DjSession dj = new DjSession();
    private String djLastSlot = "";
    private long djGeneration;
    private boolean djSavedRepeatMode;
    private int djPreviousRepeatMode;
    private List<Track> djSavedQueue;
    private ArrayDeque<Track> djSavedForward;
    private int djSavedPmIndex;
    private final java.util.Random djRandom = new java.util.Random();
    private final DjRotation djRotation;
    private int djNoCandidatePasses;

    /** 2.0: how many tracks one DJ fill queues at once. It was 5, which is why a set was five
     *  songs long and then started again from the same five. */
    static final int DJ_SET_SIZE = 20;
    /** 2.0: a track cannot come back inside this window, however thin the pool is. Override with
     *  -Dparekoy.dj.repeatHours=N. */
    static final long DJ_REPEAT_WINDOW_MS =
            Math.max(1L, Long.getLong("parekoy.dj.repeatHours", 12L)) * 3600L * 1000L;

    /** 1.9.30: one volume for the stream and for Listen Mode, so both levels move together. */
    public int volume() { return volume; }

    /** 1.9.30: the same path the v command takes: clamp, apply, save for this server. */
    public void setVolume(int v) {
        volume = Math.max(0, Math.min(250, v));
        player.setVolume(volume);
        // Python: self.config['volume'] = v; self.manager.save() - the server keeps it.
        cfg.volume = volume;
        pf.saveVolume(volume);
        pf.log("Volume " + volume + "% saved for this server");
    }

    public ParekoyBot(BotConfig cfg, Platform pf) {
        this.cfg = cfg;
        this.pf = pf;
        this.volume = Math.max(0, Math.min(250, cfg.volume));
        this.player = new Player(pf, this, this);
        player.setVolume(volume);
        player.setCrossfade(cfg.crossfade);   // Python: crossfade_seconds from the server's settings
        player.setLeveling(cfg.audioLeveling);
        this.autoplay = cfg.autoplay;
        this.ytm = cfg.ytm;
        this.resumePending = Resume.parse(cfg.resumeState, System.currentTimeMillis());
        this.resumeQueueText = cfg.resumeQueue;
        this.customStatus = cfg.status == null ? "" : cfg.status;
        if (cfg.admins != null) for (String a : cfg.admins) if (a != null && !a.trim().isEmpty()) admins.add(a.trim());
        this.autoFollow = cfg.channel == null || cfg.channel.trim().isEmpty();
        // 1.9.2: a bot the phone closed (OPPO, realme, vivo...) goes back to the channel it was in
        if (resumePending != null && autoFollow) {
            String ch = Json.str(resumePending, "chan");
            if (!ch.isEmpty()) afRejoinPath = ch;
        }
        java.io.File pd = cfg.playlistDir == null || cfg.playlistDir.isEmpty()
                ? new java.io.File(new java.io.File(pf.workDir(), "Parekoy"), "playlist")
                : new java.io.File(cfg.playlistDir);
        this.playlists = new Playlists(pd);
        this.djRotation = new DjRotation(DjRotation.storeFile(pf.persistentDir(), cfg.host, cfg.tcpPort), pf::log);
        final java.io.File parekoyDir = pd.getAbsoluteFile().getParentFile();
        player.setAudioLog(parekoyDir, (cfg.host == null ? "" : cfg.host) + ":" + cfg.tcpPort); // 1.6.1 parekoy_audio.log
        Ahangify.debugDir = parekoyDir; // 1.8.1 ahangify_debug.log
        this.clock = new TimeClock(pf, parekoyDir, cfg.timePack); // 0.19 Bot Clock
        this.timeInterval = Math.max(0, cfg.timeAnnounce);
        this.jail = new Jail(new Jail.Host() {
            public dk.bearware.TeamTalkBase tt() { return tt; }
            public void log(String s) { pf.log(s); }
            public void sendPrivate(int uid, String text) { ParekoyBot.this.sendPrivate(uid, text); }
            public void sendChannelTo(int cid, String text) { send(TextMsgType.MSGTYPE_CHANNEL, 0, cid, text); }
            public String botName() {
                User me = new User();
                try { if (tt.getUser(tt.getMyUserID(), me) && me.szNickname != null && !me.szNickname.trim().isEmpty()) return me.szNickname; }
                catch (Throwable ignored) { }
                return cfg.nickname == null || cfg.nickname.trim().isEmpty() ? "Bot" : cfg.nickname;
            }
            public String clientName() { return ParekoyBot.clientName(); }
            public java.io.File parekoyDir() { return parekoyDir; }
            public java.io.File sharedDir() { return cfg.sharedDir == null || cfg.sharedDir.isEmpty() ? null : new java.io.File(cfg.sharedDir); }
            public boolean storageAccess() { return cfg.storageAccess; }
        });
    }

    /** 0.15: Python's banned-word filter and jail (filter.txt in the Parekoy folder). */
    private final Jail jail;

    public void shutdown() { running = false; }

    /** Exit: stop the always-loaded yt-dlp at once (the bots have been told to stop). */
    public static void stopYtWorker() { YtWorker.shutdownAll(); }

    public static boolean ytWorkerAlive() { return YtWorker.alive(); }

    public boolean isRunning() { return running; }

    // ------------------------------------------------------------------ main loop

    private static boolean leftoversCleaned;

    /** 1.0 fix: an upload's phone copy is deleted when the transfer ends, so when the app was closed
     *  mid-upload, dl MP3s, dlp zips and gltt .tt files (which hold a login) stayed in the app's
     *  storage for good. The first bot of each app start removes them (no other bot runs yet). */
    private static synchronized void cleanLeftoverUploads(Platform pf) {
        if (leftoversCleaned) return;
        leftoversCleaned = true;
        try {
            int n = 0;
            File w = pf.workDir();
            for (File d : new File[]{new File(w, "parekoy-dl"), new File(w, "gltt")}) {
                File[] fs = d.listFiles();
                if (fs != null) for (File f : fs) if (f.isFile() && f.delete()) n++;
            }
            File[] zs = w.listFiles((dir, name) -> name.matches(".+_[0-9a-f]{8}\\.zip"));   // dlp zips only
            if (zs != null) for (File f : zs) if (f.isFile() && f.delete()) n++;
            // dlp's per-playlist work folder ("<name>_<8 hex>"), left when the app closed mid-download
            File[] ds = w.listFiles((dir, name) -> name.matches(".+_[0-9a-f]{8}"));
            if (ds != null) for (File d : ds) if (d.isDirectory()) { deleteTree(d); n++; }
            if (n > 0) pf.log("Removed " + n + " file(s) left over from unfinished uploads");
        } catch (Throwable e) {
            pf.log("Leftover clean-up: " + e);
        }
    }

    @Override public void run() {
        pf.log("Parekoy Android " + version() + " starting: " + cfg.describe() + (autoplay ? ", autoplay on" : ""));
        pf.log(autoFollow ? "Auto follow: ON (the Channel box is empty)"
                : "Auto follow: OFF (the Channel box has \"" + cfg.channel.trim() + "\"; empty it to turn auto follow on)");
        cleanLeftoverUploads(pf);
        // Load yt-dlp now, in the background, so the first song doesn't wait for it.
        YtWorker.acquire(pf);
        try {
            tt = new TeamTalk5();
        } catch (Throwable e) {
            pf.log("Could not load TeamTalk: " + e);
            pf.onState("Error: could not load TeamTalk (" + e.getMessage() + ")");
            running = false;
            return;
        }
        connect();
        nextAutoPauseTick = System.currentTimeMillis() + AUTOPAUSE_FIRST_MS; // Python: wait for the bot to join first
        TTMessage msg = new TTMessage();
        while (running) {
            try {
                if (tt.getMessage(msg, 50)) handle(msg);
                Runnable r;
                while ((r = tasks.poll()) != null) r.run();
                long now = System.currentTimeMillis();
                checkConnectionTimeouts();
                runTimers(now);
                jail.tick();
                sharedTick(now);
                clockTick();
                djTick();
                if (now >= nextAutoPauseTick) {
                    nextAutoPauseTick = now + AUTOPAUSE_EVERY_MS;
                    autoPauseTick();
                }
                if (followUid != 0 && now >= nextFollowTick) {
                    nextFollowTick = now + 1000;
                    followTick();
                }
                if (autoFollow && now >= nextAfTick) {
                    nextAfTick = now + AF_TICK_MS;
                    autoFollowTick(now);
                }
                if (now >= nextWatchdog) {
                    nextWatchdog = now + 1000;
                    try { player.blendTick(now); lingerTick(now); } catch (Throwable e) { pf.log("Blend check error: " + e); }
                    try { watchdogTick(now); } catch (Throwable e) { pf.log("Watchdog error: " + e); }
                }
                if (now >= nextResumeSave) {
                    nextResumeSave = now + RESUME_SAVE_MS;
                    resumeSaveTick(now);
                }
                if (!connecting && !inChannel && !rsRestarting && reconnectAt > 0 && System.currentTimeMillis() >= reconnectAt) {
                    reconnectAt = 0;
                    connect();
                }
            } catch (Throwable e) {
                pf.log("Error in bot loop: " + e);
            }
        }
        pf.log("Stopping");
        try { pf.saveResume(null); pf.saveResumeQueue(null); } catch (Throwable ignored) { } // stopped on purpose: nothing to resume
        geminiShutdown();
        player.stop();
        lookups.shutdownNow();
        prefetcher.shutdownNow();
        downloads.shutdownNow();
        listFetcher.shutdownNow();
        searches.shutdownNow();
        YtWorker.release();
        inChannel = false;
        premium.closeAudio();   // 1.8: channel audio off before TeamTalk closes
        // 1.8: wait (at most 3 s) for any sound thread still inside TeamTalk, then close it; no
        // TeamTalk call can start after this
        boolean locked = false;
        try { locked = ttGate.writeLock().tryLock(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        ttClosed = true;
        try {
            tt.doLogout();
            tt.disconnect();
            tt.closeTeamTalk();
        } catch (Throwable ignored) {
        } finally {
            if (locked) ttGate.writeLock().unlock();
        }
        synchronized (pendingMp3) {
            for (File f : pendingMp3) deleteDownload(f);
            pendingMp3.clear();
        }
        for (Upload up : uploads.values()) deleteDownload(new File(up.path));
        uploads.clear();
        pf.onState("Stopped");
        pf.log("Stopped");
        if (quitRequested) {
            // Python: time.sleep(2) after stop(), then os._exit(0) ends every bot and the program
            pf.log("Closing the app in 2 seconds (qq)");
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            pf.quitApp();
        }
    }

    private void post(Runnable r) { tasks.add(r); }

    // ------------------------------------------------------------------ 0.21 extras (Premium.java)

    /** Listen Mode, Mic Talk-Through, Full Server View and Merge Server for this bot. */
    public final Premium premium = new Premium(this);

    void postTask(Runnable r) { tasks.add(r); }
    Platform pfRef() { return pf; }
    dk.bearware.TeamTalkBase ttRef() { return tt; }
    Player playerRef() { return player; }
    Jail jailRef() { return jail; }
    int myId() {
        if (ttClosed || !ttGate.readLock().tryLock()) return 0;
        try { return tt == null || ttClosed ? 0 : tt.getMyUserID(); } catch (Throwable e) { return 0; } finally { ttGate.readLock().unlock(); }
    }
    boolean loggedIn() { try { return tt != null && (tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) != 0; } catch (Throwable e) { return false; } }
    String cfgName() { return cfg.host + ":" + cfg.tcpPort + (cfg.nickname == null || cfg.nickname.isEmpty() ? "" : " (" + cfg.nickname + ")"); }
    int followingUid() { return followUid; }
    void sendText(int type, int toUser, int channel, String text) { send(type, toUser, channel, text); }

    /** Server Browser's Join This Channel: with auto follow on, the bot stays there while people are. */
    void pinChannel(int cid) { if (autoFollow) afPin(cid, System.currentTimeMillis()); }

    /** Server Browser's Follow This User / Stop Following (Python _ctx_toggle_follow). */
    String toggleFollowFromPanel(int uid) {
        User u = new User();
        String name = tt.getUser(uid, u) ? (u.szNickname != null && !u.szNickname.isEmpty() ? u.szNickname : u.szUsername) : "User " + uid;
        if (followUid == uid) {
            stopFollowing();
            pf.log("Server Browser: stopped following " + name + " (context menu).");
            return "Stopped following " + name + ".";
        }
        stopFollowing();
        followUid = uid;
        followName = name;
        followRequester = 0;
        pf.log("Server Browser: now following " + name + " (context menu).");
        followCheck(u.nChannelID);
        nextFollowTick = System.currentTimeMillis() + 1000;
        return "Now following " + name + ".";
    }

    /** Server Browser's Upload File...: to the bot's own channel. */
    void uploadFromPanel(File f, Premium.Result r) {
        upload(f, s -> r.done(s.startsWith("Uploaded"), s), "file", null, null);
    }

    private void connect() {
        connecting = true;
        handshakeDeadline = System.nanoTime() + HANDSHAKE_TIMEOUT_NS;
        inChannel = false;
        pf.onState("Connecting to " + cfg.host + ":" + cfg.tcpPort + "...");
        pf.log("Connecting to " + cfg.host + ":" + cfg.tcpPort + " (UDP " + cfg.udpPort + (cfg.encrypted ? ", encrypted" : "") + ")");
        tt.disconnect();
        if (!tt.connect(cfg.host, cfg.tcpPort, cfg.udpPort, 0, 0, cfg.encrypted)) {
            pf.log("Could not start connecting (check the host and port)");
            connectionDown("could not connect");
        }
    }

    private void connectionDown(String why) {
        boolean wasIn = inChannel;
        jail.onDisconnected();
        connecting = false;
        inChannel = false;
        loginCmd = joinCmd = -1;
        joinDeadline = 0;
        followJoinCmd = -1;
        followPendingCid = 0;
        if (autoFollow) afConnectionDown();
        failUploads("Not connected.");
        tt.disconnect();
        reconnectAt = System.currentTimeMillis() + reconnectDelay;
        pf.log("Connection " + why + "; trying again in " + reconnectDelay / 1000 + " s"
                + (current != null ? " (song paused: " + current.title + ")" : ""));
        pf.onState("Reconnecting in " + reconnectDelay / 1000 + " s (" + why + ")"
                + (lastError.isEmpty() ? "" : ": " + lastError));
        reconnectDelay = Math.min(30000, reconnectDelay * 2);
        if (wasIn) reconnectDelay = 5000;
    }

    private void checkConnectionTimeouts() {
        long now = System.nanoTime();
        boolean connectDue = connecting && now - handshakeDeadline >= 0;
        boolean joinDue = joinCmd > 0 && now - joinDeadline >= 0;
        if (!connectDue && !joinDue) return;   // the bot loop calls this all the time: stay cheap
        boolean auth;
        int myChan;
        try { auth = loggedIn(); myChan = tt == null ? 0 : tt.getMyChannelID(); }
        catch (Throwable e) { auth = false; myChan = 0; }
        if (connectDue) {
            if (auth) {
                // the event went missing but the connection is really up: carry on from here
                pf.log("Login event didn't arrive; the server says the bot is in, so carrying on");
                if (myChan > 0) { connecting = false; loginCmd = -1; updateInChannel(); }
                else onLoggedIn();
                return;
            }
            lastError = loginCmd > 0 ? "server did not finish logging in" : "server did not answer";
            pf.log("Connection timed out (" + lastError + ")");
            connectionDown("timed out");
        } else if (joinDue) {
            if (auth && myChan > 0) { updateInChannel(); return; }   // joined, the reply was lost
            initialJoinFailed("no answer from the server");
        }
    }

    private void initialJoinFailed(String why) {
        joinCmd = -1;
        joinDeadline = 0;
        if (autoFollow) {
            afJoinFailed(why);
            nextAfTick = System.currentTimeMillis() + 500;
        } else {
            lastError = "could not join " + (cfg.channel == null || cfg.channel.isEmpty() ? "/" : cfg.channel) + ": " + why;
            pf.log(lastError);
            pf.onState("Connected, but " + lastError);
        }
    }

    private void handle(TTMessage m) {
        try { premium.onEvent(m); } catch (Throwable e) { pf.log("Premium event error: " + e); }
        switch (m.nClientEvent) {
            case ClientEvent.CLIENTEVENT_CON_SUCCESS:
                if (!connecting || loginCmd > 0) break;
                handshakeDeadline = System.nanoTime() + HANDSHAKE_TIMEOUT_NS;
                pf.log("Connected, logging in as " + (cfg.username.isEmpty() ? "(no username)" : cfg.username));
                pf.onState("Logging in...");
                loginCmd = tt.doLoginEx(bmp(cfg.nickname), cfg.username, cfg.password, clientName());
                if (loginCmd <= 0) {
                    lastError = "login request could not be sent";
                    connectionDown("login failed");
                }
                break;
            case ClientEvent.CLIENTEVENT_CON_FAILED:
                lastError = "server did not answer";
                connectionDown("failed");
                break;
            case ClientEvent.CLIENTEVENT_CON_CRYPT_ERROR:
                lastError = "encryption error, check the Encrypted switch";
                connectionDown("failed");
                break;
            case ClientEvent.CLIENTEVENT_CON_LOST:
                lastError = "";
                connectionDown("lost");
                break;
            case ClientEvent.CLIENTEVENT_CMD_MYSELF_LOGGEDIN:
                if (connecting && loginCmd > 0) onLoggedIn();
                break;
            case ClientEvent.CLIENTEVENT_CMD_MYSELF_KICKED:
                lastError = "kicked";
                pf.log("Kicked from the server or channel");
                connectionDown("kicked");
                break;
            case ClientEvent.CLIENTEVENT_CMD_MYSELF_LOGGEDOUT:
                if (running) connectionDown("logged out");
                break;
            case ClientEvent.CLIENTEVENT_CMD_ERROR: {
                ClientErrorMsg e = m.clienterrormsg;
                String text = e == null ? "" : e.szErrorMsg;
                pf.log("Server error " + (e == null ? "" : e.nErrorNo) + ": " + text);
                if (bmRefused(m.nSource, text)) {
                    // 1.9.1: a bm broadcast was refused; its sender was told
                } else if (broadcastRefused(m.nSource, text)) {
                    // 0.18: a request or dedication broadcast went to the channel instead
                } else if (rsBroadcastCmds.remove(m.nSource)) {
                    // Python: a refused restart broadcast (no broadcast right) is logged once
                    if (!rsBroadcastFailed) {
                        rsBroadcastFailed = true;
                        pf.log("Restart broadcast failed (will keep retrying each interval, but only logging this once): " + text);
                    }
                } else if (loginCmd > 0 && m.nSource == loginCmd) {
                    lastError = "login refused: " + text;
                    connectionDown("login refused");
                    reconnectDelay = 30000;   // as before: a wrong password waits 30 s before the next try
                } else if (joinCmd > 0 && m.nSource == joinCmd) {
                    initialJoinFailed(text);
                } else if (m.nSource == followJoinCmd && followJoinCmd > 0) {
                    onFollowJoinFailed(text);
                } else if (m.nSource == afJoinCmd && afJoinCmd > 0) {
                    afJoinFailed(text);
                } else {
                    onUploadCmdError(m.nSource, e == null ? 0 : e.nErrorNo, text);
                }
                break;
            }
            case ClientEvent.CLIENTEVENT_CMD_USER_TEXTMSG:
                if (m.textmessage != null) onText(m.textmessage);
                break;
            case ClientEvent.CLIENTEVENT_CMD_USER_LOGGEDIN:
                if (m.user != null) jail.onUserLoggedIn(m.user);   // 0.15: Python's filter and jail
                // 1.4 MOTD, as in Python: only when the server put them straight into the bot's channel at login
                if (m.user != null && m.user.nChannelID > 0 && m.user.nChannelID == tt.getMyChannelID()) maybeSendMotd(m.user);
                if (m.user != null) deliverPendingPms(m.user);    // 0.19 pm for people who were offline
                break;
            case ClientEvent.CLIENTEVENT_CMD_USERACCOUNT:
                if (acctCollecting && m.useraccount != null) synchronized (acctList) { acctList.add(m.useraccount); acctLastAt = System.currentTimeMillis(); }
                break;
            case ClientEvent.CLIENTEVENT_CMD_USER_JOINED:
            case ClientEvent.CLIENTEVENT_CMD_USER_UPDATE:
                if (m.nClientEvent == ClientEvent.CLIENTEVENT_CMD_USER_JOINED && m.user != null) {
                    Integer pc = userChan.put(m.user.nUserID, m.user.nChannelID);
                    jail.onUserJoined(m.user);
                    deliverPendingPms(m.user);                    // 0.19, Python tries again on join
                    // 1.4 MOTD, Python's main place: someone really came into the bot's channel
                    if (m.user.nChannelID > 0 && m.user.nChannelID == tt.getMyChannelID()) maybeSendMotd(m.user);
                    guardLockedJoin(m.user, pc == null ? 0 : pc); // 0.19 lc
                }
                if (m.user != null && m.user.nUserID == tt.getMyUserID()) updateInChannel();
                else if (m.user != null && followUid != 0 && m.user.nUserID == followUid) followCheck(m.user.nChannelID);
                else if (m.user != null) afSoon();
                if (gem != null && m.user != null) {
                    if (m.nClientEvent == ClientEvent.CLIENTEVENT_CMD_USER_UPDATE) premium.forgetNick(m.user.nUserID);
                    postTask(this::geminiCheckChannel);
                }
                break;
            case ClientEvent.CLIENTEVENT_CMD_USER_LOGGEDOUT:
                if (gem != null) postTask(this::geminiCheckChannel);
                jail.onUserLoggedOut(m.user);
                if (m.user != null) userChan.remove(m.user.nUserID);
                if (m.user != null && followUid != 0 && m.user.nUserID == followUid) {
                    int req = followRequester;
                    pf.log("Follow: " + followName + " logged out; stopped following");
                    stopFollowing();
                    if (req != 0 && req != m.user.nUserID)
                        sendPrivate(req, "The user I was following just logged out \u2014 I've stopped following them.");
                }
                break;
            case ClientEvent.CLIENTEVENT_FILETRANSFER:
                if (m.filetransfer != null) onFileTransfer(m.filetransfer);
                break;
            case ClientEvent.CLIENTEVENT_CMD_USER_LEFT:
                if (m.user != null && m.user.nUserID == tt.getMyUserID()) updateInChannel();
                else afSoon();
                if (gem != null) postTask(this::geminiCheckChannel);
                break;
            case ClientEvent.CLIENTEVENT_AUDIOINPUT:
                if (m.audioinputprogress != null)
                    player.onAudioInput(m.audioinputprogress.nStreamID,
                            m.audioinputprogress.uQueueMSec, m.audioinputprogress.uElapsedMSec);
                break;
            case ClientEvent.CLIENTEVENT_INTERNAL_ERROR:
                if (m.clienterrormsg != null) pf.log("TeamTalk internal error: " + m.clienterrormsg.szErrorMsg);
                break;
            default:
                break;
        }
    }

    private void onLoggedIn() {
        connecting = false;
        loginCmd = -1;
        reconnectDelay = 5000;
        lastError = "";
        pf.log("Logged in");
        jail.loadFilter();   // 0.15: Python loads filtermessages.txt when the bot starts
        refreshStatus();
        String path = cfg.channel == null ? "" : cfg.channel.trim();
        int chan;
        if (autoFollow) {
            // Python joins root first; the crowd check then takes the bot to the people. After a
            // reconnect it goes straight back to the channel it was in, if that is still there.
            chan = 0;
            if (!afRejoinPath.isEmpty()) {
                chan = tt.getChannelIDFromPath(afRejoinPath);
                if (chan > 0) path = afRejoinPath;
            }
            if (chan <= 0) { chan = tt.getRootChannelID(); path = "/"; }
            afRejoinPath = "";
            afLastKnown = 0;
            afPinned = 0;
            afPendingCid = chan;
            afPendingAt = System.currentTimeMillis();
            afLastReport = "";
            afCheckRights();
            joinInitialChannel(chan, chan == tt.getRootChannelID() ? "" : cfg.channelPassword, path);
            // the first look comes as soon as the bot is in, see afArrived
            nextAfTick = System.currentTimeMillis() + AF_JOIN_WAIT_MS;
            pf.log("Joining " + path + " first (auto follow is on: the Channel box is empty)");
            return;
        }
        if (path.isEmpty() || path.equals("/")) chan = tt.getRootChannelID();
        else {
            if (!path.startsWith("/")) path = "/" + path;
            if (!path.endsWith("/")) path = path + "/";
            chan = tt.getChannelIDFromPath(path);
        }
        if (chan <= 0) {
            lastError = "no channel " + cfg.channel + " on this server";
            pf.log("No channel " + cfg.channel + "; staying where the server put me");
            pf.onState("Connected, but " + lastError);
            updateInChannel();
            return;
        }
        joinInitialChannel(chan, cfg.channelPassword, path);
    }

    private void joinInitialChannel(int channel, String password, String path) {
        pf.log("Joining " + (path.isEmpty() ? "/" : path));
        pf.onState("Joining " + (path.isEmpty() ? "/" : path) + "...");
        joinCmd = tt.doJoinChannelByID(channel, password);
        joinDeadline = System.nanoTime() + JOIN_TIMEOUT_NS;
        if (joinCmd <= 0) initialJoinFailed("the join request could not be sent");
    }

    private void updateInChannel() {
        int ch = tt.getMyChannelID();
        boolean was = inChannel;
        inChannel = ch > 0 && (tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) != 0;
        if (inChannel) { joinCmd = -1; joinDeadline = 0; }
        if (autoFollow && inChannel) afArrived(ch);
        if (inChannel && !was) {
            String path = tt.getChannelPath(ch);
            pf.log("In channel " + path + (current != null ? "; resuming " + current.title : ""));
            pf.onState("Running in " + path + " on " + cfg.host + nowPlayingSuffix());
            if (resumePending != null) restoreResume();
        }
    }

    // ------------------------------------------------------------------ 1.1: resume after the phone closed the app

    static final long RESUME_SAVE_MS = 5000;

    /** Writes down the song, where the listeners are in it, and the queue (only when it changed). */
    private void resumeSaveTick(long now) {
        if (resumePending != null) return; // not back yet: keep the old state
        String st;
        long sig = Resume.signature(queue);
        if (sig != lastQueueSig) {
            try { pf.saveResumeQueue(queue.isEmpty() ? null : Resume.queue(queue, sig)); lastQueueSig = sig; }
            catch (Throwable e) { pf.log("Couldn't save the queue for resuming: " + e); }
        }
        String chan = autoFollow ? myChannelPath() : null;
        if (current == null && queue.isEmpty() && (chan == null || chan.isEmpty())) st = "";
        else {
            double pos = current == null ? 0 : playPosition();
            st = Resume.state(current, Math.max(0, pos), sig, pmIndex, now, chan);
        }
        // the time stamp changes every save; compare without it so an idle bot writes nothing
        String key = st.replaceFirst("\\\"savedAt\\\":\\d+", "");
        if (key.equals(lastResumeSaved) && (st.isEmpty() || current == null)) return;
        lastResumeSaved = key;
        try { pf.saveResume(st.isEmpty() ? null : st); } catch (Throwable e) { pf.log("Couldn't save the resume point: " + e); }
    }

    /** 1.9.2: the channel the bot is in now, "" when none or root. */
    private String myChannelPath() {
        try {
            if (!inChannel) return "";
            int me = tt.getMyChannelID();
            if (me <= 0 || me == tt.getRootChannelID()) return "";
            String p = tt.getChannelPath(me);
            return p == null || p.equals("/") ? "" : p;
        } catch (Throwable e) {
            return "";
        }
    }

    /** Plays the saved song from where it was, with the saved queue, once the bot is back in a channel. */
    private void restoreResume() {
        Map<String, Object> st = resumePending;
        resumePending = null;
        if (current != null || loading != null) return; // someone already started something
        List<Track> q = Resume.queueOf(st, resumeQueueText);
        resumeQueueText = "";
        Track cur = Resume.fromItem(st.get("current"));
        if (cur == null && q.isEmpty()) return;
        queue.clear();
        queue.addAll(q);
        int idx = (int) Json.num(st, "pmIndex");
        pmIndex = q.isEmpty() ? -1 : Math.max(-1, Math.min(idx, q.size() - 1));
        if (cur == null) { pf.log("Resume: put back " + q.size() + " queued song(s)"); return; }
        pf.log("Resuming after the phone closed the app: " + cur.title
                + (cur.startAt > 0 ? " at " + fmtTime(cur.startAt) : "") + (q.isEmpty() ? "" : ", " + q.size() + " song(s) in the queue"));
        playItem(cur, null, false);
    }

    // ------------------------------------------------------------------ 1.1: watchdog for silent stalls

    /**
     * After hours on a server the bot could say "playing" with nothing going out: the YouTube link
     * ran out, ffmpeg hung on a dead connection, the player thread died, or TeamTalk stopped
     * taking audio after a reconnect. When the song has sent nothing for a few seconds while it
     * should, it's started again from the same point with a fresh link (lives and radio reconnect).
     * If the same song stalls again soon, the next song plays; if TeamTalk keeps refusing audio,
     * the bot reconnects to the server.
     */
    private void watchdogTick(long now) {
        if (!running || !inChannel || connecting || rsRestarting || loading != null) return;
        Player.Stall st = player.checkStall(now);
        if (st == null) return;
        Player.Session s = st.session;
        if (player.current() != s) return;
        Track t = s.track;
        if (st.notStarted) {
            pf.log("Watchdog: " + t.title + " didn't start (" + st.why + "); stopping that try");
            player.abort(s, "it didn't start (" + st.why + ")");
            return;
        }
        // ffmpeg went quiet for seconds: everything it gave was sent and heard, so the song goes on
        // from exactly there; otherwise from where the listeners are (never past what was decoded)
        double pos = st.teamTalk || !s.isAlive() ? Math.max(0, Math.min(s.heardPosition(), s.decodedSeconds()))
                : Math.max(0, s.decodedSeconds());
        pf.log("Watchdog: " + t.title + " says playing at " + fmtTime(pos) + " but " + st.why);
        if (st.teamTalk) {
            while (!ttStalls.isEmpty() && now - ttStalls.peekFirst() > STALL_AGAIN_MS) ttStalls.pollFirst();
            ttStalls.addLast(now);
            if (ttStalls.size() >= 2) {
                ttStalls.clear();
                pf.log("Watchdog: TeamTalk keeps refusing audio; reconnecting to the server (the song goes on from where it was)");
                rsRestart("audio stopped going out");
                return;
            }
        }
        recoverStall(s, pos, st.why);
    }

    /** Plays the stalled (or cut-off) song again from pos, or the next song if it already failed once. */
    private void recoverStall(Player.Session s, double pos, String why) {
        Track t = s.track;
        long now = System.currentTimeMillis();
        String key = t.webpageUrl != null && !t.webpageUrl.isEmpty() ? t.webpageUrl : t.streamUrl + "|" + t.title;
        boolean again = key.equals(stallKey) && now - stallAt < STALL_AGAIN_MS;
        stallKey = key;
        stallAt = now;
        if (again) {
            pf.log("Watchdog: " + t.title + " stalled again; playing the next song");
            stallKey = "";
            player.stop();
            current = null;
            loadStartedAt = now;
            advance();
            return;
        }
        boolean paused = player.isPaused();
        xfItem = null;
        xfFrom = null;
        xfStarted = false;
        boolean seekable = !t.live && !t.radio && t.duration > 0;
        double at = seekable ? Math.min(pos, Math.max(0, t.duration - 1)) : 0;
        if (!t.radio && t.webpageUrl != null && !t.webpageUrl.isEmpty()) {
            // a fresh link: YouTube's stream links stop working after some hours
            pf.log("Watchdog: starting " + t.title + " again" + (seekable ? " from " + fmtTime(at) : "") + " with a fresh link");
            Track req = Track.request(t.webpageUrl, t.requestedBy);
            req.link = true;
            req.bili = t.bili;
            req.requestedUid = t.requestedUid;
            req.title = t.title;
            req.keepTitle = true;
            req.fresh = true;
            req.source = t.source;
            req.auto = t.auto;
            req.startAt = at;
            holdOnStart = paused;
            playItem(req, null, false);
        } else {
            // radio or a direct link: open the same address again
            pf.log("Watchdog: " + (t.radio ? "reconnecting the station " : "opening again ") + t.title
                    + (seekable && at > 0 ? " from " + fmtTime(at) : ""));
            loadSeq++;
            t.startAt = at;
            loading = t;
            loadingReply = null;
            t.startPaused = paused;
            player.play(t);
        }
    }

    /** 1.1: the phone switched networks (Wi-Fi to mobile data and back): reconnect now instead of waiting. */
    public void networkChanged() {
        tasks.add(() -> {
            if (!running || connecting || inChannel || rsRestarting || reconnectAt <= 0) return;
            pf.log("Network changed: reconnecting now");
            reconnectAt = System.currentTimeMillis();
        });
    }

    static String statusSuffix(boolean djOn, String djName, boolean guessOn, String title, boolean paused) {
        if (djOn && djName != null && !djName.isEmpty()) return " - Parekoy radio - " + djName;
        if (guessOn) return " - playing Guess the Song";
        return title != null && !title.isEmpty() ? (paused ? " - paused: " : " - playing ") + title : "";
    }

    private String nowPlayingSuffix() {
        DjSchedule.Slot slot = dj.active() ? dj.slot() : null;
        return statusSuffix(slot != null, slot == null ? "" : slot.name, guessSong.active(),
                current == null ? "" : current.title, player.isPaused());
    }

    static String statusDisplay(boolean djOn, String djName, boolean guessOn, String title, boolean paused, String custom) {
        if (djOn && djName != null && !djName.isEmpty()) return "Parekoy radio - " + djName;
        if (guessOn) return "Guess the Song";
        return title != null && !title.isEmpty() ? (paused ? "\u23F8 " : "") + title : (custom == null ? "" : custom);
    }

    /** Python: the song's title while something plays, else the custom status (empty unless
     *  someone set one with st), with the gender suffix after it. */
    private void refreshStatus() {
        // 0.16, Python x: "⏸ title" while paused
        DjSchedule.Slot slot = dj.active() ? dj.slot() : null;
        String display = statusDisplay(slot != null, slot == null ? "" : slot.name, guessSong.active(),
                current == null ? "" : current.title, player.isPaused(), customStatus);
        changeStatus(display + genderSuffix());
        if (inChannel) pf.onState("Running in " + tt.getChannelPath(tt.getMyChannelID()) + " on " + cfg.host + nowPlayingSuffix());
    }

    // ------------------------------------------------------------------ Player.Sink

    @Override public boolean canTransmit() { return inChannel && running; }

    private volatile boolean monoCached;
    private volatile long monoAt;
    private final java.util.concurrent.atomic.AtomicBoolean monoChecking = new java.util.concurrent.atomic.AtomicBoolean();

    /** 1.6: is our channel's Opus codec mono? The audio thread only reads the remembered answer; the
     *  TeamTalk lookup runs on its own short thread at most every 5 s, so it can never hold up the sound. */
    @Override public boolean monoChannel() {
        long now = System.currentTimeMillis();
        if (now - monoAt >= 5000 && monoChecking.compareAndSet(false, true)) {
            monoAt = now;
            Thread th = new Thread(() -> {
                boolean gate = false;
                try {
                    TeamTalk5 t = tt;
                    boolean mono = false;
                    gate = !ttClosed && ttGate.readLock().tryLock();
                    if (t != null && gate && !ttClosed) {
                        int cid = t.getMyChannelID();
                        Channel c = new Channel();
                        if (cid > 0 && t.getChannel(cid, c) && c.audiocodec != null && c.audiocodec.nCodec == Codec.OPUS_CODEC
                                && c.audiocodec.opus != null) mono = c.audiocodec.opus.nChannels == 1;
                    }
                    monoCached = mono;
                } catch (Throwable ignored) {
                } finally {
                    if (gate) ttGate.readLock().unlock();
                    monoChecking.set(false);
                }
            }, "ParekoyMonoCheck");
            th.setDaemon(true);
            th.start();
        }
        return monoCached;
    }

    /** 1.8: TeamTalk calls from other threads (the sound threads, the mono check) take this gate's
     *  read side; closing TeamTalk takes the write side, so no call can be inside TeamTalk while
     *  closeTeamTalk frees it, and none starts after it (a likely cause of native crashes). */
    private final java.util.concurrent.locks.ReentrantReadWriteLock ttGate = new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile boolean ttClosed;

    /** 2.7: one gate for every call that touches TeamTalk's audio queue or its sound device. The
     *  read lock above only keeps closeTeamTalk out; it is a SHARED lock, so two threads could be
     *  inside insertAudioBlock at the same time, and the sound device could be closed while a
     *  block was going in. The 2.6 crash (SIGSEGV inside opus_encode_native on the library's own
     *  audio thread) is a fault in the prebuilt library, but this is the app-side window that can
     *  reach it, so every such call is serialized on this one object from now on. */
    final Object audioGate = new Object();

    @Override public boolean insert(int streamId, byte[] pcm, int frames) {
        if (ttClosed || !ttGate.readLock().tryLock()) return false;
        try {
            synchronized (audioGate) { return insertLocked(streamId, pcm, frames); }
        } finally { ttGate.readLock().unlock(); }
    }

    private boolean insertLocked(int streamId, byte[] pcm, int frames) {
        TeamTalk5 t = tt;
        if (t == null || ttClosed) return false;
        if (pcm == null || frames <= 0 || pcm.length < frames * Player.CHANNELS * 2) {
            // 1.8.1: TeamTalk would read past the end of a short block in native code; never hand it one
            pf.log("Audio: a sound block was shorter than it said (" + (pcm == null ? 0 : pcm.length) + " bytes for " + frames + " frames); skipped");
            return true;
        }
        AudioBlock b = new AudioBlock();
        b.nStreamID = streamId;
        b.nSampleRate = Player.SAMPLE_RATE;
        b.nChannels = Player.CHANNELS;
        b.lpRawAudio = pcm;
        b.nSamples = frames;
        b.uSampleIndex = 0;
        b.uStreamTypes = StreamType.STREAMTYPE_VOICE;
        boolean ok = t.insertAudioBlock(b);
        if (TAP != null) tap(streamId, pcm, frames, ok);
        return ok;
    }

    /** Test only (-Dparekoy.tap=file): every block handed to TeamTalk, as raw 16-bit stereo, plus a
     *  line per block in file.txt (stream, frames, accepted). Never set on a phone. */
    private static final String TAP = System.getProperty("parekoy.tap");
    private static java.io.OutputStream tapOut;
    private static java.io.PrintWriter tapLog;
    private static synchronized void tap(int id, byte[] pcm, int frames, boolean ok) {
        try {
            if (tapOut == null) {
                tapOut = new java.io.BufferedOutputStream(new java.io.FileOutputStream(TAP));
                tapLog = new java.io.PrintWriter(new java.io.FileWriter(TAP + ".txt"), true);
            }
            tapLog.println(System.currentTimeMillis() + " id=" + id + " frames=" + frames + " len=" + pcm.length + " ok=" + ok + " thread=" + Thread.currentThread().getName());
            if (ok) { tapOut.write(pcm, 0, frames * 4); tapOut.flush(); }
        } catch (java.io.IOException ignored) { }
    }

    @Override public void cut(int newStreamId) {
        TeamTalk5 t = tt;
        if (t == null || !inChannel) return;
        int frames = 480; // 10 ms of silence under a new id resets TeamTalk's queue
        insert(newStreamId, new byte[frames * Player.CHANNELS * 2], frames);
        // (the Java binding can't pass null to flush, so the new stream id does it)
    }

    /**
     * TeamTalk's Java binding garbles characters outside the Basic Multilingual Plane
     * (most emoji), and the server then refuses the whole command. Swap the ones the
     * bot uses for plain symbols and drop the rest.
     */
    static String bmp(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp <= 0xFFFF) { b.appendCodePoint(cp); continue; }
            // 1.4: music notes and speakers are dropped too (they used to turn into \u266A / \u266B,
            // the eighth notes the user asked to remove). Everything outside the BMP is dropped.
        }
        return b.toString().replaceAll("^\\s+", "").replace("  ", " ");
    }

    // ------------------------------------------------------------------ Player.Listener (player thread)

    @Override public void started(Player.Session s) { post(() -> onStarted(s)); }

    @Override public void nearEnd(Player.Session s, double remaining) { post(() -> onNearEnd(s)); }

    @Override public void crossfadeFailed(Player.Session out, Player.Session in, String error) { post(() -> onCrossfadeFailed(in, error)); }

    @Override public void ended(Player.Session s, String error) { post(() -> onEnded(s, error)); }

    private void onStarted(Player.Session s) {
        // 1.5: a song blending in is "playing" from the moment its blend starts
        if (player.current() != s && !player.inBlend(s)) return;
        if (s == blendSession) blendSession = null;
        // 1.5: the song that was being asked for (not one already fading in when the request came)
        boolean ours = loading == null || s.track == loading
                || (s.track.request != null && (s.track.request == loading || s.track.request == loading.request));
        current = s.track;
        if (s.track.startPaused) { holdOnStart = false; s.track.startPaused = false; }
        Track t = current;
        if (xfItem != null && t.request == xfItem) { xfItem = null; xfFrom = null; xfStarted = false; }
        if (t.request != null) t.request.startAt = 0;
        // 1.2: the song that was on before goes into b's history (not when b itself started this
        // one: that song waits in front instead; not when the same song started again)
        boolean back = t.request != null && t.request.backNav;
        // (one station after another with nn/bb isn't history: b goes back past the radio)
        boolean stations = lastStarted != null && lastStarted.radio && t.radio;
        if (!back && !stations && lastStarted != null && !sameSong(lastStarted, t)) pushHistory(lastStarted);
        lastStarted = t;
        if (t.request != null) { t.request.backNav = false; t.request.backFrom = null; t.request.playNext = false; }
        lastWasYouTube = !t.radio && t.webpageUrl != null
                && (t.webpageUrl.contains("youtube.com") || t.webpageUrl.contains("youtu.be"));
        Replier notify = ours ? loadingReply : null;
        if (ours) {
            loading = null;
            loadingReply = null;
        }
        if (!current.auto) autoFails = 0;
        rememberPlayed(current);
        long wait = ours && loadStartedAt > 0 ? System.currentTimeMillis() - loadStartedAt : -1;
        if (ours) loadStartedAt = 0;
        pf.log("Now playing: " + current.title + (current.auto ? " (autoplay)" : "")
                + " (" + current.webpageUrl + ")" + (wait >= 0 ? ", " + wait + " ms after it was asked for" : ""));
        if (current.radio) radioFails = 0;
        if(t.djGameToken!=0 && djCueActive) waitDjCueThenContinue(t.djGameToken);

        if (t.guessGameToken != 0) {
            final long roundToken = t.guessGameToken;
            after(GuessSongGame.ROUND_MS, () -> guessRoundTimeout(roundToken));
        }
        // 1.0: p said it from the search, unless YouTube's search gave the lookup a different
        // first video than the quick search (then the real title is said now)
        boolean said = t.request != null && t.request.npSaid
                && (t.request.npId == null || t.request.npId.equals(YouTube.videoId(t.webpageUrl)));
        if (t.request != null) { t.request.npSaid = false; t.request.npId = null; }   // a replay says it again
        if (s.isQuick()) { blendTrack = t; blendFrom = player.current() != s ? player.current() : null; blendReply = notify; }
        if (notify != null && !said) notify.say(t.guessGameToken != 0 ? "Guess the song!" : (current.announce != null ? current.announce : "Now Playing: " + current.title));
        current.announce = null;
        refreshStatus();
        prefetch();
    }

    private void onEnded(Player.Session s, String error) {
        if (player.current() != s) return;
        if (s == blendSession) blendSession = null;
        if (s.isLingering() && s.hasStarted()) {
            // 1.5: n, b or s moved on; this song ran out before the next one was ready
            pf.log("Finished: " + s.track.title + " (the next song is still on its way)");
            player.finished(s);
            return;
        }
        if (s.track.radio) { onRadioEnded(s, error); return; }
        if (s.track.djGameToken != 0) {
            long token=s.track.djGameToken;
            player.finished(s); current=null;
            if (dj.active() && token==djGeneration) {
                dj.completedSong();
                if (dj.shouldBreak()) { djAfterCueNext=true; announceDjBreak(); }
                else advance();
            }
            return;
        }
        if (s.track.guessGameToken != 0) {
            long token = s.track.guessGameToken;
            player.finished(s);
            current = null;
            if (guessEndingToken != token && guessSong.current() != null
                    && guessSong.current().generation == token) {
                endGuessRound(guessSong.current(), "Time is up. The song was " + s.track.title + ".", null, null);
            }
            return;
        }
        if (!s.hasStarted()) {
            Track req = s.track.request;
            Replier r = loadingReply;
            pf.log("Could not play " + s.track.title + ": " + error);
            player.stop();
            current = null;
            // A link looked up a while ago may have stopped working: look it up once more.
            if (req != null && !req.auto && req.starts < 2) {
                pf.log("Looking " + req.title + " up again for a fresh link");
                req.resolved = null;
                req.fresh = true;
                playItem(req, r, false);
                return;
            }
            if (r != null) r.say("\u274C Could not play " + s.track.title + (error == null || error.isEmpty() ? "" : ": " + error));
            loading = null;
            loadingReply = null;
            afterFailure(req != null ? req : s.track);
            return;
        }
        Track ft = s.track;
        if (s.brokeOff != null && error == null && !ft.live && !ft.radio && ft.duration > 0
                && s.decodedSeconds() < ft.duration - (s.graphCrash ? 1.5 : 8) && running && inChannel) {
            // 1.1: the song broke off partway (an expired link, a dropped connection): it used to
            // count as finished and skip ahead; now it goes on from where it broke off
            double pos = Math.max(0, s.position()); // everything decoded went out; minus TeamTalk's queue
            pf.log("Watchdog: " + ft.title + " broke off at " + fmtTime(pos) + " of " + fmtTime(ft.duration) + " (" + s.brokeOff + ")");
            recoverStall(s, pos, s.brokeOff);
            return;
        }
        pf.log("Finished: " + s.track.title + (error != null ? " (" + error + ")" : ""));
        player.finished(s);
        current = null;
        loadStartedAt = System.currentTimeMillis();
        advance();
    }

    /** Python on_playback_ended: pm.next() (by the repeat mode), else the interrupted queue comes
     *  back (after a u link), else autoplay when the last song was YouTube, else stop. */
    private void advance() {
        if (dj.active() && lastStarted != null && lastStarted.djGameToken != 0) {
            Track djNext=upNext();
            if(djNext!=null) { playItem(djNext,null,false); return; }
            fetchDjSet(djGeneration,0); return;
        }
        if (xfItem != null) {
            // The queue already moved on for a crossfade, but the next song wasn't ready to fade in.
            Track nx = xfItem;
            xfItem = null;
            xfFrom = null;
            playItem(nx, null, false);
            return;
        }
        boolean wasYouTube = lastWasYouTube;
        Track nx = upNext();
        if (nx != null) {
            if (pmMode != 3) notifyComingUp(nx);
            dedicationIntro(nx); // 0.18, Python: a ded song's message when it plays
            playItem(nx, null, false);
            return;
        }
        if (intQueue != null) { restoreInterrupted(); return; }
        if (autoplay && wasYouTube) { playAutoplay(); return; }
        refreshStatus();
    }

    // ------------------------------------------------------------------ 0.9 queue (Python PlaylistManager)

    private void pmClear() { queue.clear(); pmIndex = -1; forward.clear(); }

    /** 1.2: what plays next: a song b stepped back from first, then the queue. */
    private Track upPeek() { return !forward.isEmpty() ? forward.peekFirst() : pmPeek(); }

    private Track upNext() { return !forward.isEmpty() ? forward.pollFirst() : pmNext(); }

    /** 1.2 n: like upNext, but repeat one moves on too (n is "next", not "again"). */
    private Track skipNext() {
        if (!forward.isEmpty()) return forward.pollFirst();
        if (pmMode != 3) return pmNext();
        pmMode = 4;
        try { return pmNext(); } finally { pmMode = 3; }
    }

    /** 1.2 n: whether skipNext would find a song, without moving. */
    private boolean hasSkipNext() {
        if (!forward.isEmpty()) return true;
        if (queue.isEmpty()) return false;
        if (pmMode != 2) return true;   // repeat one and repeat all go round the queue
        boolean curIn = pmIndex >= 0 && pmIndex < queue.size();
        return pmShuffle ? queue.size() > (curIn ? 1 : 0) : pmPeek() != null;
    }

    private static boolean sameSong(Track a, Track b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        String ua = a.webpageUrl, ub = b.webpageUrl;
        return ua != null && !ua.isEmpty() && ua.equals(ub);
    }

    /** 1.2: a song (or station) that played, as a request that plays it again from its page link. */
    private static Track replayRequest(Track t) {
        if (t == null || t.webpageUrl == null || t.webpageUrl.isEmpty()) return null;
        Track req = Track.request(t.webpageUrl, t.requestedBy);
        if (t.radio) {
            req.directRadio = true;
            req.title = t.station != null && !t.station.isEmpty() ? t.station : t.title;
            req.keepTitle = true;
            req.source = "Radio";
            return req;
        }
        req.link = true;
        req.bili = t.bili;
        req.title = t.title;
        req.keepTitle = true;
        req.source = t.source;
        return req;
    }

    private void pushHistory(Track played) {
        Track r = replayRequest(played);
        if (r == null) return;
        Track last = history.peekLast();
        if (last != null && last.query.equals(r.query)) return;
        history.addLast(r);
        while (history.size() > HISTORY_MAX) history.removeFirst();
    }

    /** Python p / n / b / autoplay: the queue is cleared and the new song is its only item. */
    private void pmPlayNow(Track req) {
        pmClear();
        queue.add(req);
        pmIndex = 0;
    }

    /** Python PlaylistManager.next(). Mode 2 drops the song that just played. */
    private Track pmNext() {
        if (queue.isEmpty()) { pmIndex = -1; return null; }
        if (pmMode == 3 && pmIndex >= 0 && pmIndex < queue.size()) return queue.get(pmIndex);
        if (pmShuffle && pmMode != 3) {
            if (pmMode == 2 && pmIndex >= 0 && pmIndex < queue.size()) queue.remove(pmIndex);
            if (queue.isEmpty()) { pmIndex = -1; return null; }
            int pick = -1;   // 1.2: songs added with pn play first, in order, even with shuffle on
            for (int i = 0; i < queue.size() && pick < 0; i++) if (queue.get(i).playNext && (pmMode == 2 || i != pmIndex)) pick = i;
            pmIndex = pick >= 0 ? pick : rng.nextInt(queue.size());
            return queue.get(pmIndex);
        }
        if (pmMode == 2) {
            if (pmIndex >= 0 && pmIndex < queue.size()) queue.remove(pmIndex);
            if (queue.isEmpty()) { pmIndex = -1; return null; }
            pmIndex = 0;
            return queue.get(0);
        }
        if (pmMode == 4) {
            pmIndex = pmIndex + 1 >= queue.size() ? 0 : pmIndex + 1;
            return queue.get(pmIndex);
        }
        pmIndex = pmIndex + 1;
        if (pmIndex >= queue.size()) { pmIndex = -1; return null; }
        return queue.get(pmIndex);
    }

    /** Python _peek_next_item: what pm.next() would give, without moving (shuffle isn't known). */
    private Track pmPeek() {
        if (queue.isEmpty()) return null;
        if (pmMode == 3) return pmIndex >= 0 && pmIndex < queue.size() ? queue.get(pmIndex) : null;
        int i = pmIndex + 1;
        if (i < queue.size()) return queue.get(i);
        if (pmMode == 4) return queue.get(0);
        return null;
    }

    /** Python play_index: a song that's ready is taken out of the queue in mode 2; one that still
     *  has to be looked up stays, marked as playing. */
    private void pmPlayIndex(int idx) {
        forward.clear();
        Track it = queue.get(idx);
        boolean ready = it.resolved != null && it.resolved.isFresh();
        if (ready && pmMode == 2) { queue.remove(idx); pmIndex = -1; }
        else pmIndex = idx;
        playItem(it, null, false);
    }

    /** Python _notify_song_coming_up: a private message to whoever queued the song. */
    private void notifyComingUp(Track it) {
        if (it.requestedUid <= 0 || it.title == null || it.title.isEmpty()) return;
        requestNote(it.requestedUid, "Your requested song \"" + it.title + "\" is coming up next!");
    }

    /** Python save_interrupted_state, before a u link plays: only when the queue has songs, and
     *  only once (a second u link doesn't overwrite the first save). */
    private void saveInterrupted() {
        if (queue.isEmpty() || intQueue != null) return;
        intQueue = new ArrayList<>(queue);
        intIndex = pmIndex;
        if (xfItem != null && queue.contains(xfItem)) {
            // 0.10: the song playing was in its last seconds and the queue had already moved on to the
            // song fading in. That one comes back after the link, from the start; resuming the old
            // song would make the queue skip the new one when it ends.
            intItem = xfItem;
            intPos = 0;
            xfItem.startAt = 0;
            pf.log("Queue saved (" + intQueue.size() + " songs, " + intItem.title + " from the start, it was fading in), like Python");
            return;
        }
        Player.Session ps = player.current();
        intItem = current != null ? (current.request != null ? current.request : null) : null;
        intPos = ps != null && current != null && !current.live && !current.radio ? ps.position() : 0;
        pf.log("Queue saved (" + intQueue.size() + " songs" + (intItem != null
                ? String.format(java.util.Locale.ROOT, ", %s at %.0f s", intItem.title, intPos) : "") + "), like Python");
    }

    /** Python: after the u link, the queue comes back and the interrupted song resumes where it was. */
    private void restoreInterrupted() {
        List<Track> q = intQueue;
        int idx = intIndex;
        Track item = intItem;
        double pos = intPos;
        intQueue = null; intItem = null; intIndex = -1; intPos = 0;
        queue.clear();
        queue.addAll(q);
        pmIndex = idx;
        pf.log("Queue restored: " + q.size() + " songs");
        if (item != null) {
            pf.log(String.format(java.util.Locale.ROOT, "Resuming %s at %.1f s", item.title, pos));
            item.resolved = null;
            item.fresh = true;
            item.startAt = pos;
            playItem(item, null, false);
        } else {
            Track nx = pmNext();
            if (nx != null) playItem(nx, null, false);
            else refreshStatus();
        }
    }

    /** Python _show_queue. */
    private String queueText() {
        if (queue.isEmpty()) return "Queue is empty.";
        int total = queue.size();
        StringBuilder sb = new StringBuilder("\uD83D\uDCCB Queue (" + total + (total == 1 ? " song):" : " songs):"));
        for (int i = 0; i < Math.min(total, 15); i++) {
            Track it = queue.get(i);
            sb.append("\n  ").append(i + 1).append(". ").append(it.title == null || it.title.isEmpty() ? it.query : it.title);
            if (i == pmIndex) sb.append("\u25B6 ");
            if (it.requestedBy != null && !it.requestedBy.isEmpty()) sb.append(" [by ").append(it.requestedBy).append("]");
        }
        if (total > 15) sb.append("\n... and ").append(total - 15).append(" more");
        sb.append("\nUse 'qd <number>' to remove.");
        return sb.toString();
    }

    /** Python queue_delete. */
    private void queueDelete(String arg, Replier reply) {
        if (arg.isEmpty()) { reply.say("Usage: qd <number>"); return; }
        int num;
        try { num = Integer.parseInt(arg.trim()); } catch (NumberFormatException e) { reply.say("Usage: qd <number>"); return; }
        int idx = num - 1;
        if (queue.isEmpty()) { reply.say("The queue is empty."); return; }
        if (idx < 0 || idx >= queue.size()) { reply.say("Invalid queue number. Queue has " + queue.size() + " items."); return; }
        if (idx == pmIndex) { reply.say("Cannot remove the currently playing track."); return; }
        Track it = queue.remove(idx);
        if (idx < pmIndex) pmIndex--;
        if (it == xfItem) { xfItem = null; xfFrom = null; player.cancelCrossfade(); }
        reply.say("\u2705 Removed: " + (it.title == null || it.title.isEmpty() ? it.query : it.title));
        prefetch();
    }

    /** Python play_queue. */
    private void playQueue(String arg, Replier reply) {
        if (queue.isEmpty()) { reply.say("Queue is empty. Add songs first."); return; }
        int idx;
        if (!arg.isEmpty()) {
            try { idx = Integer.parseInt(arg.trim()) - 1; } catch (NumberFormatException e) { reply.say("Usage: pq <number>"); return; }
        } else idx = pmIndex >= 0 ? pmIndex : 0;
        if (idx < 0 || idx >= queue.size()) { reply.say("Invalid number."); return; }
        pmPlayIndex(idx);
        reply.say("\u25B6 Started queue playback.");
    }

    /** Python mode. */
    private void modeCmd(String arg, Replier reply) {
        if (!arg.isEmpty()) {
            try {
                int m = Integer.parseInt(arg.trim());
                if (m == 2 || m == 3 || m == 4) {
                    pmMode = m;
                    reply.say("Repeat mode set to: " + (m == 2 ? "once" : m == 3 ? "repeat one" : "repeat all"));
                    prefetch();
                    return;
                }
            } catch (NumberFormatException ignored) { }
            reply.say("Options: m 2 (once), m 3 (repeat one), m 4 (repeat all)");
            return;
        }
        reply.say("Repeat mode: " + (pmMode == 2 ? "1" : pmMode == 3 ? "r1" : "ra"));
    }

    /** Python crossfade (xf): the seconds the songs overlap, 0 turns it off. */
    private void crossfadeCmd(String arg, Replier reply) {
        if (!arg.isEmpty()) {
            double sec;
            try { sec = Double.parseDouble(arg.trim()); } catch (NumberFormatException e) { sec = Double.NaN; }
            if (Double.isNaN(sec) || Double.isInfinite(sec)) {
                reply.say("\uD83C\uDF9A Crossfade: " + pyNum(player.crossfade()) + "s \u2014 use 'xf <seconds>' (0 to turn it off).");
                return;
            }
            sec = Math.max(0, Math.min(60, sec));
            player.setCrossfade(sec);
            cfg.crossfade = sec;
            cfSetByXf = true;
            pf.saveCrossfade(sec);
            if (sec <= 0) { player.cancelCrossfade(); reply.say("\uD83C\uDF9A Crossfade OFF (0s)."); }
            else reply.say("\uD83C\uDF9A Crossfade set to " + pyFloat(sec) + "s.");
            return;
        }
        reply.say("\uD83C\uDF9A Crossfade: " + pyNum(player.crossfade()) + "s \u2014 use 'xf <seconds>' (0 to turn it off).");
    }

    private boolean cfSetByXf;

    /** Python prints a float as 8.0 and an int as 8: the saved setting is a float once xf set it. */
    private String pyNum(double d) { return cfSetByXf || d != Math.rint(d) ? pyFloat(d) : String.valueOf((long) d); }

    private static String pyFloat(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return (long) d + ".0";
        return Double.toString(d);
    }

    /** Python next_search_result / prev_search_result for p's results: the queue is cleared and
     *  the next (or previous) result plays now. At the end of the list it looks for more. */
    private void searchStep(int step, String nick, Replier reply) {
        if (searchResults.isEmpty()) { reply.say("No results found."); return; }
        int next = searchIndex + step;
        if (step > 0 && next >= searchResults.size() && !searchKeyword.isEmpty()) {
            final String kw = searchKeyword;
            final int have = searchResults.size();
            final int seq = ++searchSeq;
            pf.log("Results exhausted, fetching more for: " + kw);
            lookups.submit(() -> {
                List<YouTube.MixEntry> more = null;
                try { more = songSearch(kw, have + 10); } catch (Throwable e) { pf.log("More results: " + e.getMessage()); }
                final List<YouTube.MixEntry> m = more;
                post(() -> {
                    if (seq != searchSeq || !kw.equals(searchKeyword)) return;
                    if (m != null && m.size() > searchResults.size()) {
                        searchResults = new ArrayList<>(m);
                        searchIndex = have;
                    } else {
                        searchIndex = 0;
                    }
                    playSearchResult(nick, reply);
                });
            });
            return;
        }
        int n = searchResults.size();
        searchIndex = ((next % n) + n) % n;
        playSearchResult(nick, reply);
    }

    private void playSearchResult(String nick, Replier reply) {
        YouTube.MixEntry e = searchResults.get(searchIndex);
        Track req = Track.request("https://www.youtube.com/watch?v=" + e.id, nick);
        req.title = e.title;
        req.keepTitle = ytm; // 0.17: YouTube Music's "Artist - Song" stays the title
        reply.say("Now Playing: " + e.title);   // Python: f"Now Playing: {title}"
        pmPlayNow(req);
        playItem(req, null, false);
    }

    /** Python do_play: p's search keeps 5 results for n and b. Looked up beside the song itself,
     *  so p doesn't wait for it. */
    private void loadSearchResults(String words) { loadSearchResults(words, null, null); }

    /** forReq/reply (1.0, p): say "Now Playing" with the first result's title as soon as it's
     *  here, unless the song started (or failed) first or a newer request came in. */
    private void loadSearchResults(String words, Track forReq, Replier reply) {
        final String kw = words;
        final int seq = ++searchSeq;
        searchKeyword = kw;
        searchResults = new ArrayList<>();
        searchIndex = 0;
        lastSearch = "yt";
        searches.submit(() -> {
            List<YouTube.MixEntry> list = null;
            try { list = songSearch(kw, 5); } catch (Throwable e) { pf.log("Search results for n: " + e.getMessage()); }
            final List<YouTube.MixEntry> l = list;
            post(() -> {
                if (forReq != null && reply != null && !forReq.npSaid && running
                        && loading != null && (loading == forReq || loading.request == forReq)) {
                    forReq.npSaid = true;
                    if (l != null && !l.isEmpty()) { forReq.npId = l.get(0).id; reply.say("Now Playing: " + l.get(0).title); }
                    else forReq.npSaid = false;   // no quick title: it's said when the song starts
                }
                if (seq != searchSeq || l == null) return;
                searchResults = new ArrayList<>(l);
                // The song p plays is result 1, so n plays result 2.
                String id = current != null && current.request != null && current.id != null ? current.id : null;
                if (id != null) for (int i = 0; i < searchResults.size(); i++)
                    if (id.equals(searchResults.get(i).id)) { searchIndex = i; break; }
            });
        });
    }

    /** Python's link play: the link becomes the only result, so n plays it again. */
    private void singleResult(String url, String title) {
        searchSeq++;
        searchKeyword = "";
        searchResults = new ArrayList<>();
        String id = YouTube.videoId(url);
        if (id != null) searchResults.add(new YouTube.MixEntry(id, title == null ? url : title, 0));
        searchIndex = 0;
        lastSearch = "yt";
    }

    // ------------------------------------------------------------------ 0.9 crossfade (Python start_crossfade)

    /** Player: only the crossfade + 10 s are left in this song. Like Python's _on_crossfade_trigger,
     *  the queue moves on now, and the next song opens held back so it can fade in. */
    private void onNearEnd(Player.Session s) {
        if (!running || player.current() != s || current == null || s.track != current) return;
        if (s.track.djGameToken != 0 || s.track.guessGameToken != 0) return;
        if (player.crossfade() <= 0 || xfItem != null || s.incoming() != null) return;
        if (current.live || current.radio) return;          // Python: a live stream can't fade
        if (intQueue != null) return;                        // Python: the interrupted queue comes back first
        if (loading != null) return;                         // 1.2: another song (b, n, p...) is on its way
        Track peek = upPeek();
        if (peek != null) {
            if (isLive(peek)) return;                        // Python: no fade into a live stream
            if (!(peek.resolved != null && peek.resolved.isFresh())) {
                // 0.10: after two failed lookups, no fade: the song gets its normal start (and its
                // own retry) when this one ends, instead of a lookup every second until then.
                if (peek.prefetchFails >= 2 && !peek.resolving) return;
                prefetch();
                return;                                      // ask again in 1 s
            }
            Track nx = upNext();
            if (nx == null) return;
            if (pmMode != 3) notifyComingUp(nx);
            dedicationIntro(nx); // 0.18, Python sends it as the crossfade starts
            xfItem = nx;
            xfFrom = s;
            xfStarted = false;
            if (nx.resolved != null && nx.resolved.isFresh()) startCrossfade();
            else prefetch();
            return;
        }
        if (queue.size() > (pmIndex >= 0 ? 1 : 0)) return;
        if (!autoplay || !lastWasYouTube) return;
        String seed = seedId();
        if (autoNext == null || !autoNext.isFresh() || seed == null || !seed.equals(autoNext.seed)) {
            pickAutoplay();
            return;
        }
        Track req = autoplayRequest();
        if (req == null) return;
        pmPlayNow(req);
        xfItem = req;
        xfFrom = s;
        xfStarted = false;
        startCrossfade();
    }

    /** A radio station or other live stream (or a link with no length), queued or looked up. */
    private static boolean isLive(Track t) {
        if (t == null) return false;
        if (t.live || t.radio || t.directRadio) return true;
        Track f = t.resolved;
        return f != null && (f.live || f.radio || f.directRadio);
    }

    private void startCrossfade() {
        Track req = xfItem;
        Player.Session from = xfFrom;
        if (req == null || from == null || player.current() != from || xfStarted) return;
        Track f = req.resolved;
        if (f == null || !f.isFresh()) { prefetch(); return; }
        if (isLive(f)) {
            // Found out only now that it's a live stream: no fade. xfItem stays, so it starts the
            // normal way when this song ends (advance plays xfItem); xfFrom = null stops more tries.
            xfFrom = null;
            pf.log("No crossfade into " + f.title + ": it's a live stream");
            return;
        }
        req.resolved = null;
        prepareFound(req, f);
        req.starts++;
        if (player.crossfadeTo(from, f) != null) {
            xfStarted = true;
            pf.log("Crossfade: " + f.title + " is loading to fade in");
        }
    }

    /** The song loading for the crossfade failed: like Python, the queue goes on after this song. */
    private void onCrossfadeFailed(Player.Session in, String error) {
        if (in.isQuick()) { onBlendFailed(in, error); return; }
        if (xfItem == null || in.track == null || in.track.request != xfItem) return;
        // 0.10: the queue already moved on to this song, so it keeps its place: it starts the normal
        // way when the song playing ends, with a fresh link (looked up now, so it starts at once).
        // If that fails too, the normal start moves the queue on, once.
        pf.log("Could not fade in " + in.track.title + " (" + error + "); it starts after this song instead");
        xfFrom = null;
        xfStarted = false;
        xfItem.resolved = null;
        xfItem.fresh = true;
        prefetch();
    }

    /** A song failed before it started. Like Python, a queued song moves on with the queue (and a
     *  u link that failed brings the saved queue back); autoplay tries another pick. */
    private void afterFailure(Track req) {
        if (req.backNav) {
            // 1.2: the song b went back to can't be played
            req.backNav = false;
            Track keep = req.backFrom;
            req.backFrom = null;
            if (current != null && keep != null && forward.peekFirst() == keep) { forward.pollFirst(); return; } // the song on goes on
            if (current == null && loading == null && !forward.isEmpty()) { advance(); return; }       // back to the one b left
        }
        if (current != null || loading != null) return;
        if (req.auto) {
            autoFails++;
            if (autoFails >= 3) {
                pf.log("Autoplay failed 3 times in a row; waiting for the next request");
                if (pmIndex >= 0 && pmIndex < queue.size() && queue.get(pmIndex) == req) { queue.remove(pmIndex); pmIndex = -1; }
                refreshStatus();
                return;
            }
            advance();
            return;
        }
        if (req.viaQueue || intQueue != null) { advance(); return; }
        if (pmIndex >= 0 && pmIndex < queue.size() && queue.get(pmIndex) == req) { queue.remove(pmIndex); pmIndex = -1; }
        loadStartedAt = 0;
        refreshStatus();
    }

    /** Python autoplay_history.add, for every song that plays: kept for as long as the server runs. */
    private void rememberPlayed(Track t) {
        if (t == null) return;
        if (t.id != null && !t.id.isEmpty()) played.add(t.id);
        playedKeys.addAll(SongKey.keys(t.title, t.uploader));
        rememberArtist(SongKey.artist(t.title, t.uploader));
    }

    /** 0.15: the last AUTO_ARTIST_MEMORY artists that played, for autoplay's variety. */
    private void rememberArtist(String a) {
        if (a == null || a.isEmpty()) return;
        recentArtists.addLast(a);
        while (recentArtists.size() > AUTO_ARTIST_MEMORY) recentArtists.removeFirst();
    }

    // ------------------------------------------------------------------ commands

    private void onText(TextMessage m) {
        if (m.nFromUserID == tt.getMyUserID()) return;
        boolean priv = m.nMsgType == TextMsgType.MSGTYPE_USER;
        boolean chan = m.nMsgType == TextMsgType.MSGTYPE_CHANNEL && m.nChannelID == tt.getMyChannelID();
        if (!priv && !chan) return;
        // Long messages come in parts (bMore); put them back together first.
        int key = m.nFromUserID * (priv ? 1 : -1);
        StringBuilder sb = partial.get(key);
        if (sb == null) { sb = new StringBuilder(); partial.put(key, sb); }
        sb.append(m.szMessage);
        if (m.bMore) return;
        partial.remove(key);
        String text = sb.toString().trim();
        if (text.isEmpty()) return; // only spaces: ignored
        User u = new User();
        String nick = "user " + m.nFromUserID;
        if(tt.getUser(m.nFromUserID,u)) {
            if(u.szNickname!=null&&!u.szNickname.trim().isEmpty()) nick=u.szNickname.trim();
            else if(u.szUsername!=null&&!u.szUsername.trim().isEmpty()) nick=u.szUsername.trim();
        }
        pf.log((priv ? "PM from " : "Channel, ") + nick + ": " + text);
        // 0.15: Python checks every channel and private message for a banned word first;
        // the sender goes to jail and the message isn't handled.
        if (jail.onMessage(m.nFromUserID, text, chan)) return;
        if (dj.active() && !text.equalsIgnoreCase("dj stop") && !text.equalsIgnoreCase("dj")) {
            // DJ mode is a music service; ignore unrelated chat commands while it owns playback.
            if (!text.equalsIgnoreCase("gs") && !text.toLowerCase(Locale.ROOT).startsWith("gs ")) return;
        }
        if (gem!=null && !gem.isEnding() && text.toLowerCase(Locale.ROOT).startsWith("gemini ")) {
            String words=text.trim().substring(7).trim(); String lo=words.toLowerCase(Locale.ROOT); Replier r=chan?this::sendChannel:(x->sendPrivate(m.nFromUserID,x));
            if(gem.muted() && !lo.equals("unmute") && !lo.equals("stop")) return;
            if(lo.equals("mute")){gemMuted=true;gem.setMuted(true);player.gemini.setMuted(true);return;}
            if(lo.equals("unmute")){gemMuted=false;gem.setMuted(false);player.gemini.setMuted(false);return;}
            if(lo.equals("stop the song")||lo.equals("stop music")){stopSong(r);return;}
            if(lo.startsWith("play radio ")){playRadio(words.substring(11).trim(),r);return;}
            if(lo.startsWith("play ")){playRequest(m.nFromUserID,nick,words.substring(5).trim(),r);return;}
            if(lo.equals("upload this song to the channel")){downloadCurrent(r);return;}
            if(lo.startsWith("broadcast ")&&isAdmin(m.nFromUserID)){cmdBroadcast(nick,words.substring(10).trim(),r);return;}
            if(lo.startsWith("move ")&&isAdmin(m.nFromUserID)){bringCommand(m.nFromUserID,nick,false,r);return;}
            if(lo.startsWith("jail ")&&isAdmin(m.nFromUserID)){jailCommand("jail",words.substring(5).trim(),nick,r);return;}
        }
        if (guessSong.active() && !text.toLowerCase(Locale.ROOT).startsWith("gs ") && !text.equalsIgnoreCase("gs")) {
            String winner = guessSong.correctGuess(text, nick, guessSessionGeneration);
            if (winner != null) {
                GuessSongGame.Round round=guessSong.current();
                String score=guessSong.scoreboard();
                Replier reply=priv?(x->sendPrivate(m.nFromUserID,x)):this::sendChannel;
                reply.say(nick+", one point."); reply.say(score);
                if(winner.isEmpty()) {
                    guessSong.finishRound(guessSessionGeneration);
                    if(guessSong.active()) { reply.say("Okay, next song."); fetchGuessSongCandidates(guessSessionGeneration,0,""); }
                } else if(round!=null) {
                    guessSong.finishRound(guessSessionGeneration);
                    stopGuessSong(winner+" wins Guess the Song with 10 points!",reply);
                }
                return;
            }
            GuessSongGame.Round round=guessSong.current();
            if(round!=null) {
                Replier reply=priv?(x->sendPrivate(m.nFromUserID,x)):this::sendChannel;
                reply.say("That guess is wrong.");
            }
            return;
        }
        long t0 = System.nanoTime();
        command(m.nFromUserID, nick, text, priv);
        // 1.9.4: a command that holds up the bot's loop delays every reply after it (seen as slow
        // replies on some Samsung phones). The Log names it, so a copied log shows what was slow.
        long ms = (System.nanoTime() - t0) / 1000000L;
        if (ms >= SLOW_COMMAND_MS) {
            int sp = text.indexOf(' ');
            pf.log("Slow reply: the command \"" + (sp < 0 ? text : text.substring(0, sp)) + "\" took "
                    + ms + " ms before the bot could answer the next message");
        }
    }

    /** 1.9.4: slow command threshold. */
    static final long SLOW_COMMAND_MS = 1500;

    /** Classifies the trimmed text: only p followed by a title is a song request. */
    static boolean isSongRequest(String raw) {
        return messageKind(raw).equals("song");
    }

    /** The query for the ordinary p <title> command. */
    static String songQuery(String raw) {
        if (raw == null) return "";
        String text = raw.trim();
        if (text.length() < 2 || Character.toLowerCase(text.charAt(0)) != 'p' || !Character.isWhitespace(text.charAt(1))) return "";
        return text.substring(2).trim();
    }

    /** Empty text is ignored; p with a title is a song request; other text is parsed as a command. */
    static String messageKind(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "ignore";
        return songQuery(raw).isEmpty() ? "command" : "song";
    }

    /** Immediate playback for p <song>, as in the versions before 1.9.4. */
    private void playRequest(int uid, String nick, String arg, Replier reply) {
        // 0.14, Python: remembered for ly (not for YouTube playlist or Spotify links)
        if (!YouTube.isPlaylistUrl(arg) && !arg.toLowerCase(Locale.ROOT).contains("spotify.com") && !arg.startsWith("spotify:"))
            lastSearchQuery.put(uid, arg);
        if (isLink(arg)) { playAnyLink(uid, nick, arg, reply, false); return; } // Python p: playlist and channel links ask first too
        {
            // Python do_play: the queue is cleared, the song plays now, and its search
            // results stay for n and b.
            biliList = null;
            Track req = Track.request(arg, nick);
            pmPlayNow(req);
            // 1.0, Python do_play phase 1: "Now Playing: <first result>" as soon as the
            // quick search answers, while the song is still being looked up. Live words
            // pick the live stream another way, so they still say it when it starts.
            boolean early = !YouTube.wantsLive(arg);
            loadSearchResults(arg, early ? req : null, early ? reply : null);
            playItem(req, reply, !early);
        }
    }

    private void command(int uid, String nick, String text, boolean priv) {
        String cmd, arg;
        int sp = text.indexOf(' ');
        if (sp < 0) { cmd = text; arg = ""; } else { cmd = text.substring(0, sp); arg = text.substring(sp + 1).trim(); }
        cmd = cmd.toLowerCase(Locale.ROOT);
        if ((cmd.equals("xn") || cmd.equals("xnxx") || cmd.equals("ph") || cmd.equals("pornhub")) && !priv) return;
        Replier reply = priv ? (s -> sendPrivate(uid, s)) : this::sendChannel;
        // 1.9.1, cm: replies to a private request go to the channel. Questions the bot asks back
        // (menus, choices) and errors stay private, and so does everything in PRIVATE_REPLIES.
        if (priv && channelReplies() && !PRIVATE_REPLIES.contains(cmd) && !ADMIN_CMDS.contains(cmd)
                && !hasOpenQuestion(uid)) {
            reply = s -> {
                if (privateLine(s)) sendPrivate(uid, s);
                else sendChannel(s);
            };
        }
        // Python: an open dlp or playlist question takes the user's next message as its answer.
        // 0.13: Python checks its Wattpad question (wattpad_state) before the other questions.
        if (wpState.containsKey(uid)) { wattpadAnswer(uid, text, reply); return; }
        if (lyricsState.containsKey(uid)) { lyricsAnswer(uid, text, reply); return; } // 0.14: Python checks lyrics_state next
        if (bringState.containsKey(uid)) { bringAnswer(uid, text, reply); return; }   // 0.16: then bring_state (br / rv menus)
        if (dlpState.containsKey(uid)) { dlpAnswer(uid, text, reply); return; }
        if (plState.containsKey(uid)) { playlistAnswer(uid, text, reply); return; }
        if (linkState.containsKey(uid)) { linkAnswer(uid, nick, text, reply); return; }
        if (rsState.containsKey(uid)) { rsAnswer(uid, text, reply); return; }
        // 0.18: Python checks the 2-10 song request (shared one first) and then the ded questions
        if (shared != null && sharedAnswer(uid, text, reply)) return;
        if (multiState.containsKey(uid)) { multiAnswer(uid, text, reply); return; }
        if (dedState.containsKey(uid)) { dedAnswer(uid, text, reply); return; }
        if (joinRequests.containsKey(uid) && lockAnswer(uid, text, reply)) return; // 0.19 lc: owner's Y/N
        // 0.18, Python: +30 and -30 are + and - with 30 (+ or - alone: 15)
        if (cmd.length() > 1 && (cmd.charAt(0) == '+' || cmd.charAt(0) == '-') && arg.isEmpty()) {
            arg = cmd.substring(1);
            cmd = cmd.substring(0, 1);
        }
        // 0.18, Python: a bare 2 to 10 is a multi-song request (3 = Triple)
        boolean multiNum = cmd.matches("\\d{1,2}") && arg.isEmpty() && Integer.parseInt(cmd) >= 2 && Integer.parseInt(cmd) <= 10;
        if (cmd.matches("tm\\d{1,2}") && arg.isEmpty()) { arg = cmd.substring(2); cmd = "tm"; } // Python: tm1 = tm 1
        if (cmd.equals("tmm")) { arg = "0"; cmd = "tm"; } // Python: tmm = back to the default "Time" pack
        // Python 3.3: admin-only commands first, then the lock check (help and about stay open).
        if (ADMIN_CMDS.contains(cmd) && !isAdmin(uid)) { reply.say("\u26D4 Access denied."); return; }
        if (locked && !LOCK_FREE.contains(cmd) && (priv || multiNum || KNOWN_CMDS.contains(cmd)) && !isAdmin(uid)) {
            reply.say("Bot is locked. Only admins can use it."); // Python: "\u1F512 Bot is locked..." (\u1F512 can't be sent, see bmp)
            return;
        }
        if (multiNum) { multiStart(uid, Integer.parseInt(cmd), reply); return; }
        if (cmd.equals("xn") || cmd.equals("xnxx") || cmd.equals("ph") || cmd.equals("pornhub")) {
            AdultVideo.Site site = (cmd.equals("xn") || cmd.equals("xnxx")) ? AdultVideo.Site.XNXX : AdultVideo.Site.PORNHUB;
            if (arg.isEmpty()) { reply.say("Usage: " + (site == AdultVideo.Site.XNXX ? "xn" : "ph") + " <search or URL>"); return; }
            cmdAdultVideo(site, arg, nick, reply);
            return;
        }
        switch (cmd) {
            case "oras": case "c": case "k": case "orasinterval": case "tm":
                clockCmd(cmd, arg, uid, reply);
                return;
            case "pm": pmCmd(uid, arg, reply); return;
            case "lc": case "lock_channel": lockChanCmd("lc", uid, arg, reply); return;
            case "ulc": case "unlock_channel": lockChanCmd("ulc", uid, arg, reply); return;
            case "tl": case "transfer_lock": lockChanCmd("tl", uid, arg, reply); return;
            case "gltt": glttCmd(uid, reply); return;
            case "ded": case "dedicate":
                dedStart(uid, arg, reply);
                return;
            case "j": case "+": case "-":
                seekCmd(cmd, arg, reply);
                return;
            case "t":
                reply.say(timeInfo());
                return;
            case "ct":
                // Python title: the playing song's title ("Nothing" when nothing plays)
                reply.say("" + (current != null ? current.title : "Nothing"));
                return;
            case "p": case "play":
                if (arg.isEmpty()) {
                    // 0.16, Python p on its own: resume if paused, else start the current song again
                    if (current == null) { reply.say("Nothing is playing yet."); return; }
                    if (player.isPaused()) {
                        setPaused(false, nick);
                        reply.say("\u25B6 Playback resumed.");
                        return;
                    }
                    restartCurrent();
                    reply.say("\uD83D\uDD04 Restarted current track."); // the arrows emoji can't be sent (see bmp)
                    return;
                }
                playRequest(uid, nick, arg, reply);
                return;
            case "u": case "url":
                // Python 3.3 url_play: u <link> plays any link; a playlist link asks what to do.
                if (!isLink(arg)) { reply.say("Usage: u <url>"); return; }
                playAnyLink(uid, nick, arg, reply, true);
                return;
            case "q": case "queue":
                if (arg.isEmpty()) reply.say(queueText());
                else addQueue(uid, nick, arg, reply);
                return;
            case "qd": case "queue_delete":
                queueDelete(arg, reply);
                return;
            case "pq": case "play_queue":
                playQueue(arg, reply);
                return;
            case "m": case "mode":
                modeCmd(arg, reply);
                return;
            case "sh": case "shuffle":
                pmShuffle = !pmShuffle;
                reply.say(pmShuffle ? "\uD83D\uDD00 Shuffle ON" : "\uD83D\uDD00 Shuffle OFF");
                return;
            case "xf": case "crossfade":
                crossfadeCmd(arg, reply);
                return;
            case "b": case "prev":
                // 1.2: back to the song that played before (the one on now plays again after it with n)
                backTrack(reply);
                return;
            case "n": case "next":
                // 1.2: the next song in the queue (like s); nn has the search results now
                nextTrack(reply);
                return;
            case "pn": case "play_next":
                if (arg.isEmpty()) { reply.say("Usage: pn <song or link> \u2014 plays it right after the song that's playing."); return; }
                playNextCmd(uid, nick, arg, reply);
                return;
            case "bb":
                // 1.2: what b did up to 1.1
                if (current != null && current.radio && !current.fromPlaylist && radioList != null && !radioList.stations.isEmpty()) { radioStep(-1, reply); return; }
                if ("bili".equals(lastSearch) && biliList != null && !biliList.isEmpty()) { biliStep(-1, uid, nick, reply); return; }
                if ("ap".equals(lastSearch) && apList != null && !apList.isEmpty()) { apStep(-1, nick, reply); return; }
                if ("fl".equals(lastSearch) && flList != null && !flList.isEmpty()) { flStep(-1, nick, reply); return; }
                if ("ah".equals(lastSearch) && ahList != null && !ahList.isEmpty()) { ahStep(-1, nick, reply); return; }
                if ("sc".equals(lastSearch) && scList != null && !scList.isEmpty()) { streamStep(StreamSites.Site.SOUNDCLOUD, -1, nick, reply); return; }
                if ("dm".equals(lastSearch) && dmList != null && !dmList.isEmpty()) { streamStep(StreamSites.Site.DAILYMOTION, -1, nick, reply); return; }
                if ("adult".equals(lastSearch) && adultList != null && !adultList.isEmpty()) { adultStep(-1, nick, reply); return; }
                searchStep(-1, nick, reply);
                return;
            case "nn":
                // 1.2: what n did up to 1.1. Python next_search_result: the next result of the last
                // search (p, il) or the next station (rf). It does not move along the queue.
                if (current != null && current.radio && !current.fromPlaylist && radioList != null && !radioList.stations.isEmpty()) { radioStep(1, reply); return; }
                if ("bili".equals(lastSearch) && biliList != null && !biliList.isEmpty()) { biliStep(1, uid, nick, reply); return; }
                if ("ap".equals(lastSearch) && apList != null && !apList.isEmpty()) { apStep(1, nick, reply); return; }
                if ("fl".equals(lastSearch) && flList != null && !flList.isEmpty()) { flStep(1, nick, reply); return; }
                if ("ah".equals(lastSearch) && ahList != null && !ahList.isEmpty()) { ahStep(1, nick, reply); return; }
                if ("sc".equals(lastSearch) && scList != null && !scList.isEmpty()) { streamStep(StreamSites.Site.SOUNDCLOUD, 1, nick, reply); return; }
                if ("dm".equals(lastSearch) && dmList != null && !dmList.isEmpty()) { streamStep(StreamSites.Site.DAILYMOTION, 1, nick, reply); return; }
                if ("adult".equals(lastSearch) && adultList != null && !adultList.isEmpty()) { adultStep(1, nick, reply); return; }
                searchStep(1, nick, reply);
                return;
            case "s": case "stop":
                stopSong(reply);
                return;
            case "un": case "autoplay": {
                boolean on;
                if (arg.equalsIgnoreCase("on")) on = true;
                else if (arg.equalsIgnoreCase("off")) on = false;
                else on = !autoplay;
                setAutoplay(on);
                reply.say(on ? "\u267E Autoplay ON" : "\u267E Autoplay OFF");
                return;
            }
            case "v": case "volume":
                if (arg.isEmpty()) { reply.say("Volume: " + volume + "%"); return; }
                try {
                    int v = Integer.parseInt(arg.replace("%", "").trim());
                    setVolume(v);
                    reply.say("Volume set to " + volume + "%");
                } catch (NumberFormatException e) {
                    reply.say("Volume: " + volume + "%");
                }
                return;
            case "rf": case "radio":
                if (arg.isEmpty()) { reply.say("Which FM radio station? Ex: rf wish 107.5"); return; }
                playRadio(arg, reply);
                return;
            case "dl": case "download":
                downloadCurrent(reply);
                return;
            case "fw": case "follow":
                follow(uid, nick, arg, reply);
                return;
            case "h": case "help":
                reply.say(helpText());
                return;
            case "gs":
                guessSongCommand(arg, nick, reply);
                return;
            case "dj":
                djCommand(arg, reply);
                return;
            case "ch": case "changes":
                reply.say(changelogText());
                return;
            case "il": case "bili":
                if (arg.isEmpty()) { reply.say("Usage: bili <url or search>"); return; }
                cmdBili(arg, nick, reply);
                return;
            case "sc": case "soundcloud":
                cmdStreamSite(StreamSites.Site.SOUNDCLOUD, arg, nick, reply);
                return;
            case "dm": case "dailymotion":
                cmdStreamSite(StreamSites.Site.DAILYMOTION, arg, nick, reply);
                return;
            case "ah": case "ahangify":
                // 1.4: Ahangify with the account saved on the phone
                if (arg.isEmpty()) { reply.say("Usage: ah <search words or Ahangify link> \u2014 plays full songs from Ahangify."); return; }
                cmdAhangify(arg, nick, reply);
                return;
            case "ap": case "aparat":
                // 1.3: Aparat search, or an Aparat link. 1.7: Aparat videos only (Aparat Music is apm)
                if (arg.isEmpty()) { reply.say("Usage: ap <search words or Aparat link> \u2014 searches and plays Aparat videos. For Aparat Music use apm."); return; }
                cmdAparat(arg, nick, reply, false);
                return;
            case "fl": case "filo":
                // 1.9: Filo (ifilo.net) search, or a Filo link
                if (arg.isEmpty()) { reply.say("Usage: fl <search words or Filo link> \u2014 searches and plays Filo videos."); return; }
                cmdFilo(arg, nick, reply);
                return;
            case "apm": case "aparatmusic":
                // 1.7: Aparat Music only
                if (arg.isEmpty()) { reply.say("Usage: apm <search words or Aparat Music link> \u2014 searches and plays songs from Aparat Music."); return; }
                cmdAparat(arg, nick, reply, true);
                return;
            case "pl": case "playlist":
                cmdPlaylistList(uid, nick, arg, reply);
                return;
            case "ad": case "add":
                cmdPlaylistAdd(uid, reply);
                return;
            case "pln":
                cmdPlaylistNew(uid, arg, reply);
                return;
            case "del":
                cmdPlaylistDel(uid, reply);
                return;
            case "glp":
                cmdPlaylistGet(uid, arg, reply);
                return;
            case "dlp":
                cmdDlp(uid, reply);
                return;
            case "gl": case "getlink": {
                // Python: gl replies "\u1F517 <link>"; the link emoji is outside the BMP, which the
                // TeamTalk Java binding can't send (see bmp), so the reply is the link alone
                String link = currentLink();
                if (link != null) reply.say(link);
                else if (current == null) reply.say("No URL available. Nothing is playing right now.");
                else reply.say("No URL available.");
                return;
            }
            case "cr": case "credits": case "about":
                reply.say(CREDITS);
                return;
            case "st": case "cs": case "status":
                cmdStatus(arg, reply);
                return;
            case "cm":            // 1.9.1
                cmdChannelReplies(arg, reply);
                return;
            case "cn":
                cmdNickname(arg, reply);
                return;
            case "bm":
                cmdBroadcast(nick, arg, reply);
                return;
            case "setmotd":
                cmdSetMotd(arg, reply);
                return;
            case "cl":
                cmdLanguage(arg, reply);
                return;
            case "ss": case "stop_all":
                // 0.17, Python stop_all: stop, and empty the queue too (s keeps it)
                stopAll(reply);
                return;
            case "ytm":
                setSearchProvider(true, reply);
                return;
            case "yt":
                setSearchProvider(false, reply);
                return;
            case "x": case "pause":
                // 0.16, Python pause: x pauses or resumes; the status gets ⏸ while paused
                if (current == null || player.current() == null) { reply.say("Nothing is playing yet."); return; }
                if (!player.isPaused()) {
                    setPaused(true, nick);
                    reply.say("\u23F8 Paused.");
                } else {
                    setPaused(false, nick);
                    reply.say("\u25B6 Resumed.");
                }
                return;
            case "br": case "bring": case "rb": case "rootmove":
                bringCommand(uid, nick, false, reply);
                return;
            case "rv":
                bringCommand(uid, nick, true, reply);
                return;
            case "np":
                // Android extra: what st replied in 0.1 to 0.6 (st is the status command now, as in Python)
                reply.say(current != null ? "Now Playing: " + current.title : "Nothing is playing yet.");
                return;
            case "jail": case "unjail": case "jailtime": case "jailed":
                jailCommand(cmd, arg, nick, reply);
                return;
            case "filter":
                // 0.20 (admins): how many banned words were loaded, from which file; "filter reload" reads it again
                reply.say(jail.filterReport(arg.trim().equalsIgnoreCase("reload")));
                return;
            case "lock":
                // Python: lock switches the lock on and off
                locked = !locked;
                pf.log("Lock " + (locked ? "on" : "off") + " (by " + nick + ")");
                reply.say(locked ? "Bot locked \u2014 admins only." : "Bot unlocked \u2014 everyone can use.");
                return;
            case "unlock":
                // Android extra: always unlocks (Python only has lock, typed again to unlock)
                locked = false;
                pf.log("Lock off (by " + nick + ")");
                reply.say("Bot unlocked \u2014 everyone can use.");
                return;
            case "qq": case "quit": case "qt": case "exit": case "global_qt":
                // 0.24, Python 3.3 (qq, quit, qt, exit and global_qt are all "quit", admins only):
                // reply "\uD83D\uDC4B Bot stopping." (the wave emoji can't be sent, see bmp), stop
                // this bot, wait 2 seconds, then end the whole program (Python: os._exit(0)).
                reply.say("\uD83D\uDC4B Bot stopping.");
                pf.log("Quit (" + cmd + ") by " + nick + ": stopping the bot, then closing the app");
                quitRequested = true;
                // Python's stop() waits 0.25 s before it disconnects, so the reply goes out first
                after(250, this::shutdown);
                return;
            case "rs": case "soft_restart":
                rsState.put(uid, new Object[]{"choose_delay", 0, ""});
                reply.say("How long before I restart?\n"
                        + "1) 10 seconds\n"
                        + "2) 15 seconds\n"
                        + "3) 20 seconds\n"
                        + "4) 25 seconds\n"
                        + "5) 30 seconds\n"
                        + "6) 1 minute\n\n"
                        + "Reply with a number (1-6), or 0 to cancel.");
                return;
            case "wp": case "wattpad":
                // 0.13, Python 3.3: wp asks for the link, then the format, images, and where it goes.
                wpState.put(uid, new WpState());
                reply.say("Paste your Wattpad story link:");
                return;
            case "ly": case "lyrics": {
                // 0.14, Python 3.3: the title typed after ly, else the user's last p search.
                String q = PyNet.strip(arg);
                if (q.isEmpty()) { String last = lastSearchQuery.get(uid); q = last == null ? "" : PyNet.strip(last); }
                if (q.isEmpty()) {
                    reply.say("No recent song to search lyrics for. Use 'ly <song title>' to search for a specific song.");
                    return;
                }
                startLyricsFetch(uid, q, reply);
                return;
            }
            case "gm": case "gemini":
                // 1.8 Gemini Live voice chat with mute/unmute and voice selection
                geminiCmd(uid, nick, arg, reply);
                return;
            case "ai":
                // 0.14, Python 3.3: ask Gemini on a thread; the answer comes back in the same place.
                if (arg.isEmpty()) { reply.say("Usage: ai <question>"); return; }
                askAi(arg, reply);
                return;
            default:
                if (priv) reply.say("Unknown command. Type h for help."); // 0.18: the old fixed list was out of date
        }
    }

    // ------------------------------------------------------------------ wp (0.13, Python 3.3 handle_wattpad_state)

    private void wattpadAnswer(int uid, String content, Replier reply) {
        WpState st = wpState.get(uid);
        String cmd = content.toLowerCase(Locale.ROOT).trim();
        if (cmd.equals("cancel")) {
            wpState.remove(uid);
            reply.say("Cancelled.");
            return;
        }
        switch (st.step) {
            case "WAITING_LINK":
                if (!(content.contains("wattpad.com/story/") || content.contains("wattpad.com/v/"))) {
                    reply.say("Invalid Wattpad link.");
                    return;
                }
                st.url = content.trim();
                st.step = "WAITING_FORMAT";
                reply.say("Format: 1. TXT  2. EPUB");
                return;
            case "WAITING_FORMAT":
                // Python: 1 is TXT; 2 makes an EPUB file, named .epub (Python's menu says \"PDF\";
                // 0.16 says EPUB, what it really makes). pdf still works as an answer.
                if (cmd.equals("1") || cmd.equals("txt")) st.format = "txt";
                else if (cmd.equals("2") || cmd.equals("pdf") || cmd.equals("epub")) st.format = "epub";
                else { reply.say("Format: 1. TXT  2. EPUB"); return; }
                if (st.format.equals("epub")) {
                    st.step = "WAITING_IMAGES";
                    reply.say("Include images? 1. Yes  2. No");
                } else {
                    st.step = "WAITING_DELIVERY";
                    reply.say("Deliver via: 1. Email  2. Telegram  3. Upload to Channel");
                }
                return;
            case "WAITING_IMAGES": {
                boolean yes = cmd.equals("yes") || cmd.equals("y") || cmd.equals("e") || cmd.equals("1");
                boolean no = cmd.equals("no") || cmd.equals("n") || cmd.equals("h") || cmd.equals("2");
                if (!yes && !no) { reply.say("Include images in output?"); return; }
                st.images = yes;
                st.step = "WAITING_DELIVERY";
                reply.say("Deliver via: 1. Email  2. Telegram  3. Upload to Channel");
                return;
            }
            case "WAITING_DELIVERY":
                if (cmd.equals("1")) {
                    st.step = "WAITING_EMAIL";
                    reply.say("Enter your email address:");
                } else if (cmd.equals("2")) {
                    st.step = "WAITING_TELEGRAM_ID";
                    reply.say("Enter your Telegram username:");
                } else if (cmd.equals("3")) {
                    wpState.remove(uid);
                    reply.say("\u23F3 Processing Wattpad story...");
                    runWattpadTask(st, null, null, reply);
                } else {
                    reply.say("Deliver via: 1. Email  2. Telegram  3. Upload to Channel");
                }
                return;
            case "WAITING_EMAIL": {
                String email = content.trim();
                if (!email.matches("[\\w.+\\-]+@[\\w\\-]+\\.[a-zA-Z]{2,}")) { reply.say("Invalid email address."); return; }
                wpState.remove(uid);
                reply.say("Sending to email..."); // Python: "\uD83D\uDCE7 Sending to email..." (the emoji can't be sent, see bmp)
                runWattpadTask(st, email, null, reply);
                return;
            }
            case "WAITING_TELEGRAM_ID": {
                String tg = content.trim();
                if (!tg.matches("-?\\d+")) { reply.say("Invalid Telegram username."); return; }
                wpState.remove(uid);
                reply.say("Sending via Telegram..."); // Python: "\uD83D\uDCF2 Sending via Telegram..."
                runWattpadTask(st, null, tg, reply);
                return;
            }
            default:
                wpState.remove(uid);
        }
    }

    /** Python run_wattpad_task / process_wattpad, on its own thread; replies and the upload go back to the bot's loop. */
    private void runWattpadTask(WpState st, String email, String telegramId, Replier reply) {
        final String url = st.url, fmt = st.format;
        final boolean images = st.images;
        final Replier say = s -> post(() -> reply.say(s));
        Thread t = new Thread(() -> {
            File root = new File(pf.workDir(), "wattpad");
            File[] old = root.listFiles(); // folders of earlier uploads, empty once they went up
            if (old != null) for (File o : old) { String[] in = o.list(); if (in != null && in.length == 0) o.delete(); }
            File dir = new File(root, String.valueOf(System.nanoTime()));
            Wattpad.Result r;
            try {
                r = Wattpad.build(url, fmt, images, dir, msg -> pf.log(msg));
            } catch (Throwable e) {
                pf.log("Wattpad Process Error: " + e);
                say.say("Error: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                deleteDir(dir);
                return;
            }
            pf.log("Wattpad: " + r.fileName + " (" + r.parts + " parts, " + r.images + " images, " + r.file.length() / 1024 + " KB)");
            Mailer.Settings gs = Mailer.Settings.load(globalSettingsFile());
            if (email != null) {
                try {
                    say.say("Sending " + r.fileName + " to " + email + "... Please wait.");
                    Mailer.sendEmailFile(gs, email, r.file, r.fileName, fmt);
                    say.say("Done! Your requested " + r.fileName + " has been sent to " + email + ". Please check your inbox.");
                } catch (Throwable e) {
                    pf.log("Wattpad email error: " + e);
                    say.say("Failed to send email: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                } finally {
                    deleteDir(dir);
                }
                return;
            }
            if (telegramId != null) {
                try {
                    say.say("Sending " + r.fileName + " to your Telegram... Please wait.");
                    Mailer.sendTelegramFile(gs, telegramId, r.file, "\uD83D\uDCD6 " + r.title + " (" + fmt.toUpperCase(Locale.ROOT) + ")");
                    say.say("Done! " + r.fileName + " has been sent to your Telegram.");
                } catch (Throwable e) {
                    pf.log("Wattpad Telegram error: " + e);
                    say.say("Failed to send to Telegram: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                } finally {
                    deleteDir(dir);
                }
                return;
            }
            final File f = r.file;
            post(() -> {
                reply.say("Uploading " + f.getName() + "...");
                pf.log("Uploading " + f.getName() + " to channel " + tt.getMyChannelID());
                upload(f, reply, "wattpad", null, null); // the local copy is deleted when the upload ends
            });
        }, "wattpad");
        t.setDaemon(true);
        t.start();
    }

    private static void deleteDir(File d) {
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
    }

    // ------------------------------------------------------------------ ai (Python 3.3 _ask_gemini)

    private void askAi(String question, Replier reply) {
        final Replier say = s -> post(() -> reply.say(s));
        Thread t = new Thread(() -> {
            try {
                say.say("\uD83E\uDD14 Thinking...");
                String answer = Ai.ask(question, m -> pf.log(m));
                if (answer.isEmpty()) answer = "I couldn't find an answer.";
                String replyText = "\uD83E\uDD16 " + answer;
                if (PyNet.len(replyText) > 480) {
                    for (String chunk : Ai.splitLong(replyText)) {
                        say.say(I18n.RAW + chunk);   // 1.9: the AI's own words are never translated
                        Thread.sleep(300);
                    }
                } else {
                    say.say(I18n.RAW + replyText);
                }
            } catch (Throwable ex) {
                String err = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                pf.log("Gemini AI error: " + err);
                say.say("AI error: " + err);
            }
        }, "ai");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ ly (Python 3.3 lyrics)

    /** Python _start_lyrics_fetch, on its own thread. */
    private void startLyricsFetch(int uid, String query, Replier reply) {
        final Replier say = s -> post(() -> reply.say(s));
        Thread t = new Thread(() -> {
            String[] at = Lyrics.parseArtistTitle(query);
            String artist = at[0], title = at[1];
            String display = !artist.isEmpty() ? artist + " - " + title : title;
            say.say("\uD83D\uDD0D Searching lyrics...");
            List<String[]> found = Lyrics.fetchAll(artist, title, m -> pf.log(m));
            post(() -> {
                if (found.isEmpty()) {
                    reply.say("Lyrics not found.");
                    lyricsState.remove(uid);
                    return;
                }
                LyState st = new LyState();
                st.title = display;
                if (found.size() == 1) {
                    st.step = "WAITING_DELIVERY";
                    st.lyrics = found.get(0)[1];
                    lyricsState.put(uid, st);
                    reply.say("" + display + "\nI found these lyrics on " + found.get(0)[0] + ".");
                    reply.say(LYRICS_DELIVERY_PROMPT);
                    return;
                }
                st.step = "WAITING_SOURCE";
                st.sourcesFound = found;
                lyricsState.put(uid, st);
                StringBuilder names = new StringBuilder();
                for (String[] f : found) { if (names.length() > 0) names.append(", "); names.append(f[0]); }
                reply.say("" + display + "\nI found these lyrics on multiple sources: " + names + ".");
                reply.say(lyricsSourcePrompt(found));
            });
        }, "lyrics");
        t.setDaemon(true);
        t.start();
    }

    static final String LYRICS_DELIVERY_PROMPT =
            "How would you like to receive it?\n1. Upload to channel\n2. Email\n3. Telegram\n(Reply with 1, 2, or 3 \u2014 or 'cancel')";

    private static String lyricsSourcePrompt(List<String[]> found) {
        StringBuilder o = new StringBuilder();
        for (int i = 0; i < found.size(); i++) { if (i > 0) o.append('\n'); o.append(i + 1).append(". ").append(found.get(i)[0]); }
        return "Which source would you like to get the lyrics from?\n" + o + "\n(Reply with the number, or 'cancel')";
    }

    private static final java.util.regex.Pattern LY_EMAIL = java.util.regex.Pattern.compile(
            "[\\p{L}\\p{N}_.+\\-]+@[\\p{L}\\p{N}_\\-]+\\.[a-zA-Z]{2,}\n?"); // Python's Unicode \w
    private static final java.util.regex.Pattern LY_TG = java.util.regex.Pattern.compile("-?\\d+\n?");

    /** Python handle_lyrics_state. */
    private void lyricsAnswer(int uid, String content, Replier reply) {
        LyState st = lyricsState.get(uid);
        String c = PyNet.strip(content);
        String cmd = c.toLowerCase(Locale.ROOT);
        if (cmd.equals("cancel")) {
            lyricsState.remove(uid);
            reply.say("Cancelled.");
            return;
        }
        switch (st.step) {
            case "WAITING_SOURCE": {
                int n = pyDigits(cmd) ? parseOr(cmd, -1) : -1;
                if (n < 1 || n > st.sourcesFound.size()) { reply.say(lyricsSourcePrompt(st.sourcesFound)); return; }
                String[] chosen = st.sourcesFound.get(n - 1);
                st.step = "WAITING_DELIVERY";
                st.lyrics = chosen[1];
                st.sourcesFound = null;
                reply.say("Got it \u2014 using the lyrics from " + chosen[0] + ".");
                reply.say(LYRICS_DELIVERY_PROMPT);
                return;
            }
            case "WAITING_DELIVERY":
                if (!cmd.equals("1") && !cmd.equals("2") && !cmd.equals("3")) { reply.say(LYRICS_DELIVERY_PROMPT); return; }
                if (cmd.equals("1")) {
                    lyricsState.remove(uid);
                    deliverLyrics(st.lyrics, st.title, null, null, reply);
                } else if (cmd.equals("2")) {
                    st.step = "WAITING_EMAIL";
                    reply.say("Enter your email address:");
                } else {
                    st.step = "WAITING_TELEGRAM_ID";
                    reply.say("Enter your Telegram username:");
                }
                return;
            case "WAITING_EMAIL":
                if (!LY_EMAIL.matcher(c).matches()) { reply.say("Invalid email address."); return; }
                lyricsState.remove(uid);
                reply.say("Sending lyrics to " + c + "... Please wait.");
                deliverLyrics(st.lyrics, st.title, c, null, reply);
                return;
            case "WAITING_TELEGRAM_ID":
                if (!LY_TG.matcher(c).matches()) { reply.say("Invalid Telegram username."); return; }
                lyricsState.remove(uid);
                reply.say("Sending lyrics to your Telegram... Please wait.");
                deliverLyrics(st.lyrics, st.title, null, c, reply);
                return;
            default:
                lyricsState.remove(uid);
        }
    }

    /** Python str.isdigit() (Unicode digits too). */
    private static boolean pyDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    private static int parseOr(String s, int d) {
        try { return Integer.parseInt(s); } catch (Exception e) { return d; }
    }

    /** Python's lyrics TXT: the title, a line of = as long as it, a blank line, the lyrics. */
    static String lyricsFileText(String title, String lyrics) {
        StringBuilder b = new StringBuilder(title).append('\n');
        for (int i = 0; i < PyNet.len(title); i++) b.append('=');
        return b.append("\n\n").append(lyrics).toString();
    }

    /** Python: re.sub(r'[\\/*?:"<>|]', '', title).strip() + " - Lyrics.txt" */
    static String lyricsFileName(String title) {
        return PyNet.strip(title.replaceAll("[\\\\/*?:\"<>|]", "")) + " - Lyrics.txt";
    }

    /** Python _deliver_lyrics_server / _deliver_lyrics_email / _deliver_lyrics_telegram. */
    private void deliverLyrics(String lyrics, String title, String email, String telegramId, Replier reply) {
        final Replier say = s -> post(() -> reply.say(s));
        Thread t = new Thread(() -> {
            File root = new File(pf.workDir(), "lyrics");
            File[] old = root.listFiles(); // folders of earlier uploads, empty once they went up
            if (old != null) for (File o : old) { String[] in = o.list(); if (in != null && in.length == 0) o.delete(); }
            File dir = new File(root, String.valueOf(System.nanoTime()));
            String filename = lyricsFileName(title);
            File f = new File(dir, filename);
            String kind = email != null ? "email" : telegramId != null ? "Telegram" : "server";
            try {
                if (!dir.mkdirs() && !dir.isDirectory()) throw new java.io.IOException("[Errno 13] Permission denied: '" + f.getPath() + "'");
                try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f)) {
                    fo.write(lyricsFileText(title, lyrics).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                pf.log("Lyrics " + kind + " delivery error: " + m);
                if (email != null) say.say("Failed to send lyrics email: " + m);
                else if (telegramId != null) say.say("Failed to send lyrics to Telegram: " + m);
                else say.say("Error delivering lyrics: " + m);
                deleteDir(dir);
                return;
            }
            Mailer.Settings gs = Mailer.Settings.load(globalSettingsFile());
            if (email != null) {
                try {
                    Mailer.sendLyricsEmail(gs, email, f, filename, title);
                    say.say("Done! Lyrics for \"" + title + "\" have been sent to " + email + ". Check your inbox.");
                } catch (Throwable e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    pf.log("Lyrics email delivery error: " + m);
                    say.say("Failed to send lyrics email: " + m);
                } finally {
                    deleteDir(dir);
                }
                return;
            }
            if (telegramId != null) {
                try {
                    Mailer.sendTelegramFile(gs, telegramId, f, "Lyrics: " + title);
                    say.say("Done! Lyrics for \"" + title + "\" have been sent to your Telegram.");
                } catch (Throwable e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    pf.log("Lyrics Telegram delivery error: " + m);
                    say.say("Failed to send lyrics to Telegram: " + m);
                } finally {
                    deleteDir(dir);
                }
                return;
            }
            post(() -> {
                reply.say("Uploading lyrics for \"" + title + "\"...");
                upload(f, reply, "lyrics", () -> reply.say("Done! Lyrics for \"" + title + "\" uploaded to the channel."), null);
            });
        }, "lyrics");
        t.setDaemon(true);
        t.start();
    }

    /** Python's global_settings.json, beside the playlist folder (the Parekoy folder). */
    File globalSettingsFile() {
        String o = System.getProperty("parekoy.globalSettings");
        if (o != null) return new File(o);
        File pd = cfg.playlistDir == null || cfg.playlistDir.isEmpty()
                ? new File(new File(pf.workDir(), "Parekoy"), "playlist") : new File(cfg.playlistDir);
        return new File(pd.getParentFile(), "global_settings.json");
    }

    interface Replier { void say(String s); }

    // ------------------------------------------------------------------ gm / gemini (1.8, Gemini Live)

    private static volatile String geminiKey = "";
    private static volatile String geminiVoiceName = "Puck";
    private volatile GeminiLive gem;
    private volatile boolean gemMuted;

    public static void setGeminiVoice(String name) { if(name!=null && name.matches("[A-Za-z0-9_-]{1,32}")) geminiVoiceName=name; }
    public static String getGeminiVoice() { return geminiVoiceName; }
    public boolean geminiActive() { GeminiLive g = gem; return g != null && !g.isEnding(); }

    public static void setGeminiKey(String key) { geminiKey = key == null ? "" : key.trim(); }

    private void geminiCmd(int uid, String nick, String arg, Replier reply) {
        String raw=arg==null?"":arg.trim();
        String a=raw.toLowerCase(Locale.ROOT).trim();
        GeminiLive active=gem;
        if(active!=null && !active.isEnding()) {
            if(a.equals("mute")) { gemMuted=true; active.setMuted(true); player.gemini.setMuted(true); reply.say("Gemini muted. It keeps listening. Use gm unmute to resume."); return; }
            if(a.equals("unmute")) { gemMuted=false; active.setMuted(false); player.gemini.setMuted(false); reply.say("Gemini unmuted."); return; }
            if(gemMuted && !a.equals("stop") && !a.equals("end") && !a.equals("off") && !a.equals("x")) { reply.say("Gemini is muted. Use gm unmute or gm stop."); return; }
        }
        if (a.equalsIgnoreCase("voice")) { reply.say("Available Gemini voices: Puck, Charon, Kore, Fenrir, Aoede, Leda, Orus, Zephyr. Use gm voice <name>."); return; }
        if(a.equals("voices")) { reply.say("Gemini voice: " + geminiVoiceName + ". Choose with gm voice <name>."); return; }
        if(a.startsWith("voice ")) { String v=arg.trim().substring(6).trim(); if(!v.matches("(?i)Puck|Charon|Kore|Fenrir|Aoede|Leda|Orus|Zephyr")) { reply.say("Choose one of: Puck, Charon, Kore, Fenrir, Aoede, Leda, Orus, Zephyr."); return; } geminiVoiceName=v; if(active!=null) active.setVoiceName(v); reply.say("Gemini voice set to " + v + "."); return; }
        boolean stop = a.equals("stop") || a.equals("end") || a.equals("off") || a.equals("x");
        int mine = tt.getMyChannelID();
        Integer theirs = userChan.get(uid);
        if (theirs == null) {
            User u = new User();
            try { if (tt.getUser(uid, u)) theirs = u.nChannelID; } catch (Throwable ignored) { }
        }
        boolean here = mine > 0 && theirs != null && theirs == mine;
        GeminiLive g = gem;
        if (stop) {
            if (g == null || g.isEnding()) { reply.say("Gemini isn't on. Type gm to start a voice chat with it."); return; }
            if (!here && !isAdmin(uid)) { reply.say("Only people in my channel can stop the Gemini chat."); return; }
            gemMuted=false; player.gemini.setMuted(false);
            g.stop("Gemini chat ended by " + nick + ".", "gm stop by " + nick);
            return;
        }
        if (!a.isEmpty() && !a.equals("start") && !a.equals("on")) {
            reply.say("Usage: gm to start a voice chat with Gemini, gm stop to end it.");
            return;
        }
        if (g != null && !g.isEnding()) {
            reply.say(g.isReady()
                    ? "Gemini is already on (" + g.startedBy + " started it). Just talk, everyone in this channel is heard. Type gm stop to end it."
                    : "Gemini is starting (" + g.startedBy + " started it). One moment.");
            return;
        }
        if (mine <= 0 || !inChannel) { reply.say("I need to be in a channel first."); return; }
        if (!here) { reply.say("Join my channel to talk to Gemini."); return; }
        String key = geminiKey;
        if (key.isEmpty()) { reply.say(GeminiLive.noKeyMessage()); return; }
        final GeminiLive[] self = new GeminiLive[1];
        GeminiLive ng = new GeminiLive(key, nick, geminiVoiceName, new GeminiLive.Host() {
            @Override public void log(String line) { pf.log(line); }
            @Override public void say(String text) { postTask(() -> { if (gem == self[0] || gem == null) sendChannel(text); }); }
            @Override public void audio(short[] pcm24k) {
                boolean was = player.gemini.hasVoice();
                player.gemini.add(pcm24k);
                if (!was) player.liveWoke();
            }
            @Override public void interrupted() { player.gemini.cutOff(); }
            @Override public boolean speaking() { return player.gemini.speaking(); }
            @Override public void ended() {
                postTask(() -> {
                    if (gem != self[0]) return;
                    gem = null;
                    premium.setGemini(null);
                    player.gemini.setOn(false);   // the music comes back up over about 1.5 s
                    player.liveWoke();
                });
            }
        });
        ng.setVoiceName(geminiVoiceName);
        self[0] = ng;
        gem = ng;
        gemMuted=false; player.gemini.setMuted(false);
        player.gemini.setOn(true);
        premium.setGemini(ng);
        pf.log("Gemini: " + nick + " started a voice chat");
        reply.say("Starting Gemini...");
        ng.start();
    }

    /** Someone left or moved: the chat ends when nobody but the bot is left in its channel. */
    private void geminiCheckChannel() {
        GeminiLive g = gem;
        if (g == null || g.isEnding()) return;
        int mine = tt.getMyChannelID();
        if (mine > 0 && othersInChannel(mine) == 0) g.stop("", "everyone left the channel");
    }

    /** The bot is shutting down. */
    private void geminiShutdown() {
        GeminiLive g = gem;
        if (g != null) g.stop("", "the bot stopped");
        gem = null;
        player.gemini.setOn(false);
    }

    // ------------------------------------------------------------------ st, lock, rs (Python 3.3)

    private static final java.util.Set<String> ADMIN_CMDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "st", "cs", "status", "lock", "unlock", "rs", "soft_restart",
            "jail", "unjail", "jailtime", "jailed",    // 0.15
            "filter",                                   // 0.20
            "br", "bring", "rb", "rootmove", "rv",      // 0.16, Python admin_cmds has bring and rv
            "k", "orasinterval", "tm", "tmm", "gltt",          // 0.19, Python time_announce_interval / time_voice_select
            "qq", "quit", "qt", "exit", "global_qt",            // 0.24, Python admin_cmds has quit
            "cm", "cn", "bm", "setmotd", "cl"));                // 1.9.1
    /** 1.9.1, cm: commands whose replies stay private even with cm on: help (long), personal
     *  things (pm, your playlists, AI chats) and admin answers (ADMIN_CMDS). */
    static final java.util.Set<String> PRIVATE_REPLIES = new java.util.HashSet<>(java.util.Arrays.asList(
            "h", "help", "ch", "changes", "gs", "dj", "pm", "ai", "gm", "gemini", "pl", "playlist", "ad", "add", "pln", "xn", "xnxx", "ph", "pornhub", "del",
            "lc", "ulc", "tl", "cr", "credits", "about"));

    /** 1.9.1, cm: an error or a refusal goes to the person privately: a line that starts with
     *  an error or warning mark, or a usage line. */
    static boolean privateLine(String s) {
        if (s == null) return true;
        String t = s.trim();
        return t.startsWith("\u274C") || t.startsWith("\u26D4") || t.startsWith("\u26A0") || t.startsWith("\uD83D\uDEAB")
                || t.startsWith("Usage") || t.startsWith("Sorry") || t.startsWith("Access denied")
                || t.startsWith("You are not") || t.startsWith("Only ");
    }

    /** True when cm is on and the bot is in a channel. */
    boolean channelReplies() { return cfg.channelReplies && inChannel; }

    /** 1.9.1, cm: a private note about someone's request (queued, coming up next) goes to the channel with cm on. */
    private void requestNote(int uid, String text) {
        if (channelReplies()) sendChannel(text);
        else sendPrivate(uid, text);
    }

    /** The user has a menu or question open (their next message is its answer): its replies stay private. */
    private boolean hasOpenQuestion(int uid) {
        return wpState.containsKey(uid) || lyricsState.containsKey(uid) || bringState.containsKey(uid)
                || dlpState.containsKey(uid) || plState.containsKey(uid) || linkState.containsKey(uid)
                || rsState.containsKey(uid);
    }

    private static final java.util.Set<String> LOCK_FREE = new java.util.HashSet<>(java.util.Arrays.asList(
            "h", "help", "ch", "changes", "gs", "dj", "about", "cr", "credits"));
    private static final java.util.Set<String> KNOWN_CMDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "p", "play", "q", "queue", "n", "next", "s", "stop", "un", "autoplay", "v", "volume", "rf", "radio",
            "cm", "cn", "bm", "setmotd", "cl",
            "dl", "download", "fw", "follow", "h", "help", "ch", "changes", "gs", "dj", "il", "bili", "xn", "xnxx", "ph", "pornhub", "ap", "aparat", "apm", "aparatmusic", "ah", "ahangify", "sc", "soundcloud", "dm", "dailymotion", "pl", "playlist", "ad", "add", "pln",
            "del", "glp", "dlp", "gl", "getlink", "cr", "credits", "about", "st", "cs", "status", "np",
            "lock", "unlock", "rs", "soft_restart", "u", "url",
            "pq", "play_queue", "qd", "queue_delete", "m", "mode", "sh", "shuffle", "xf", "crossfade", "b", "prev",
            "wp", "wattpad", "ly", "lyrics", "ai", "gm", "gemini", "jail", "unjail", "jailtime", "jailed",
            "x", "pause", "br", "bring", "rb", "rootmove", "rv",
            "ss", "stop_all", "ytm", "yt",
            "ded", "dedicate", "j", "+", "-", "t", "ct", "oras", "c", "k", "orasinterval", "tm",
            "pm", "lc", "lock_channel", "ulc", "unlock_channel", "tl", "transfer_lock", "gltt", "filter",
            "qq", "quit", "qt", "exit", "global_qt"));

    /**
     * 0.15: Python's Server Browser menu (Manual Jail, Release, Edit Jail Time) as admin commands,
     * since the Android app has no server user list: jail <name> <minutes> [reason],
     * unjail <name> [reason], jailtime <name> <+/-minutes> <reason>, and jailed (the list).
     */
    private void jailCommand(String cmd, String arg, String nick, Replier reply) {
        if (cmd.equals("jailed")) {
            List<String> l = jail.list();
            if (l.isEmpty()) { reply.say("No one is in jail."); return; }
            reply.say("In jail: " + String.join("; ", l));
            return;
        }
        String[] a = arg.isEmpty() ? new String[0] : arg.split("\\s+", 3);
        if (cmd.equals("jail")) {
            if (a.length < 2) { reply.say("Usage: jail <nickname or username> <minutes> [reason]"); return; }
            int mins;
            try { mins = Integer.parseInt(a[1]); } catch (NumberFormatException e) { reply.say("Usage: jail <nickname or username> <minutes> [reason]"); return; }
            if (mins < 1 || mins > 1440) { reply.say("Minutes must be from 1 to 1440."); return; }
            int target = findUserByName(a[0]);
            if (target == 0) { reply.say("No user named " + a[0] + " is online."); return; }
            if (target == tt.getMyUserID()) { reply.say("I can't jail myself."); return; }
            pf.log("Jail command by " + nick + ": " + arg);
            jail.sendToJailManual(target, mins, a.length > 2 ? a[2] : "", reply::say);
            return;
        }
        if (a.length < 1) {
            reply.say(cmd.equals("unjail") ? "Usage: unjail <nickname or username> [reason]"
                    : "Usage: jailtime <nickname or username> <+/-minutes> <reason>");
            return;
        }
        String key = jail.findKey(a[0]);
        if (key == null) {
            int target = findUserByName(a[0]);
            key = target != 0 ? jail.keyOf(target) : a[0];
        }
        if (cmd.equals("unjail")) {
            pf.log("Unjail command by " + nick + ": " + arg);
            String rest = arg.contains(" ") ? arg.substring(arg.indexOf(' ') + 1).trim() : "";
            String err = jail.release(key, rest);
            reply.say(err != null ? err : "Released " + a[0] + " from jail.");
            return;
        }
        // jailtime: Python's Edit Jail Time needs a reason and a change that isn't 0
        if (a.length < 3) { reply.say("Usage: jailtime <nickname or username> <+/-minutes> <reason>"); return; }
        int delta;
        try { delta = Integer.parseInt(a[1].startsWith("+") ? a[1].substring(1) : a[1]); }
        catch (NumberFormatException e) { reply.say("Usage: jailtime <nickname or username> <+/-minutes> <reason>"); return; }
        if (delta == 0) { reply.say("Usage: jailtime <nickname or username> <+/-minutes> <reason>"); return; }
        pf.log("Jailtime command by " + nick + ": " + arg);
        String r = jail.edit(key, delta, a[2]);
        reply.say(r.contains(":") ? r : "Released " + r + " from jail (no time left).");
    }

    /** 0.16, Python x: holds the song where it is, or lets it go on; the status shows ⏸ while paused. */
    private void setPaused(boolean p, String by) {
        player.setPaused(p);
        pf.log((p ? "Pause" : "Resume") + " (by " + by + "): " + (current != null ? current.title : ""));
        refreshStatus();
    }

    /** 0.16, Python p on its own while a song plays: play_index(current_index), the song from the start. */
    private void restartCurrent() {
        Track t = current;
        pf.log("Restarting " + t.title + " from the start (p)");
        if (!t.radio && !t.isFresh() && t.webpageUrl != null && !t.webpageUrl.isEmpty()) {
            // the stream link may have run out: look the same video up again by its link
            // (not by the search words, which could find another video)
            Track req = Track.request(t.webpageUrl, t.requestedBy);
            req.link = true;
            req.bili = t.bili;
            req.requestedUid = t.requestedUid;
            req.title = t.title;
            req.keepTitle = true;
            playItem(req, null, false);
            return;
        }
        // the same song (or station) again, from the stream it already has
        xfItem = null;
        xfFrom = null;
        xfStarted = false;
        loadSeq++;
        t.startAt = 0;
        loading = t;
        loadingReply = null;
        startFound(t); // 1.5: blends in over itself, from the start
    }

    /** Python _get_nickname: the user's nickname, or "Unknown". */
    private String nickOf(int uid) {
        try {
            User u = new User();
            if (tt.getUser(uid, u) && u.szNickname != null && !u.szNickname.trim().isEmpty()) return u.szNickname.trim();
        } catch (Throwable ignored) { }
        return "Unknown";
    }

    /** 0.16, Python bring (br, bring, rb, rootmove) and rv. br: the people in the other channels come
     *  to the admin's channel; rv: the admin goes to them. One channel with people: done at once;
     *  more: a numbered menu (br adds "move all"). */
    private void bringCommand(int uid, String nick, boolean reverse, Replier reply) {
        try {
            User caller = new User();
            int here = tt.getUser(uid, caller) ? caller.nChannelID : 0;
            if (here <= 0) { reply.say("You need to be inside a channel first before using this command."); return; }
            List<BringSource> sources = new ArrayList<>();
            IntPtr cnt = new IntPtr();
            Channel[] chans = new Channel[0];
            if (tt.getServerChannels(null, cnt) && cnt.value > 0) {
                chans = new Channel[cnt.value];
                for (int i = 0; i < chans.length; i++) chans[i] = new Channel();
                if (!tt.getServerChannels(chans, cnt)) chans = new Channel[0];
            }
            int me = tt.getMyUserID();
            for (Channel c : chans) {
                if (c == null || c.nChannelID <= 0 || c.nChannelID == here) continue;
                User[] users;
                try {
                    IntPtr n = new IntPtr();
                    if (!tt.getChannelUsers(c.nChannelID, null, n) || n.value <= 0) continue;
                    users = new User[n.value];
                    for (int i = 0; i < users.length; i++) users[i] = new User();
                    if (!tt.getChannelUsers(c.nChannelID, users, n)) continue;
                } catch (Throwable e) { continue; }
                BringSource s = new BringSource();
                for (User u : users) {
                    if (u == null || u.nUserID == 0 || u.nUserID == me || u.nUserID == uid) continue;
                    s.uids.add(u.nUserID);
                    s.names.add(nickOf(u.nUserID));
                }
                if (s.uids.isEmpty()) continue;
                s.id = c.nChannelID;
                String nm = c.szName == null ? "" : c.szName.trim();
                s.name = nm.isEmpty() ? "Channel " + c.nChannelID : nm;
                sources.add(s);
            }
            if (sources.isEmpty()) {
                reply.say(reverse ? "No one else was found anywhere on the server for you to go to."
                        : "No one else was found anywhere on the server to bring over.");
                return;
            }
            if (sources.size() == 1) {
                BringSource only = sources.get(0);
                if (reverse) {
                    if (tt.doMoveUser(uid, only.id) > 0) {
                        reply.say("\u2705 Moved you to '" + only.name + "'.");
                        pf.log("RV: " + nickOf(uid) + " went to '" + only.name + "' (channel " + only.id + ").");
                    } else {
                        pf.log("RV: move error — the move command could not be sent");
                        reply.say("Something went wrong while trying to move you there.");
                    }
                } else {
                    int moved = moveUsersTo(only.uids, here);
                    reply.say("\u2705 Brought " + moved + " user(s) from '" + only.name + "' to your channel.");
                    pf.log("Bring: " + nickOf(uid) + " brought " + moved + " users from '" + only.name + "' to channel " + here + ".");
                }
                return;
            }
            StringBuilder b = new StringBuilder("People are scattered across multiple channels:");
            for (int i = 0; i < sources.size(); i++) {
                BringSource s = sources.get(i);
                b.append('\n').append(i + 1).append(". ").append(s.name).append(": ").append(String.join(", ", s.names));
            }
            if (!reverse) b.append('\n').append(sources.size() + 1).append(". Move ALL of them to you");
            b.append("\nReply with the number of your choice.");
            BringState st = new BringState();
            st.channels = sources;
            st.targetCid = here;
            st.reverse = reverse;
            bringState.put(uid, st);
            reply.say(b.toString());
        } catch (Throwable e) {
            pf.log((reverse ? "RV" : "Bring") + " command error: " + e);
            reply.say(reverse ? "Something went wrong while trying to move you over."
                    : "Something went wrong while trying to bring everyone over.");
        }
    }

    /** Python _move_users_to: moves each user, and counts the moves that went out. */
    private int moveUsersTo(List<Integer> uids, int cid) {
        int moved = 0;
        for (int u : uids) {
            try {
                if (tt.doMoveUser(u, cid) > 0) moved++;
                else pf.log("Bring: move error for user " + u + " — the move command could not be sent");
            } catch (Throwable e) {
                pf.log("Bring: move error for user " + u + " — " + e);
            }
        }
        return moved;
    }

    /** Python _handle_bring_selection: the admin's number after a br or rv menu. */
    private void bringAnswer(int uid, String text, Replier reply) {
        BringState st = bringState.remove(uid);
        if (st == null) return;
        List<BringSource> sources = st.channels;
        int choice;
        try { choice = Integer.parseInt(text.trim()); }
        catch (NumberFormatException e) {
            reply.say("That's not a valid number — the request was cancelled. Please run the command again.");
            return;
        }
        if (st.reverse) {
            if (choice >= 1 && choice <= sources.size()) {
                BringSource s = sources.get(choice - 1);
                if (tt.doMoveUser(uid, s.id) > 0) {
                    reply.say("\u2705 Moved you to '" + s.name + "'.");
                    pf.log("RV: " + nickOf(uid) + " chose and went to '" + s.name + "' (channel " + s.id + ").");
                } else {
                    pf.log("RV: move error — the move command could not be sent");
                    reply.say("Something went wrong while trying to move you there.");
                }
            } else {
                reply.say("That number isn't one of the choices — the request was cancelled. Please run the command again.");
            }
            return;
        }
        if (choice == sources.size() + 1) {
            List<Integer> all = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (BringSource s : sources) { all.addAll(s.uids); names.addAll(s.names); }
            int moved = moveUsersTo(all, st.targetCid);
            reply.say("\u2705 Brought " + moved + " user(s) from all channels to your channel: " + String.join(", ", names));
            pf.log("Bring: " + nickOf(uid) + " chose 'move all' — " + moved + " users moved to channel " + st.targetCid + ".");
        } else if (choice >= 1 && choice <= sources.size()) {
            BringSource s = sources.get(choice - 1);
            int moved = moveUsersTo(s.uids, st.targetCid);
            reply.say("\u2705 Brought " + moved + " user(s) from '" + s.name + "' to your channel: " + String.join(", ", s.names));
            pf.log("Bring: " + nickOf(uid) + " chose '" + s.name + "' — " + moved + " users moved to channel " + st.targetCid + ".");
        } else {
            reply.say("That number isn't one of the choices — the bring request was cancelled. Please run the command again.");
        }
    }

    /** 0.17: the song search for p, q, n and b: YouTube Music's Topic songs with ytm, else YouTube. */
    private List<YouTube.MixEntry> songSearch(String kw, int n) throws Exception {
        if (ytm) return YouTube.ytmSearch(pf, kw, n);
        return YouTube.searchList(pf, kw, n);
    }

    /** 0.17, Python _set_search_provider: ytm (true) or yt (false), saved for this server. */
    private void setSearchProvider(boolean on, Replier reply) {
        String name = on ? "YouTube Music" : "YouTube";
        if (ytm == on) { reply.say("The search provider is already " + name + "."); return; }
        ytm = on;
        try { pf.saveYtm(on); } catch (Throwable ignored) { }
        autoNext = null; // Python drops the prefetched autoplay pick: it came from the other provider
        pf.log("Search provider: " + name);
        reply.say("Search provider switched to " + name + " - searches"
                + (on ? " and autoplay now play official Topic songs only." : " now use regular YouTube."));
    }

    /** 0.17, Python stop_all (ss): stop the music and empty the queue (s keeps the queue). */
    /** s (0.25): Python engine.stop(). mpv stops the song, and because it was playing, mpv
     *  reports that it went idle, which runs Python's on_playback_ended: in mode 2 the song that
     *  was playing leaves the queue and the next one starts (mode 1 moves on, mode 4 wraps, mode 3
     *  starts the same song again; a queue a u link put aside comes back). engine.stop() has
     *  already cleared the song's address by then, so autoplay doesn't pick a song: with nothing
     *  left in the queue, the bot stays stopped. When nothing is playing, mpv is already idle and
     *  reports nothing, so nothing else happens (a song still being looked up goes on, as in
     *  Python, where stop doesn't touch the lookup). */
    private void stopSong(Replier reply) {
        boolean wasPlaying = player.current() != null;
        // 1.9.22 (owner's call): s while a song was still being looked up (or while autoplay was
        // picking one) drops that lookup too, so the song cannot start playing after the stop.
        boolean wasLoading = !wasPlaying && (loading != null || loadingReply != null || autoWaiting);
        // 0.26: Python engine.stop() leaves mpv's pause as it was, so after x the next song
        // loads but stays paused (silent) until x or p resumes it
        boolean wasPaused = wasPlaying && player.isPaused();
        if (wasPlaying) {
            xfItem = null;   // Python cancel_crossfade(); the queue stays where the crossfade put it
            xfFrom = null;
            xfStarted = false;
            loadSeq++;
            loading = null;
            loadingReply = null;
            autoWaiting = false;
            loadStartedAt = 0;
            if (!wasPaused && (upPeek() != null || intQueue != null)) {
                // 1.5: the next song in the queue blends in over this one
                player.cancelCrossfade();
                player.linger();
            } else player.stop();
            current = null;
        } else if (wasLoading) {
            loadSeq++;
            loading = null;
            loadingReply = null;
            loadStartedAt = 0;
            autoWaiting = false;
        }
        refreshStatus();
        reply.say("\u23F9 Playback stopped.");
        if (!wasPlaying) return;
        pf.log("Stopped (s): going on in the queue like Python" + (wasPaused ? " (paused with x: the next song starts paused)" : ""));
        holdOnStart = wasPaused;
        loadStartedAt = System.currentTimeMillis();
        Track nx = upNext();
        if (nx != null) {
            if (pmMode != 3) notifyComingUp(nx);
            dedicationIntro(nx);
            playItem(nx, null, false);
            return;
        }
        loadStartedAt = 0;
        if (intQueue != null) { restoreInterrupted(); return; }
        holdOnStart = false;
        refreshStatus();
    }

    // ------------------------------------------------------------------ 1.2: n, b, pn

    /** A song's name for a reply: its title, else what was typed. */
    private static String nameOf(Track t) {
        return t.title != null && !t.title.isEmpty() ? t.title : t.query;
    }

    /**
     * 1.2 n: the next song, like a media player's Next. It moves on like s (the song b stepped
     * back from first, then the queue; with repeat one it still moves on). With nothing queued,
     * autoplay picks a song when it's on; else playback stops, like s. During a radio station
     * with nothing queued it keeps playing and points to nn.
     */
    private void nextTrack(Replier reply) {
        boolean radioNow = current != null && current.radio;
        Track pending = xfItem;   // a crossfade already took the next song off the queue: n plays it
        boolean has = pending != null || hasSkipNext() || intQueue != null;
        if (radioNow && !has) {
            reply.say("Nothing is queued after this station. Type nn for the next station.");
            return;
        }
        boolean wasOn = player.current() != null || loading != null;
        if (!wasOn && !has) { reply.say("Nothing is playing and the queue is empty."); return; }
        boolean canAuto = !has && autoplay && lastWasYouTube && current != null;
        Track autoReq = canAuto ? autoplayRequest() : null;   // ready ahead of time for this song
        if (canAuto && current.id != null && !current.id.isEmpty()) { lastPlayedId = current.id; lastPlayedTitle = current.title; }
        boolean comes = has || autoReq != null || canAuto;
        if (player.current() != null) {
            xfItem = null;
            xfFrom = null;
            xfStarted = false;
            if (comes && !player.isPaused()) {
                // 1.5: the song on now plays on until the next one blends in over it
                player.cancelCrossfade();
                player.linger();
            } else player.stop();
            current = null;
        }
        loadSeq++;          // a song still being looked up is skipped too
        loading = null;
        loadingReply = null;
        autoWaiting = false;
        holdOnStart = false;
        loadStartedAt = System.currentTimeMillis();
        Track nx = pending != null ? pending : has ? skipNext() : null;
        if (nx != null) {
            pf.log("Next (n): " + nameOf(nx));
            if (pmMode != 3) notifyComingUp(nx);
            dedicationIntro(nx);
            reply.say("\u23ED Next: " + nameOf(nx));
            nx.npSaid = true;
            nx.npId = null;
            playItem(nx, reply, false);
            return;
        }
        if (intQueue != null) {
            reply.say("\u23ED Next: back to the queue from before the link.");
            restoreInterrupted();
            return;
        }
        if (autoReq != null) {
            pf.log("Next (n): autoplay's pick " + autoReq.title);
            pmPlayNow(autoReq);
            reply.say("\u23ED Next (autoplay): " + nameOf(autoReq));
            autoReq.npSaid = true;
            playItem(autoReq, reply, false);
            return;
        }
        if (canAuto) {
            pf.log("Next (n): autoplay is finding a song");
            reply.say("\u23ED Skipped. Autoplay is finding the next song...");
            playAutoplay();
            return;
        }
        loadStartedAt = 0;
        player.stop();
        pmClear();
        refreshStatus();
        pf.log("Next (n): nothing left in the queue, stopped");
        reply.say("\u23F9 That was the last song in the queue. Playback stopped.");
    }

    /**
     * 1.2 b: back to the song that played before, like a media player's Previous. The song on now
     * goes in front, so n (or the end of the song b played) comes back to it. With nothing
     * playing, b plays the last song that played.
     */
    private void backTrack(Replier reply) {
        Track prev = null;
        boolean fromHistory = false;
        if (current == null && lastStarted != null && (loading == null || !sameSong(lastStarted, loading)))
            prev = replayRequest(lastStarted);
        if (prev == null && !history.isEmpty()) { prev = history.pollLast(); fromHistory = true; }
        if (prev == null) { reply.say("\u23EE No previous song yet."); return; }
        Track now = current != null ? current : loading;
        if (xfItem != null && fromHistory) {
            // a crossfade already took the next song off the queue: it waits behind the song on now
            Track pend = xfItem;
            xfItem = null;
            xfFrom = null;
            xfStarted = false;
            player.cancelCrossfade();
            pend.startAt = 0;
            forward.addFirst(pend);
        }
        if (now != null && fromHistory) {
            Track keep = now.radio || now.request == null ? replayRequest(now) : now.request;
            if (keep != null) {
                keep.startAt = 0;
                keep.starts = 0;
                keep.npSaid = false;
                forward.addFirst(keep);
                prev.backFrom = keep;
            }
        }
        prev.backNav = true;
        prev.npSaid = true;
        pf.log("Back (b): " + nameOf(prev) + (now != null ? "; then " + nameOf(now) + " again with n" : ""));
        reply.say("\u23EE Previous: " + nameOf(prev));
        loadStartedAt = System.currentTimeMillis();
        playItem(prev, reply, false);
    }

    /**
     * 1.2 pn: "play next". Like q, but the song goes to the top of the queue, right after the song
     * that's playing. A playlist link goes in as a block, in order. With nothing playing, it
     * plays now.
     */
    private void playNextCmd(int uid, String nick, String arg, Replier reply) {
        final String q = arg.trim();
        if (isLink(q) && YouTube.isPlaylistUrl(q)) {
            reply.say("\u23F3 Fetching playlist/album tracks to play next...");
            lookups.submit(() -> {
                YouTube.LinkList list = null;
                String err = null;
                try { list = YouTube.playlist(pf, q); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
                final YouTube.LinkList l = list;
                final String er = err;
                post(() -> {
                    if (!running) return;
                    if (er != null) { reply.say("Play next error: " + er); return; }
                    if (l == null || l.items.isEmpty()) { reply.say("No tracks found in that playlist/album."); return; }
                    List<Track> items = new ArrayList<>();
                    for (String[] e : l.items) {
                        Track it = Track.request(e[0], nick);
                        it.title = e[1];
                        it.viaQueue = true;   // like q with a playlist: no "coming up next" for each song
                        it.reply = reply;
                        items.add(it);
                    }
                    boolean now = insertNext(items);
                    pf.log("Play next: " + items.size() + " tracks from " + l.title + " by " + nick + (now ? " (playing now)" : ""));
                    reply.say(now ? "\u25B6 Playing " + items.size() + " tracks from \"" + l.title + "\" now, in order."
                            : "\u23ED " + items.size() + " tracks from \"" + l.title + "\" will play next, in order.");
                });
            });
            return;
        }
        final Track req = Track.request(q, nick);
        req.requestedUid = uid;
        req.viaQueue = true;
        req.reply = reply;
        if (isLink(q) && !YouTube.isYouTubeHost(q)) { req.link = true; req.source = "Link"; }
        req.resolving = true;
        lookups.submit(() -> {
            Track found = null;
            String err = null;
            try { found = resolveRequest(req); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final Track f = found;
            final String er = err;
            post(() -> {
                req.resolving = false;
                if (!running) return;
                if (f == null) {
                    pf.log("Play next: " + q + ": " + er);
                    reply.say(er == null || er.toLowerCase(java.util.Locale.ROOT).contains("no result")
                            ? "No results found for: " + q : "Play next error: " + er);
                    return;
                }
                req.resolved = f;
                req.title = f.title;
                List<Track> one = new ArrayList<>();
                one.add(req);
                boolean now = insertNext(one);
                pf.log("Play next: " + f.title + " by " + nick + (now ? " (playing now)" : ""));
                if (!now) reply.say("\u23ED Playing next: " + f.title);
            });
        });
    }

    /** 1.2 pn: puts songs right after the one playing (in front of a song b stepped back from).
     *  With nothing playing or loading, the first one plays now; returns true then. */
    private boolean insertNext(List<Track> items) {
        for (Track it : items) it.playNext = true;
        if (current == null && loading == null) {
            queue.addAll(0, items);
            pmIndex = 0;
            Track first = items.get(0);
            loadStartedAt = System.currentTimeMillis();
            playItem(first, items.size() == 1 ? first.reply : null, false);
            return true;
        }
        if (!forward.isEmpty()) {
            for (int i = items.size() - 1; i >= 0; i--) forward.addFirst(items.get(i));
        } else {
            int pos = pmIndex >= 0 && pmIndex < queue.size() ? pmIndex + 1 : 0;
            queue.addAll(pos, items);
        }
        prefetch();
        refreshStatus();
        return false;
    }

    private void stopAll(Replier reply) {
        // what s does (Python engine.stop()) ...
        xfItem = null;
        xfFrom = null;
        xfStarted = false;
        loadSeq++;
        loading = null;
        loadingReply = null;
        autoWaiting = false;
        loadStartedAt = 0;
        holdOnStart = false;
        player.stop();
        current = null;
        // ... and then Python pm.clear(): the queue, and a queue a u link had put aside
        pmClear();
        intQueue = null;
        refreshStatus();
        pf.log("Stopped and cleared the queue (ss)");
        reply.say("\u23F9 Playback stopped and queue cleared.");
    }

    /** An online user whose nickname or username is name (case ignored), else 0. */
    private int findUserByName(String name) {
        try {
            IntPtr n = new IntPtr();
            if (tt.getServerUsers(null, n) && n.value > 0) {
                User[] users = new User[n.value];
                for (int i = 0; i < users.length; i++) users[i] = new User();
                if (tt.getServerUsers(users, n)) {
                    for (int i = 0; i < Math.min(n.value, users.length); i++) {
                        User u = users[i];
                        if (u == null || u.nUserID == 0) continue;
                        if (name.equalsIgnoreCase(u.szNickname) || name.equalsIgnoreCase(u.szUsername)) return u.nUserID;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return 0;
    }

    /** Python is_admin: the user's username or nickname is in the Bot admins list. */
    private boolean isAdmin(int uid) {
        try {
            User u = new User();
            if (!tt.getUser(uid, u)) return false;
            return admins.contains(u.szUsername) || admins.contains(u.szNickname);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Python gender_suffix: " (Man)", " (Woman)" or nothing, added after the status text. */
    private String genderSuffix() {
        if (cfg.statusMode == 0) return " (Man)";
        if (cfg.statusMode == 256) return " (Woman)";
        return "";
    }

    private void changeStatus(String text) {
        String s = text == null ? "" : text;
        if (s.length() > 500) s = s.substring(0, 500);
        tt.doChangeStatus(cfg.statusMode, bmp(s));
    }

    /** Python "status" (st, cs): st <text> sets the custom status, st alone clears it. */
    private void cmdStatus(String val, Replier reply) {
        if (!val.isEmpty()) {
            customStatus = val;
            cfg.status = val;
            pf.saveStatus(val);
            changeStatus(val + genderSuffix());
            pf.log("Status set: " + val);
            reply.say("\u2705 Status updated.");
        } else {
            // st alone: no status at all (not a "Ready" text), like Python
            customStatus = "";
            cfg.status = "";
            pf.saveStatus("");
            changeStatus(genderSuffix());
            pf.log("Status cleared");
            reply.say("\u21A9 Status reverted.");
        }
    }

    // ------------------------------------------------------------------ 1.9.1 commands

    /** cm [on|off]: replies to private requests go to the channel (on) or stay private (off). */
    private void cmdChannelReplies(String arg, Replier reply) {
        String a = arg.trim().toLowerCase(Locale.ROOT);
        boolean on;
        if (a.isEmpty()) on = !cfg.channelReplies;
        else if (a.equals("on") || a.equals("1") || a.equals("enable") || a.equals("yes")) on = true;
        else if (a.equals("off") || a.equals("0") || a.equals("disable") || a.equals("no")) on = false;
        else { reply.say("Usage: cm on, cm off, or cm alone to switch"); return; }
        cfg.channelReplies = on;
        pf.saveChannelReplies(on);
        pf.log("Channel replies " + (on ? "on" : "off"));
        reply.say(on ? "\u2705 Channel messages on: my replies to requests sent by private message now go to the channel. Errors and admin replies stay private."
                : "\u2705 Channel messages off: I reply by private message again.");
    }

    static final String DEFAULT_NICK = "Parekoy";

    /** cn <name>: the bot's nickname now and from now on; cn alone goes back to Parekoy. */
    private void cmdNickname(String arg, Replier reply) {
        String name = arg.trim();
        if (name.isEmpty()) name = DEFAULT_NICK;
        if (name.length() > 100) { reply.say("\u274C That nickname is too long (100 characters at most)."); return; }
        cfg.nickname = name;
        pf.saveNickname(name);
        int id = 0;
        try { id = tt.doChangeNickname(bmp(name)); } catch (Throwable ignored) { }
        pf.log("Nickname set: " + name + (id > 0 ? "" : " (not connected, used from the next log in)"));
        reply.say(arg.trim().isEmpty() ? "\u21A9 Nickname back to " + name + "."
                : "\u2705 Nickname changed to " + name + ".");
    }

    /** bm <message>: a broadcast message to the whole server, from the bot's account. */
    private void cmdBroadcast(String nick, String arg, Replier reply) {
        String text = arg.trim();
        if (text.isEmpty()) { reply.say("Usage: bm <message>"); return; }
        if (!inChannel) { reply.say("\u274C I'm not connected to the server right now."); return; }
        if (!canBroadcast()) {
            reply.say("\u274C I can't send broadcast messages: my account on this server doesn't have the right to send broadcasts. A server admin can give the bot's account that right.");
            return;
        }
        List<String> parts = split(text, 480);
        boolean sent = false;
        for (String part : parts) {
            TextMessage msg = new TextMessage();
            msg.nMsgType = TextMsgType.MSGTYPE_BROADCAST;
            msg.nToUserID = 0;
            msg.nChannelID = 0;
            msg.szMessage = bmp(part);
            msg.bMore = false;
            int id = tt.doTextMessage(msg);
            if (id <= 0) break;
            sent = true;
            synchronized (bmCmds) {
                if (bmCmds.size() > 50) bmCmds.clear();
                bmCmds.put(id, reply);
            }
        }
        if (!sent) { reply.say("\u274C The broadcast couldn't be sent."); return; }
        pf.log("Broadcast by " + nick + ": " + text);
        reply.say("\u2705 Broadcast sent to the whole server.");
    }

    /** bm commands waiting for the server, so a refusal reaches whoever sent it. */
    private final Map<Integer, Replier> bmCmds = new HashMap<>();

    /** The server refused a bm broadcast: tell whoever sent it. */
    private boolean bmRefused(int cmdId, String why) {
        Replier r;
        synchronized (bmCmds) { r = bmCmds.remove(cmdId); }
        if (r == null) return false;
        r.say("\u274C The server refused the broadcast: " + (why == null || why.isEmpty() ? "no right to send broadcasts" : why) + ".");
        return true;
    }

    /** The bot's account may send broadcasts (an admin account, or the broadcast right). Unknown: try. */
    private boolean canBroadcast() {
        try {
            UserAccount ua = new UserAccount();
            if (!tt.getMyUserAccount(ua)) return true;
            return (ua.uUserType & UserType.USERTYPE_ADMIN) != 0
                    || (ua.uUserRights & UserRight.USERRIGHT_TEXTMESSAGE_BROADCAST) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    /** setmotd <text>: the message of the day (the greeting for people who come in); setmotd off
     *  turns it off; setmotd alone shows it. */
    private void cmdSetMotd(String arg, Replier reply) {
        String text = arg.trim();
        if (text.isEmpty()) {
            String cur = cfg.motd == null ? "" : cfg.motd.trim();
            reply.say(cur.isEmpty() ? "No MOTD is set. Usage: setmotd <text>, or setmotd off to turn it off"
                    : "MOTD: " + cur + "\nsetmotd <text> changes it, setmotd off turns it off.");
            return;
        }
        boolean off = text.equalsIgnoreCase("off") || text.equalsIgnoreCase("clear") || text.equalsIgnoreCase("none");
        cfg.motd = off ? "" : text;
        pf.saveMotd(cfg.motd);
        pf.log(off ? "MOTD turned off" : "MOTD set: " + text);
        reply.say(off ? "\u21A9 MOTD turned off." : "\u2705 MOTD set. People who come in are greeted with: Welcome <name>, " + text);
    }

    /** cl <language>: the language of the bot's messages on this server; cl alone lists them.
     *  English is built in; the others are the translation files in Parekoy/language. */
    private void cmdLanguage(String arg, Replier reply) {
        I18n.reload();
        List<String> langs = I18n.available();
        String cur = lang();
        String a = arg.trim();
        if (a.isEmpty()) {
            StringBuilder b = new StringBuilder("Languages (cl <number or name>):");
            if (langs.isEmpty()) b.append('\n').append("No translation files yet. Put them in the language folder inside the Parekoy folder.");
            b.append('\n').append(I18n.RAW).append("1. English").append("en".equals(cur) ? " \u2713" : "");
            for (int i = 0; i < langs.size(); i++) {
                String c = langs.get(i);
                b.append('\n').append(I18n.RAW).append(i + 2).append(". ").append(I18n.name(c)).append(" (").append(c).append(")").append(c.equals(cur) ? " \u2713" : "");
            }
            reply.say(b.toString());
            return;
        }
        String code = null;
        try {
            int n = Integer.parseInt(a);
            if (n == 1) code = "en";
            else if (n >= 2 && n - 2 < langs.size()) code = langs.get(n - 2);
        } catch (NumberFormatException e) {
            if (a.equalsIgnoreCase("en") || a.equalsIgnoreCase("english")) code = "en";
            else code = I18n.find(a);
        }
        if (code == null) {
            reply.say("\u274C There's no language " + a + ". Type cl to see the list.");
            return;
        }
        cfg.language = "en".equals(code) ? "en" : code;
        pf.saveLanguage(cfg.language);
        pf.log("Bot language set: " + I18n.name(code) + " (" + code + ")");
        reply.say("\u2705 Language: " + I18n.name(code) + ".");
    }

    private static final int[] RS_SECONDS = {10, 15, 20, 25, 30, 60};
    private static final String[] RS_LABELS = {"10 seconds", "15 seconds", "20 seconds", "25 seconds", "30 seconds", "1 minute"};

    /** Python _handle_rs_confirm: step 1 the delay, step 2 the reason, then the countdown. */
    private void rsAnswer(int uid, String text, Replier reply) {
        Object[] st = rsState.get(uid);
        text = text.trim();
        if ("choose_delay".equals(st[0])) {
            if (text.equals("0")) { rsState.remove(uid); reply.say("\u274C Restart cancelled."); return; }
            int i = -1;
            if (text.length() == 1 && text.charAt(0) >= '1' && text.charAt(0) <= '6') i = text.charAt(0) - '1';
            if (i < 0) { reply.say("Please reply with a number from 1 to 6, or 0 to cancel."); return; }
            st[0] = "ask_reason";
            st[1] = RS_SECONDS[i];
            st[2] = RS_LABELS[i];
            reply.say("Got it \u2014 restarting in " + RS_LABELS[i] + ". "
                    + "What's the reason for this restart? (e.g. stabilization, stability)\n"
                    + "Reply 0 to cancel.");
            return;
        }
        if (text.equals("0")) { rsState.remove(uid); reply.say("\u274C Restart cancelled."); return; }
        if (text.isEmpty()) { reply.say("Please type a reason for the restart, or 0 to cancel."); return; }
        int secs = (Integer) st[1];
        String label = (String) st[2];
        rsState.remove(uid);
        reply.say("Restart scheduled in " + label + ". Reason: " + text);
        pf.log("Restart scheduled in " + label + ". Reason: " + text);
        int seq = ++rsSeq;
        rsBroadcastFailed = false;
        rsCountdown(seq, secs, text);
    }

    static String countdownLabel(int seconds) {
        if (seconds >= 60) {
            int m = seconds / 60;
            return m + " minute" + (m != 1 ? "s" : "");
        }
        return seconds + " second" + (seconds != 1 ? "s" : "");
    }

    /** Python _do_rs_restart: a broadcast every 10 seconds, then the restart. */
    private void rsCountdown(int seq, int remaining, String reason) {
        if (seq != rsSeq || !running) return;
        if (remaining <= 0) { rsRestart(reason); return; }
        broadcast("The bot will restart in " + countdownLabel(remaining) + ". Reason: " + reason);
        int step = remaining > 10 ? 10 : remaining;
        after(step * 1000L, () -> rsCountdown(seq, remaining - step, reason));
    }

    private void broadcast(String text) {
        if (!inChannel) {
            if (!rsBroadcastFailed) {
                rsBroadcastFailed = true;
                pf.log("Restart broadcast failed (will keep retrying each interval, but only logging this once): not connected");
            }
            return;
        }
        text = tr(text);
        TextMessage msg = new TextMessage();
        msg.nMsgType = TextMsgType.MSGTYPE_BROADCAST;
        msg.nToUserID = 0;
        msg.nChannelID = 0;
        msg.szMessage = bmp(text.length() > 480 ? text.substring(0, 480) : text);
        msg.bMore = false;
        int id = tt.doTextMessage(msg);
        if (id > 0) {
            if (rsBroadcastCmds.size() > 50) rsBroadcastCmds.clear();
            rsBroadcastCmds.add(id);
        }
        else if (!rsBroadcastFailed) {
            rsBroadcastFailed = true;
            pf.log("Restart broadcast failed (will keep retrying each interval, but only logging this once): could not send");
        }
    }

    /** Python: disconnect, wait 5 seconds, connect again. Only this server's connection restarts;
     *  the app, the other servers and the queue stay. 0.14: Python stops the music here; on Android
     *  the song only pauses, the same way it does when the connection drops (0.10), and goes on from
     *  where it stopped once the bot is back in its channel. A song that is still loading keeps
     *  loading, and a crossfade that was under way finishes after the restart. */
    private void rsRestart(String reason) {
        pf.log("Restart: the chosen delay is over (reason: " + reason + "). Restarting now...");
        if (current != null) pf.log("Restart: pausing " + current.title + " until the bot is back in the channel");
        pf.log("Restart: Disconnecting from server...");
        connecting = false;
        inChannel = false;
        loginCmd = joinCmd = -1;
        joinDeadline = 0;
        followJoinCmd = -1;
        followPendingCid = 0;
        if (autoFollow) afConnectionDown();
        failUploads("Restarting.");
        player.dropQueued(); // 0.14: empty TeamTalk's queue; what nobody heard is sent again on the way back
        try { tt.doLogout(); } catch (Throwable ignored) { }
        tt.disconnect();
        pf.onState("Restarting...");
        pf.log("Restart: Waiting 5 seconds...");
        rsRestarting = true;
        reconnectAt = 0;
        after(5000, () -> {
            rsRestarting = false;
            if (!running) return;
            pf.log("Restart: Reconnecting to " + cfg.host + "...");
            reconnectDelay = 5000;
            connect();
        });
    }

    // ------------------------------------------------------------------ rf (radio)

    /** rf <station>: Python play_radio. Searches Radio Browser (FM and Philippine stations
     *  first), checks the streams and plays the first one that sends audio. */
    private void playRadio(String query, Replier reply) {
        holdOnStart = false;
        final int seq = ++loadSeq;
        if (loadStartedAt == 0) loadStartedAt = System.currentTimeMillis();
        autoWaiting = false;
        loading = Track.request("radio " + query, "");
        loadingReply = null;
        pf.log("Searching radio: " + query + " (FM)");
        lookups.submit(() -> {
            Radio.Listing list = null;
            Object[] pick = null;
            String msg = null;
            try {
                List<Object> stations = Radio.search(query, "FM");
                if (stations.isEmpty()) msg = "No results found \u2014 no radio station for: " + query;
                else {
                    list = Radio.listing(query, stations);
                    if (list.stations.isEmpty()) msg = "No results found \u2014 no radio station for: " + query;
                    else {
                        pick = Radio.firstWorking(pf, list, Radio.range(0, list.stations.size()), 10);
                        if (pick == null) msg = "No results found \u2014 no working stream for: " + query
                                + ". The stations found are offline right now.";
                    }
                }
            } catch (Throwable e) {
                pf.log("Radio Search Error: " + e);
                msg = "Radio Error: " + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final Radio.Listing l = list;
            final Object[] pk = pick;
            final String m = msg;
            post(() -> {
                if (seq != loadSeq) return; // a newer p, n, s or rf came in meanwhile
                if (m != null) {
                    pf.log(m);
                    loading = null;
                    loadStartedAt = 0;
                    reply.say(m);
                    return;
                }
                int idx = (Integer) pk[0];
                radioList = l;
                radioFails = 0;
                Radio.Station st = l.stations.get(idx);
                startRadio(l, idx, (Radio.Check) pk[1], reply,
                        "Now Playing Radio: " + st.name + " (Result " + (idx + 1) + "/" + l.stations.size() + ")");
            });
        });
    }

    /** Python _start_radio: the queue is cleared and the station plays (live, no end). */
    private void startRadio(Radio.Listing l, int idx, Radio.Check chk, Replier reply, String announce) {
        Radio.Station st = l.stations.get(idx);
        l.index = idx;
        Track t = new Track();
        t.radio = true;
        t.live = true;
        t.title = st.name;
        t.station = st.name;
        t.query = l.query;
        t.webpageUrl = st.url;
        t.streamUrl = chk.url;
        t.userAgent = chk.ua;
        t.announce = announce;
        if (!queue.isEmpty()) pf.log("Radio: queue cleared (" + queue.size() + " songs), like the Python bot");
        pmClear();
        autoNext = null;
        autoWaiting = false;
        loadSeq++;
        loading = t;
        loadingReply = reply;
        if (loadStartedAt == 0) loadStartedAt = System.currentTimeMillis();
        pf.log("Radio: starting " + st.name + " (" + chk.kind + ", " + chk.url + ")");
        startFound(t); // 1.5: blends in over what's playing
    }

    /** n while a station plays: Python _radio_step, the next station in the list that plays. */
    private void radioStep(int step, Replier reply) {
        final Radio.Listing l = radioList;
        final int n = l.stations.size();
        if (n == 0) { reply.say("No results found."); return; }
        final int seq = ++loadSeq;
        final List<Integer> order = new ArrayList<>();
        for (int k = 1; k < n; k++) order.add(((l.index + step * k) % n + n) % n);
        if (order.isEmpty()) order.add(l.index);
        pf.log("Radio: looking for the next station that plays");
        lookups.submit(() -> {
            Object[] pick = Radio.firstWorking(pf, l, order, 10);
            post(() -> {
                if (seq != loadSeq || radioList != l) return;
                if (pick == null) {
                    reply.say("No results found \u2014 none of the other stations in this list is playing right now.");
                    return;
                }
                int idx = (Integer) pick[0];
                startRadio(l, idx, (Radio.Check) pick[1], reply, "Now Playing: " + l.stations.get(idx).name);
            });
        });
    }

    private void onRadioEnded(Player.Session s, String error) {
        Radio.Listing l = radioList;
        if (!s.hasStarted()) {
            Replier r = loadingReply;
            pf.log("Could not play radio " + s.track.title + ": " + error);
            player.stop();
            current = null;
            loading = null;
            loadingReply = null;
            // It passed the check but gave no audio: try the next station in the list (at most 3).
            if (l != null && l.stations.size() > 1 && ++radioFails < 3) {
                pf.log("Radio: trying the next station");
                loadStartedAt = System.currentTimeMillis();
                radioStep(1, r != null ? r : x -> { });
                return;
            }
            radioFails = 0;
            loadStartedAt = 0;
            if (r != null) r.say("\u274C Could not play " + s.track.title + (error == null || error.isEmpty() ? "" : ": " + error));
            refreshStatus();
            return;
        }
        // The station stopped for good (Player already reconnected it 10 times). Like Python: stop.
        pf.log("Radio stopped: " + s.track.station + (error != null ? " (" + error + ")" : ""));
        player.finished(s);
        current = null;
        loadStartedAt = 0;
        Track nx = upNext();
        if (nx != null) playItem(nx, null, false);
        else refreshStatus();
    }

    @Override public void icyTitle(Player.Session s, String title) { post(() -> onIcyTitle(s, title)); }

    /** The station's song title: shown as "song | station" in st and the status, like Python. */
    private void onIcyTitle(Player.Session s, String title) {
        if (player.current() != s) return;
        Track t = s.track;
        String full = title.trim() + " | " + t.station;
        if (full.equals(t.title)) return;
        t.title = full;
        pf.log("Radio now: " + full);
        if (current == t) refreshStatus();
    }

    // ------------------------------------------------------------------ dl (upload as MP3)

    private final Set<File> pendingMp3 = new java.util.HashSet<>();

    /** dl: Python download_current. The song playing becomes a 128 kbps MP3 that is uploaded
     *  to the bot's channel, and removed from the channel again after 5 minutes. */
    private void downloadCurrent(Replier reply) {
        final Track t = current;
        if (t == null) { reply.say("Nothing is playing to download."); return; }
        if (t.radio || t.live) { reply.say("Can't download a live stream or radio station."); return; }
        int chan = tt.getMyChannelID();
        if (chan > 0 && channelFile(chan, mp3Name(t.title)) != null) {
            reply.say("Already in this channel's files: " + mp3Name(t.title));
            return;
        }
        reply.say("\u2B07 Downloading audio...");
        final String title = t.title, page = t.webpageUrl, uploader = t.uploader;
        final Track known = t.isFresh() ? t : null;
        pf.log("dl: making an MP3 of " + title);
        downloads.submit(() -> {
            File out = null;
            String err = null;
            try {
                out = makeMp3(known, page, title, uploader);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final File f = out;
            final String e2 = err;
            synchronized (pendingMp3) {
                if (!running) {
                    if (f != null) deleteDownload(f);
                    return;
                }
                if (f != null) pendingMp3.add(f);
                post(() -> {
                    if (f == null) {
                        pf.log("dl failed: " + e2);
                        reply.say("Error downloading MP3: " + e2);
                    } else {
                        synchronized (pendingMp3) { pendingMp3.remove(f); }
                        if (!running) { deleteDownload(f); return; }
                        try { upload(f, reply); }
                        catch (RuntimeException e) { deleteDownload(f); throw e; }
                    }
                });
            }
        });
    }

    /** The upload's file name, as Python makes it: letters, digits, spaces, - and _. */
    static String mp3Name(String title) {
        StringBuilder b = new StringBuilder();
        for (char c : title.toCharArray()) if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_') b.append(c);
        String n = b.toString().trim().replaceAll("\\s+", " ");
        if (n.length() > 120) n = n.substring(0, 120).trim();
        if (n.isEmpty()) n = "song";
        return n + ".mp3";
    }

    private File makeMp3(Track known, String page, String title, String uploader) throws Exception {
        File dir = File.createTempFile("parekoy-dl-", ".tmp", pf.workDir());
        if (!dir.delete() || !dir.mkdir()) throw new java.io.IOException("Can't make a download folder");
        String name = mp3Name(title);
        File out = new File(dir, name);
        boolean ready = false;
        try {
            Track src = known;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (src == null) src = YouTube.resolve(pf, page);
                long t0 = System.currentTimeMillis();
                String err = ffmpegMp3(src, title, uploader, out);
                if (err == null && out.length() > 0) {
                    ready = true;
                    pf.log("dl: " + name + " made in " + (System.currentTimeMillis() - t0) + " ms, " + out.length() / 1024 + " KB");
                    return out;
                }
                out.delete();
                pf.log("dl: ffmpeg failed" + (attempt == 0 ? ", trying a fresh link" : "") + ": " + err);
                if (attempt == 1) throw new Exception(err == null ? "no audio" : err);
                src = null;
            }
            throw new Exception("no audio");
        } finally {
            if (!ready) deleteDownload(out);
        }
    }

    private void deleteDownload(File file) {
        file.delete();
        File parent = file.getParentFile();
        if (parent != null && parent.getName().startsWith("parekoy-dl-") && pf.workDir().equals(parent.getParentFile())) parent.delete();
    }

    /** ffmpeg: the song's link to a 128 kbps MP3 (like yt-dlp -x --audio-format mp3 --audio-quality 128K). */
    private String ffmpegMp3(Track src, String title, String uploader, File tmp) throws Exception {
        List<String> a = new ArrayList<>();
        Player.addEndMarker(a);   // 1.9: a crash while ffmpeg closes doesn't fail a finished download
        a.add("-hide_banner"); a.add("-loglevel"); a.add("error"); a.add("-nostdin"); a.add("-y");
        if (src.streamUrl.startsWith("http")) {
            a.add("-user_agent"); a.add(src.userAgent.isEmpty() ? Player.BROWSER_UA : src.userAgent);
            if (!src.headers.isEmpty()) { a.add("-headers"); a.add(src.headers); }
            a.add("-reconnect"); a.add("1");
            a.add("-reconnect_delay_max"); a.add("5");
        }
        a.add("-i"); a.add(src.streamUrl);
        a.add("-vn"); a.add("-map"); a.add("0:a:0");
        a.add("-c:a"); a.add("libmp3lame"); a.add("-b:a"); a.add("128k");
        a.add("-id3v2_version"); a.add("3");
        a.add("-metadata"); a.add("title=" + title);
        if (uploader != null && !uploader.isEmpty()) { a.add("-metadata"); a.add("artist=" + uploader.replaceAll(" - Topic$", "")); }
        a.add("-f"); a.add("mp3");
        a.add(tmp.getAbsolutePath());
        Platform.Result result = ProcessCapture.read(pf.startFfmpeg(a), 600_000L, 0, 256 * 1024);
        if (result.exitCode == 0) return null;
        List<String> tail = java.util.Arrays.asList(result.err.replace("\r", "").split("\n"));
        if (tail.contains("progress=end") && Player.crashExit(result.exitCode) && tmp.length() > 0) {
            pf.log("dl: ffmpeg crashed while closing (code " + result.exitCode + ") after writing the whole file; kept it");
            Player.closingCrashes.incrementAndGet();
            return null;
        }
        List<String> errors = new ArrayList<>();
        for (String line : tail) if (!Player.isProgressLine(line)) errors.add(line);
        String error = Player.pickError(errors);
        return error.isEmpty() ? "ffmpeg ended with code " + result.exitCode : error;
    }

    private void upload(File f, Replier reply) { upload(f, reply, "mp3", null, null); }

    /** Uploads f (a temporary copy, deleted afterwards) to the bot's channel. kind: "mp3" for dl,
     *  "playlist" for glp, "zip" for dlp (onDone / onFail give its replies). */
    private void upload(File f, Replier reply, String kind, Runnable onDone, Runnable onFail) {
        int chan = tt.getMyChannelID();
        String name = f.getName();
        if ((tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) == 0 || chan <= 0) {
            deleteDownload(f);
            if ("wattpad".equals(kind)) { reply.say("Error: Cannot identify channel to upload to."); return; }
            uploadRefused(kind, reply, "Not connected.", onFail);
            return;
        }
        RemoteFile there = channelFile(chan, name);
        if (there != null) {
            deleteDownload(f);
            if ("mp3".equals(kind)) reply.say("Already in this channel's files: " + name);
            else if ("wattpad".equals(kind)) reply.say("Done! '" + name + "' is already in this channel's files.");
            else if ("lyrics".equals(kind)) {
                // Python sends it anyway and says Done; its clean-up removes the file after 3 minutes.
                if (onDone != null) onDone.run();
                final int lchan = chan;
                after(WP_KEEP_MS, () -> removeChannelFile(lchan, name));
            }
            else uploadRefused(kind, reply, name + " is already in this channel's files.", onFail);
            return;
        }
        pf.log("Uploading to channel " + tt.getChannelPath(chan) + ": " + name);
        int cmd = tt.doSendFile(chan, f.getAbsolutePath());
        if (cmd <= 0) {
            deleteDownload(f);
            uploadRefused(kind, reply, "The server did not accept the upload request.", onFail);
            return;
        }
        Upload up = new Upload();
        up.path = f.getAbsolutePath();
        up.name = name;
        up.chan = chan;
        up.cmd = cmd;
        up.reply = reply;
        up.kind = kind;
        up.onDone = onDone;
        up.onFail = onFail;
        uploads.put(up.path, up);
        if ("wattpad".equals(kind)) {
            // Python says this as soon as the server takes the upload request.
            pf.log("doSendFile success, CMD ID: " + cmd);
            reply.say("Done! Uploading '" + name + "'.");
        } else if ("lyrics".equals(kind)) {
            pf.log("doSendFile success, CMD ID: " + cmd);
            if (onDone != null) onDone.run(); // Python says Done as soon as doSendFile is accepted
        }
        // A transfer that never reports back counts as failed after 15 minutes.
        after(15 * 60_000L, () -> {
            if (uploads.get(up.path) == up) uploadFailed(up, "The file transfer did not complete.");
        });
    }

    private void onFileTransfer(FileTransfer ft) {
        if (ft.bInbound || ft.szLocalFilePath == null) return;
        Upload up = uploads.get(ft.szLocalFilePath);
        if (up == null) return;
        if (ft.nStatus == FileTransferStatus.FILETRANSFER_FINISHED) {
            uploads.remove(up.path);
            deleteDownload(new File(up.path));
            pf.log("Upload result: done \u2014 " + up.name + " (" + ft.nFileSize / 1024 + " KB)");
            if ("playlist".equals(up.kind)) {
                String pn = up.name.endsWith(".json") ? up.name.substring(0, up.name.length() - 5) : up.name;
                up.reply.say("\u2705 Playlist shared.");
                return;
            }
            if ("zip".equals(up.kind)) {
                if (up.onDone != null) up.onDone.run();
                return;
            }
            if ("wattpad".equals(up.kind) || "lyrics".equals(up.kind)) {
                // Python: removed from the channel's files after 3 minutes, without a message.
                final int wchan = up.chan;
                final String wname = up.name;
                after(WP_KEEP_MS, () -> removeChannelFile(wchan, wname));
                return;
            }
            if ("file".equals(up.kind)) {
                up.reply.say(String.format(Locale.ROOT, "Uploaded: %s (%.1f MB)", up.name, ft.nFileSize / 1024.0 / 1024.0));
                return;
            }
            up.reply.say("Uploaded: " + up.name + " (128kbps MP3)");
            final int chan = up.chan;
            final String name = up.name;
            after(DL_KEEP_MS, () -> removeChannelFile(chan, name));
        } else if (ft.nStatus == FileTransferStatus.FILETRANSFER_ERROR
                || ft.nStatus == FileTransferStatus.FILETRANSFER_CLOSED) {
            uploadFailed(up, "The file transfer failed or was rejected by the server.");
        }
    }

    private void onUploadCmdError(int cmd, int errNo, String text) {
        for (Upload up : new ArrayList<>(uploads.values())) {
            if (up.cmd == cmd) { uploadFailed(up, "Server rejected it (Code " + errNo + "): " + text); return; }
        }
    }

    private void uploadFailed(Upload up, String why) {
        uploads.remove(up.path);
        deleteDownload(new File(up.path));
        pf.log("Upload result: failed \u2014 " + why);
        uploadRefused(up.kind, up.reply, why, up.onFail);
    }

    private void uploadRefused(String kind, Replier reply, String why, Runnable onFail) {
        if ("playlist".equals(kind)) reply.say("Error sharing playlist: " + why);
        else if ("wattpad".equals(kind) || "lyrics".equals(kind)) {
            pf.log(("lyrics".equals(kind) ? "Lyrics" : "Wattpad") + " upload failed: " + why);
            reply.say("Error: Upload failed. Check bot permissions.");
        } else if ("zip".equals(kind)) {
            reply.say("\u274C Upload failed: " + why);
            if (onFail != null) onFail.run();
        } else reply.say("\u274C Upload failed: " + why);
    }

    private void failUploads(String why) {
        if (uploads.isEmpty()) return;
        for (Upload up : new ArrayList<>(uploads.values())) uploadFailed(up, why);
    }

    private RemoteFile channelFile(int chan, String name) {
        try {
            IntPtr n = new IntPtr();
            if (!tt.getChannelFiles(chan, null, n) || n.value <= 0) return null;
            RemoteFile[] files = new RemoteFile[n.value];
            for (int i = 0; i < files.length; i++) files[i] = new RemoteFile();
            if (!tt.getChannelFiles(chan, files, n)) return null;
            for (int i = 0; i < Math.min(n.value, files.length); i++)
                if (files[i] != null && name.equals(files[i].szFileName)) return files[i];
        } catch (Throwable e) {
            pf.log("Could not read the channel's files: " + e);
        }
        return null;
    }

    // ------------------------------------------------------------------ fw (follow)

    /** fw: Python's follow. "fw" follows whoever sent it, "fw <name>" someone else,
     *  "fw off" stops; fw again for the same person stops too. */
    private void follow(int uid, String nick, String arg, Replier reply) {
        String a = arg.trim();
        String al = a.toLowerCase(Locale.ROOT);
        if (al.equals("off") || al.equals("stop") || al.equals("unfollow") || al.equals("cancel")) {
            if (followUid == 0) { reply.say("I'm not following anyone right now."); return; }
            String old = followName;
            stopFollowing();
            pf.log("Follow: stopped following " + old);
            reply.say("Stopped following " + old + ".");
            return;
        }
        int target;
        String name;
        if (a.isEmpty()) {
            target = uid;
            name = nick;
        } else {
            Object[] found = findUser(a);
            if (found[0] == null) {
                @SuppressWarnings("unchecked") List<String> many = (List<String>) found[1];
                if (!many.isEmpty()) reply.say("Multiple users match '" + a + "': " + joinNames(many) + ". Please be more specific.");
                else reply.say("Could not find an online user named '" + a + "'.");
                return;
            }
            target = (Integer) found[0];
            name = (String) found[1];
        }
        if (followUid == target) {
            stopFollowing();
            pf.log("Follow: stopped following " + name);
            reply.say("Stopped following " + name + ".");
            return;
        }
        stopFollowing();
        followUid = target;
        followName = name;
        followRequester = uid;
        pf.log("Follow: now following " + name + " (requested by " + nick + ")");
        reply.say("Now following " + name + ". I'll join whatever channel they move to. Send 'fw off' to stop.");
        // Join their channel right away, not at their next move.
        User u = new User();
        if (tt.getUser(target, u)) followCheck(u.nChannelID);
        nextFollowTick = System.currentTimeMillis() + 1000;
    }

    private void stopFollowing() {
        boolean wasFollowing = followUid != 0;
        followUid = 0;
        followRequester = 0;
        followName = "";
        followPendingCid = followFailedCid = 0;
        followJoinCmd = -1;
        followMissingSince = 0;
        if (wasFollowing && autoFollow && tt != null && inChannel) {
            // Python pins every channel fw takes the bot to, so when following ends the bot stays
            // with the people there, and auto follow takes over once they have all gone.
            int ch = tt.getMyChannelID();
            if (ch > 0) {
                afLastKnown = ch;
                afPin(ch, System.currentTimeMillis());
                pf.log("Auto-follow: following ended; staying in " + chanName(ch) + " while people are there");
            }
        }
    }

    /** Once a second while following (Python's safety net): catches a move whose event was
     *  missed, and moves back if someone moved the bot away. */
    private void followTick() {
        if ((tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) == 0) { followMissingSince = 0; return; }
        User u = new User();
        if (!tt.getUser(followUid, u)) {
            // Not on the server (they left while we were reconnecting): give up after 15 s.
            long now = System.currentTimeMillis();
            if (followMissingSince == 0) followMissingSince = now;
            else if (now - followMissingSince > 15000) {
                pf.log("Follow: " + followName + " is no longer on the server; stopped following");
                stopFollowing();
            }
            return;
        }
        followMissingSince = 0;
        followCheck(u.nChannelID);
    }

    /**
     * Joins the followed user's channel when the bot isn't in it. Only the followed user's
     * own channel decides; one join at a time per channel, and a channel that refused
     * the bot isn't tried again until they move on (no back and forth).
     */
    private void followCheck(int cid) {
        if (followUid == 0 || cid <= 0) return;
        if (jail.jailChannelId() != 0 && cid == jail.jailChannelId()) return;   // 0.15: Python never follows into the jail
        if ((tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) == 0) return;
        int mine = tt.getMyChannelID();
        if (cid == mine) {
            followPendingCid = 0;
            followFailedCid = 0;
            return;
        }
        long now = System.currentTimeMillis();
        if (cid == followPendingCid && now - followPendingAt < FOLLOW_JOIN_WAIT_MS) return; // already on the way
        if (cid == followFailedCid) return;
        Channel c = new Channel();
        boolean known = tt.getChannel(cid, c);
        String path = tt.getChannelPath(cid);
        int cmd;
        if (known && c.bPassword && canMoveUsers()) {
            cmd = tt.doMoveUser(tt.getMyUserID(), cid);
            pf.log("Follow: moving myself into " + path + " (password channel) after " + followName);
        } else {
            cmd = tt.doJoinChannelByID(cid, known && c.bPassword ? cfg.channelPassword : "");
            pf.log("Follow: joining " + path + " after " + followName);
        }
        followPendingCid = cid;
        followPendingAt = now;
        followJoinCmd = cmd;
        if (cmd <= 0) onFollowJoinFailed("the command could not be sent");
    }

    private void onFollowJoinFailed(String why) {
        int cid = followPendingCid;
        followFailedCid = cid;
        followPendingCid = 0;
        followJoinCmd = -1;
        String path = cid > 0 ? tt.getChannelPath(cid) : "their channel";
        pf.log("Follow: could not join " + path + ": " + why);
        if (followRequester != 0)
            sendPrivate(followRequester, "I couldn't follow " + followName + " into " + path + ": " + why);
    }

    private static String joinNames(List<String> names) {
        StringBuilder b = new StringBuilder();
        for (String n : names) { if (b.length() > 0) b.append(", "); b.append(n); }
        return b.toString();
    }

    private boolean canMoveUsers() {
        try {
            UserAccount ua = new UserAccount();
            if (!tt.getMyUserAccount(ua)) return false;
            return (ua.uUserType & UserType.USERTYPE_ADMIN) != 0 || (ua.uUserRights & UserRight.USERRIGHT_MOVE_USERS) != 0;
        } catch (Throwable e) {
            return false;
        }
    }

    private void cmdAdultVideo(AdultVideo.Site site, String arg, String nick, Replier reply) {
        String link = AdultVideo.link(site, arg);
        if (link != null) {
            adultList = null;
            adultSite = site;
            Track req = Track.request(link, nick);
            req.source = site.label;
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        if (isLink(arg) && AdultVideo.siteFor(arg) == null) { reply.say("That link isn't from " + site.label + "."); return; }
        adultSite = site;
        pf.log(site.label + " search: " + arg);
        reply.say("\uD83D\uDD0E Searching " + site.label + "...");
        lookups.submit(() -> {
            List<AdultVideo.Result> res = null;
            String err = null;
            long t0 = System.currentTimeMillis();
            try { res = AdultVideo.search(pf, site, arg); }
            catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final List<AdultVideo.Result> found = res;
            final String error = err;
            final long ms = System.currentTimeMillis() - t0;
            post(() -> {
                if (error != null) { reply.say(site.label + " Error: " + error); return; }
                if (found == null || found.isEmpty()) { reply.say("No results found on " + site.label + "."); return; }
                pf.log(site.label + ": " + found.size() + " results in " + ms + " ms");
                adultSite = site;
                adultList = found;
                adultIndex = 0;
                playAdultVideo(nick, reply);
            });
        });
    }

    private void playAdultVideo(String nick, Replier reply) {
        AdultVideo.Result a = adultList.get(adultIndex);
        Track req = Track.request(a.url, nick);
        req.title = a.title;
        req.keepTitle = true;
        req.source = adultSite.label;
        String more = adultList.size() > 1 ? " (" + (adultIndex + 1) + "/" + adultList.size() + ", nn/bb for others)" : "";
        req.announce = "Now Playing: " + a.title + " [" + adultSite.label + "]" + more;
        lastSearch = "adult";
        reply.say(req.announce);
        req.npSaid = true;
        req.npId = null;
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    private void adultStep(int step, String nick, Replier reply) {
        int n = adultList.size();
        adultIndex = (((adultIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next result." : "\u23EE Previous result.");
        playAdultVideo(nick, reply);
    }

    // ------------------------------------------------------------------ sc, dm (2.12: SoundCloud, Dailymotion)

    /** sc <words> and dm <words>: search SoundCloud or Dailymotion and play the first result;
     *  nn and bb move through the rest, like il and ap. A link from the same site plays at once. */
    private void cmdStreamSite(StreamSites.Site site, String arg, String nick, Replier reply) {
        String link = StreamSites.link(site, arg);
        if (link != null) {
            if (site == StreamSites.Site.SOUNDCLOUD) scList = null; else dmList = null;
            Track req = Track.request(link, nick);
            req.source = site.label;
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        if (isLink(arg)) { reply.say("That isn't a " + site.label + " link. Use u <link> for other sites."); return; }
        if (arg.trim().isEmpty()) { reply.say("Usage: " + site.key + " <words>"); return; }
        pf.log(site.label + " search: " + arg);
        reply.say("\uD83D\uDD0E Searching " + site.label + "...");
        lookups.submit(() -> {
            List<YouTube.MixEntry> res = null;
            String err = null;
            try {
                res = YouTube.searchTarget(pf, StreamSites.searchTarget(site, arg), 10);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final List<YouTube.MixEntry> r = res;
            final String e2 = err;
            post(() -> {
                if (e2 != null) { pf.log(site.label + " search failed: " + e2); reply.say(site.label + " Error: " + e2); return; }
                if (r == null || r.isEmpty()) { reply.say("No results found on " + site.label); return; }
                pf.log(site.label + ": " + r.size() + " results");
                if (site == StreamSites.Site.SOUNDCLOUD) { scList = r; scIndex = 0; } else { dmList = r; dmIndex = 0; }
                playStreamSite(site, nick, reply);
            });
        });
    }

    private void playStreamSite(StreamSites.Site site, String nick, Replier reply) {
        boolean sc = site == StreamSites.Site.SOUNDCLOUD;
        List<YouTube.MixEntry> list = sc ? scList : dmList;
        YouTube.MixEntry e = list.get(sc ? scIndex : dmIndex);
        // SoundCloud's id is a number, not a page: the entry's own URL is what plays it.
        String url = e.url != null ? e.url
                : sc ? e.id : "https://www.dailymotion.com/video/" + e.id;
        Track req = Track.request(url, nick);
        req.title = e.title;
        req.source = site.label;
        req.announce = "Now Playing: " + e.title;
        lastSearch = site.key;
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    private void streamStep(StreamSites.Site site, int step, String nick, Replier reply) {
        boolean sc = site == StreamSites.Site.SOUNDCLOUD;
        int n = (sc ? scList : dmList).size();
        if (sc) scIndex = (((scIndex + step) % n) + n) % n;
        else dmIndex = (((dmIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next song." : "\u23EE Previous song.");
        playStreamSite(site, nick, reply);
    }

    // ------------------------------------------------------------------ il (Bilibili.tv)

    /** Python il: search Bilibili.tv (up to 10 results) and play the first; n plays the next one.
     *  A pasted Bilibili link plays that video. */
    private void cmdBili(String arg, String nick, Replier reply) {
        String link = Bilibili.link(arg);
        if (link != null) {
            biliList = null;
            Track req = Track.request(link, nick);
            req.bili = true;
            req.source = "Bilibili.tv";
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        pf.log("Bilibili.tv search: " + arg);
        lookups.submit(() -> {
            List<Bilibili.Result> res = null;
            String err = null;
            try {
                res = Bilibili.search(arg);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final List<Bilibili.Result> r = res;
            final String e2 = err;
            post(() -> {
                if (e2 != null) { reply.say("Bilibili.tv Error: " + e2); return; }
                if (r == null || r.isEmpty()) { reply.say("No results found on Bilibili.tv"); return; }
                pf.log("Bilibili.tv: " + r.size() + " results");
                biliList = r;
                biliIndex = 0;
                playBili(nick, reply);
            });
        });
    }

    private void playBili(String nick, Replier reply) {
        Bilibili.Result b = biliList.get(biliIndex);
        Track req = Track.request(b.url, nick);
        req.title = b.title;
        req.bili = true;
        req.source = "Bilibili.tv";
        req.announce = "Now Playing: " + b.title;
        lastSearch = "bili";
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    private void biliStep(int step, int uid, String nick, Replier reply) {
        int n = biliList.size();
        biliIndex = (((biliIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next song." : "\u23EE Previous song.");
        playBili(nick, reply);
    }

    // ------------------------------------------------------------------ ap (1.3, Aparat + Aparat Music)

    /** ap <words>: searches Aparat videos and plays the first; apm <words> does the same with
     *  Aparat Music songs (1.7; before, ap mixed both with the songs first). nn and bb move through
     *  the rest, like il. ap or apm with a link plays an Aparat or Aparat Music link. */
    private void cmdAparat(String arg, String nick, Replier reply, boolean music) {
        String link = Aparat.link(arg);
        if (link != null) {
            apList = null;
            Track req = Track.request(link, nick);
            req.source = Aparat.sourceOf(link);
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        if (isLink(arg)) { reply.say("That isn't an Aparat link. Use u <link> for other sites."); return; }
        final String site = music ? "Aparat Music" : "Aparat";
        pf.log(site + " search: " + arg);
        reply.say("\uD83D\uDD0E Searching " + site + "...");
        lookups.submit(() -> {
            List<Aparat.Result> res = null;
            String err = null;
            StringBuilder note = new StringBuilder();
            long t0 = System.currentTimeMillis();
            try {
                res = music ? Aparat.searchMusicOnly(arg) : Aparat.searchVideosOnly(arg);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final long ms = System.currentTimeMillis() - t0;
            final List<Aparat.Result> r = res;
            final String e2 = err;
            post(() -> {
                if (e2 != null) { pf.log(site + " search failed: " + e2); reply.say(site + " Error: " + e2); return; }
                if (note.length() > 0) pf.log(site + " search: " + note);
                if (r == null || r.isEmpty()) {
                    reply.say("No results found on " + site + (music ? ". For Aparat videos use ap." : ". For Aparat Music songs use apm."));
                    return;
                }
                pf.log(site + ": " + r.size() + " results in " + ms + " ms");
                apList = r;
                apIndex = 0;
                playAparat(nick, reply);
            });
        });
    }

    private void playAparat(String nick, Replier reply) {
        Aparat.Result a = apList.get(apIndex);
        Track req = Track.request(a.url, nick);
        String title = a.music && !a.uploader.isEmpty() && !a.title.contains(a.uploader) ? a.uploader + " - " + a.title : a.title;
        req.title = title;
        req.keepTitle = true;
        req.source = a.music ? "Aparat Music" : "Aparat";
        String more = apList.size() > 1 ? " (" + (apIndex + 1) + "/" + apList.size() + ", nn/bb for others)" : "";
        req.announce = "Now Playing: " + title + (a.music ? " [Aparat Music]" : " [Aparat video]") + more;
        lastSearch = "ap";
        // said now, from the search (like p), while the file is still being opened
        reply.say(req.announce);
        req.npSaid = true;
        req.npId = null;
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    private void apStep(int step, String nick, Replier reply) {
        int n = apList.size();
        apIndex = (((apIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next result." : "\u23EE Previous result.");
        playAparat(nick, reply);
    }

    // ------------------------------------------------------------------ fl (1.9, Filo)

    /** fl <words>: searches Filo (ifilo.net) and plays the sound of the first video; nn and bb move
     *  through the rest. fl with a link, or a Filo link in p, q, pn or u, plays that video. */
    private void cmdFilo(String arg, String nick, Replier reply) {
        String link = Filo.link(arg);
        if (link != null) {
            flList = null;
            Track req = Track.request(link, nick);
            req.source = "Filo";
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        if (isLink(arg)) { reply.say("That isn't a Filo link. Use u <link> for other sites."); return; }
        pf.log("Filo search: " + arg);
        reply.say("\uD83D\uDD0E Searching Filo...");
        lookups.submit(() -> {
            List<Filo.Result> res = null;
            String err = null;
            long t0 = System.currentTimeMillis();
            try {
                res = Filo.search(arg);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final long ms = System.currentTimeMillis() - t0;
            final List<Filo.Result> r = res;
            final String e2 = err;
            post(() -> {
                if (e2 != null) { pf.log("Filo search failed: " + e2); reply.say("Filo Error: " + e2); return; }
                if (r == null || r.isEmpty()) { reply.say("No results found on Filo."); return; }
                pf.log("Filo: " + r.size() + " results in " + ms + " ms");
                flList = r;
                flIndex = 0;
                playFilo(nick, reply);
            });
        });
    }

    private void playFilo(String nick, Replier reply) {
        Filo.Result a = flList.get(flIndex);
        Track req = Track.request(a.url, nick);
        req.title = a.title;
        req.keepTitle = true;
        req.source = "Filo";
        String more = flList.size() > 1 ? " (" + (flIndex + 1) + "/" + flList.size() + ", nn/bb for others)" : "";
        req.announce = "Now Playing: " + a.title + " [Filo video]" + more;
        lastSearch = "fl";
        reply.say(req.announce);
        req.npSaid = true;
        req.npId = null;
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    private void flStep(int step, String nick, Replier reply) {
        int n = flList.size();
        flIndex = (((flIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next result." : "\u23EE Previous result.");
        playFilo(nick, reply);
    }

    // ------------------------------------------------------------------ ah (1.4, Ahangify)

    /** ah <words>: searches Ahangify and plays the first song in full with the account saved on
     *  the phone; nn and bb move through the rest. ah <link> plays an ahangify.com/songs/ link.
     *  Without an account it says so, instead of playing Ahangify's 30-second previews. */
    private void cmdAhangify(String arg, String nick, Replier reply) {
        if (!Ahangify.signedIn()) { reply.say(Ahangify.NEED_ACCOUNT); return; }
        String id = Ahangify.songId(arg);
        if (id != null) {
            ahList = null;
            Track req = Track.request(arg.trim(), nick);
            req.source = "Ahangify";
            if (linkViaU) saveInterrupted();
            pmPlayNow(req);
            playItem(req, reply, true);
            return;
        }
        if (isLink(arg)) { reply.say("That isn't an Ahangify song link. Use u <link> for other sites."); return; }
        pf.log("Ahangify search: " + arg);
        reply.say("\uD83D\uDD0E Searching Ahangify...");
        lookups.submit(() -> {
            List<Ahangify.Result> res = null;
            String err = null;
            long t0 = System.currentTimeMillis();
            try {
                res = Ahangify.search(arg);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final long ms = System.currentTimeMillis() - t0;
            final List<Ahangify.Result> r = res;
            final String e2 = err;
            post(() -> {
                if (e2 != null) { pf.log("Ahangify search failed: " + e2); reply.say("Ahangify Error: " + e2); return; }
                if (r == null || r.isEmpty()) { reply.say("No results found on Ahangify"); return; }
                pf.log("Ahangify: " + r.size() + " results in " + ms + " ms");
                ahList = r;
                ahIndex = 0;
                ahAutoTries = 0;
                ahTriedSongs.clear();
                ahFirstErr = null;
                ahRealTries = 0;
                playAhangify(nick, reply);
            });
        });
    }

    private void playAhangify(String nick, Replier reply) {
        Ahangify.Result a = ahList.get(ahIndex);
        Track req = Track.request(a.url(), nick);
        req.title = a.display();
        req.keepTitle = true;
        req.source = "Ahangify";
        String more = ahList.size() > 1 ? " (" + (ahIndex + 1) + "/" + ahList.size() + ", nn/bb for others)" : "";
        req.announce = "Now Playing: " + a.display() + " [Ahangify]" + more;
        lastSearch = "ah";
        reply.say(req.announce);
        req.npSaid = true;
        req.npId = null;
        pmPlayNow(req);
        playItem(req, reply, false);
    }

    /** 1.7: Ahangify often has several copies of one song. When the copy ah picked can't be played
     *  (and it isn't the account), the next copy with the same name is tried, up to 3 times per search. */
    private boolean ahOtherCopy(Track req, String err) {
        if (!"ah".equals(lastSearch) || ahList == null || ahIndex >= ahList.size()) return false;
        Ahangify.Result a = ahList.get(ahIndex);
        if (!a.url().equals(req.query)) return false;
        String tried = Ahangify.lastTried.get(a.id);
        if (tried != null) ahTriedSongs.add(tried);
        if (!Ahangify.SAME_FILE.equals(err)) { ahRealTries++; if (ahFirstErr == null) ahFirstErr = err; }
        if (ahAutoTries >= 3) return false;
        String e = err == null ? "" : err.toLowerCase(java.util.Locale.ROOT);
        if (e.contains("sign") || e.contains("account") || e.contains("couldn't be reached") || e.contains("429")) return false;
        for (int j = ahIndex + 1; j < ahList.size(); j++) {
            Ahangify.Result c = ahList.get(j);
            if (!sameAhSong(a, c)) continue;
            String known = Ahangify.knownSongId(c.id);
            if (known != null && ahTriedSongs.contains(known)) {
                pf.log("Ahangify: skipping the copy at " + c.url() + ", it's the same file as one already tried");
                continue;
            }
            ahAutoTries++;
            pf.log("Ahangify: " + a.url() + " failed (" + err + "); trying the copy at " + c.url());
            Replier r = loadingReply;
            loading = null;
            loadingReply = null;
            if (r != null && !Ahangify.SAME_FILE.equals(err)) r.say("Ahangify couldn't play that copy (" + err + "). Trying another copy...");
            ahIndex = j;
            playAhangify(req.requestedBy, r != null ? r : msg -> pf.log(msg));
            return true;
        }
        return false;
    }

    /** 1.8.1: the same song: the same name, or the same length (within 2 s) written in the other
     *  alphabet (a Persian name and its Latin spelling), and not a remix, live or cover. */
    static boolean sameAhSong(Ahangify.Result a, Ahangify.Result c) {
        String na = Aparat.norm(a.display()), nc = Aparat.norm(c.display());
        if (na.equals(nc)) return true;
        if (a.duration <= 0 || c.duration <= 0 || Math.abs(a.duration - c.duration) > 2) return false;
        boolean la = na.matches("[\\x00-\\x7F]*"), lc = nc.matches("[\\x00-\\x7F]*");
        if (la == lc) return false;
        String lat = la ? na : nc;
        return !lat.matches(".*\\b(remix|live|cover|instrumental|karaoke|acoustic|version|edit|mix)\\b.*")
                && !(la ? nc : na).matches(".*(\u0631\u06CC\u0645\u06CC\u06A9\u0633|\u0628\u06CC \u06A9\u0644\u0627\u0645|\u062A\u0631\u0627\u0646\u0647|\u0632\u0646\u062F\u0647|\u06A9\u0627\u0648\u0631).*");
    }

    /** 1.8.1: the song ids already tried when this request is a fallback copy from the ah results. */
    private java.util.Set<String> ahSkipFor(Track req) {
        if (ahAutoTries == 0 || ahTriedSongs.isEmpty()) return null;
        return new java.util.HashSet<>(ahTriedSongs);
    }

    /** 1.8.1: what the final "Could not play" adds after other copies were tried. */
    private String ahTriedNote(Track req, String err) {
        if (!"ah".equals(lastSearch) || ahList == null || ahIndex >= ahList.size() || ahAutoTries == 0) return "";
        if (!ahList.get(ahIndex).url().equals(req.query)) return "";
        int n = Math.max(ahRealTries, 1);
        String first = ahFirstErr != null && n > 1 && !ahFirstErr.equals(err) ? "; the first one: " + ahFirstErr : "";
        return n > 1 ? " (tried " + n + " copies of it on Ahangify" + first + ")"
                : " (the other copy with the same name was the same file)";
    }

    /** 1.8.1: what the final "Could not play" adds when no other copy was there to try. */
    private String ahNoCopyNote(Track req, String err) {
        if (!"ah".equals(lastSearch) || ahList == null || ahIndex >= ahList.size() || ahAutoTries > 0) return "";
        if (!ahList.get(ahIndex).url().equals(req.query) || err == null || !err.contains("Ahangify")) return "";
        String e = err.toLowerCase(java.util.Locale.ROOT);
        if (e.contains("sign") || e.contains("account") || e.contains("couldn't be reached")) return "";
        return ahList.size() > 1 ? ". There was no other copy with the same name; nn plays the next result" : "";
    }

    private void ahStep(int step, String nick, Replier reply) {
        int n = ahList.size();
        ahAutoTries = 0;      // 1.8.1: nn and bb start the copy count again
        ahRealTries = 0;
        ahFirstErr = null;
        ahTriedSongs.clear();
        ahIndex = (((ahIndex + step) % n) + n) % n;
        reply.say(step > 0 ? "\u23ED Next result." : "\u23EE Previous result.");
        playAhangify(nick, reply);
    }

    // ------------------------------------------------------------------ playlists
    //
    // Python's saved playlists: pl lists them and pl <number> plays one, ad adds the song that is
    // playing, pln makes a new one, del removes a song from one, glp shares one as its .json file
    // in the channel, dlp downloads one as a zip of MP3s or MP4s. The files are the same as the
    // PC's, in Parekoy/playlist.

    private List<Playlists.Info> playlistList(Replier reply) {
        if (!playlists.dir().isDirectory()) {
            try { playlists.ensureDir(); } catch (Exception e) { pf.log("Playlist folder: " + e.getMessage()); }
        }
        return playlists.list();
    }

    static final String PL_EMPTY = "No playlists. Use 'pln <name>' to create one.";

    /** Python's playlist_list_item lines: "  1. Name (3 tracks)". */
    private static String plLines(List<Playlists.Info> pls, boolean counts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pls.size(); i++) {
            sb.append("\n  ").append(i + 1).append(". ").append(pls.get(i).name);
            if (counts) sb.append(" (").append(pls.get(i).count).append(" tracks)");
        }
        return sb.toString();
    }

    private void cmdPlaylistList(int uid, String nick, String arg, Replier reply) {
        List<Playlists.Info> pls = playlistList(reply);
        if (arg.isEmpty()) {
            if (pls.isEmpty()) { reply.say(PL_EMPTY); return; }
            reply.say("\uD83D\uDCCB Playlists:" + plLines(pls, true) + "\n\nUse 'pl <number>' to play.");
            return;
        }
        int idx;
        try { idx = Integer.parseInt(arg.trim()) - 1; } catch (NumberFormatException e) { reply.say("Usage: pl <number>"); return; }
        if (idx < 0 || idx >= pls.size()) { reply.say("Playlist not found."); return; }
        playPlaylist(pls.get(idx).name, nick, reply);
    }

    /** Python: pm.clear(), every track into the queue, play the first. */
    private void playPlaylist(String name, String nick, Replier reply) {
        List<Map<String, Object>> tracks = playlists.load(name);
        if (tracks.isEmpty()) { reply.say("Playlist is empty."); return; }
        List<Track> items = new ArrayList<>();
        for (Map<String, Object> t : tracks) {
            Track r = playlistTrack(t, nick);
            if (r != null) items.add(r);
        }
        if (items.isEmpty()) { reply.say("Playlist is empty."); return; }
        pmClear();
        biliList = null;
        reply.say("\u25B6 Playlist loaded: " + name + " (" + items.size() + " tracks)");
        pf.log("Playlist " + name + ": " + items.size() + " tracks from " + playlists.path(name));
        for (Track it : items) {
            it.reply = reply;
            it.viaQueue = true;
            queue.add(it);
        }
        pmIndex = 0;
        // Python 3.3 (pl <n>): the only reply is "Playlist loaded"; play_index starts the first
        // track without another message, and the tracks carry queued_by (the name in q) but no
        // queued_by_uid, so nobody gets a PM when each song starts.
        playItem(items.get(0), null, false);
    }

    /** One saved track as something to play. Links play as they are (YouTube, Bilibili and other
     *  sites through yt-dlp, radio stations as streams); a Spotify or PC file entry is looked up
     *  on YouTube by its title, since the phone can't play those. */
    private Track playlistTrack(Map<String, Object> t, String nick) {
        String title = Json.str(t, "title").trim();
        String url = Json.str(t, "url").trim();
        String source = Json.str(t, "source").trim();
        String low = source.toLowerCase(Locale.ROOT);
        boolean web = url.matches("(?i)https?://.+");
        Track r;
        if (web) {
            r = Track.request(url, nick);
            boolean radio = low.contains("radio") || low.equals("direct_stream") || low.equals("stream");
            if (radio) { r.directRadio = true; r.source = "Radio"; }
            else if (Bilibili.link(url) != null) { r.bili = true; r.source = "Bilibili.tv"; }
            else r.source = source.isEmpty() ? "YouTube" : source;
        } else if (!title.isEmpty()) {
            r = Track.request(title, nick);
            r.source = "YouTube";
        } else {
            return null;
        }
        if (!title.isEmpty()) r.title = title;
        r.fromPlaylist = true;
        return r;
    }

    // ------------------------------------------------------------------ u <link> (Python url_play)

    static boolean isLink(String s) {
        return s != null && s.trim().matches("(?is)(https?://|www\\.)\\S+");
    }

    /** u, and p with a link: a channel is queued, a playlist asks first (Python's flow), anything
     *  else plays at once: YouTube, Bilibili.tv, radio and stream links, audio files, other sites. */
    private boolean linkViaU;

    private void playAnyLink(int uid, String nick, String arg, Replier reply, boolean viaU) {
        linkViaU = viaU;
        try { playAnyLink2(uid, nick, arg, reply, viaU); } finally { linkViaU = false; }
    }

    private void playAnyLink2(int uid, String nick, String arg, Replier reply, boolean viaU) {
        String val = arg.trim();
        if (val.regionMatches(true, 0, "www.", 0, 4)) val = "https://" + val;
        if (YouTube.isChannelUrl(val)) { loadChannelLink(val, nick, reply); return; }
        if (YouTube.isPlaylistUrl(val)) { fetchPlaylistLink(uid, val, reply); return; }
        if (Bilibili.link(val) != null) { cmdBili(val, nick, reply); return; }
        // 2.13: an album or playlist link queues every track in order; a single track link below
        // plays just that track.
        if (StreamSites.isAlbumLink(val)) { queueStreamAlbum(nick, val, reply); return; }
        biliList = null;
        Track req = Track.request(val, nick);
        if (!YouTube.isYouTubeHost(val)) { req.link = true; req.source = "Link"; }
        req.startAt = YouTube.startSeconds(val);   // 2.14: the share menu's t=, if the link has one
        if (viaU) saveInterrupted();   // Python url_play -> engine.play(now=True)
        pmPlayNow(req);
        singleResult(val, null);
        // 1.0: a YouTube video link says "Now Playing: <title>" within a moment (YouTube's oEmbed
        // title, ~0.1 s), while the stream is still being looked up, as fast as Python's reply.
        String vid = YouTube.isYouTubeHost(val) ? YouTube.videoId(val) : null;
        if (vid != null && reply != null) {
            playItem(req, reply, false);
            quickTitle(req, vid, reply);
        } else {
            playItem(req, reply, true);
        }
    }

    /** 1.0: the title of one YouTube video from oEmbed, said as "Now Playing" unless the song has
     *  started (or failed) by then. No title (private, age-gated, offline): it's said at the start. */
    private void quickTitle(Track req, String vid, Replier reply) {
        searches.submit(() -> {
            String title = null;
            try {
                byte[] b = PyNet.get("https://www.youtube.com/oembed?format=json&url="
                        + java.net.URLEncoder.encode("https://www.youtube.com/watch?v=" + vid, "UTF-8"),
                        java.util.Collections.singletonMap("User-Agent", "Mozilla/5.0"), 4);
                Object o = Json.parse(new String(b, java.nio.charset.StandardCharsets.UTF_8));
                Object t = o instanceof Map ? ((Map<?, ?>) o).get("title") : null;
                if (t != null && !String.valueOf(t).trim().isEmpty()) title = String.valueOf(t).trim();
            } catch (Throwable e) {
                pf.log("Quick title for " + vid + ": " + e.getMessage());
            }
            final String tl = title;
            post(() -> {
                if (tl == null || req.npSaid || !running || loading == null
                        || !(loading == req || loading.request == req)) return;
                req.npSaid = true;
                req.npId = vid;
                reply.say("Now Playing: " + tl);
            });
        });
    }

    /** A link that isn't YouTube: Python plays it with mpv, which opens streams and files itself
     *  and uses yt-dlp for web pages. Here: a stream check first, then yt-dlp. */
    private Track resolveLink(Track req) throws Exception {
        String url = req.query;
        Radio.Check chk = Radio.checkStream(url, 8000, 0);
        if (chk.ok) pf.log("u: " + url + " answered as " + chk.kind + (chk.ctype.isEmpty() ? "" : " (" + chk.ctype
                + (chk.length >= 0 ? ", " + chk.length + " bytes" : ", no length") + (chk.icy ? ", icy" : "") + ")"));
        else pf.log("u: stream check: " + chk.reason + "; trying yt-dlp");
        String ct = chk.ctype;
        boolean media = ct.startsWith("audio/") || ct.startsWith("video/") || ct.contains("ogg")
                || ct.contains("octet-stream") || ct.contains("mpegurl") || ct.contains("aac") || chk.icy;
        if (chk.ok && ("icy".equals(chk.kind) || ("audio".equals(chk.kind) && media))) {
            boolean live = "icy".equals(chk.kind) || chk.icy || chk.length < 0;
            Track t = new Track();
            t.webpageUrl = url;
            t.streamUrl = chk.url;
            t.userAgent = chk.ua;
            if (live) {
                // A radio stream: played live and reconnected when it drops, like rf.
                t.radio = true;
                t.live = true;
                t.directRadio = true;
                t.title = chk.name.isEmpty() ? url : chk.name;
                t.station = t.title;
            } else {
                t.title = fileTitle(chk.url);
            }
            return t;
        }
        Track t;
        try {
            t = YouTube.resolve(pf, url, !req.fresh);
        } catch (Exception e) {
            if (chk.ok && ("hls".equals(chk.kind) || "unchecked".equals(chk.kind))) {
                // yt-dlp couldn't read it, but it answered like a stream: play it as one.
                Track r = new Track();
                r.radio = true; r.live = true; r.directRadio = true;
                r.title = url; r.station = url; r.webpageUrl = url;
                r.streamUrl = chk.url; r.userAgent = chk.ua;
                return r;
            }
            String m = e.getMessage() == null ? "" : e.getMessage();
            String low = m.toLowerCase(Locale.ROOT);
            if (!chk.ok && chk.reason.startsWith("can't connect"))
                throw new Exception("can't open that link (" + chk.reason.replaceFirst("^can't connect \\((.*)\\)$", "$1") + ")");
            if (low.contains("unsupported url") || low.contains("no video formats") || low.contains("no playable")
                    || low.contains("requested format is not available") || low.contains("no media"))
                throw new Exception("no audio found at that link");
            throw e;
        }
        if (!YouTube.isYouTubeHost(t.webpageUrl.isEmpty() ? url : t.webpageUrl)) t.id = ""; // not a YouTube video: no Mix, no YouTube link
        if (t.title.isEmpty()) t.title = url;
        if (t.webpageUrl.isEmpty()) t.webpageUrl = url;
        return t;
    }

    /** An audio file's name from its link, for the title: "song.mp3" -> "song". */
    static String fileTitle(String url) {
        String p = YouTube.path(url);
        String name = p.substring(p.lastIndexOf('/') + 1);
        try { name = java.net.URLDecoder.decode(name.replace("+", "%2B"), "UTF-8"); } catch (Exception ignored) { }
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.trim();
        return name.isEmpty() ? url : name;
    }

    /** Python play_channel: the channel's uploads, newest first, replace the queue and the first plays. */
    private void loadChannelLink(String url, String nick, Replier reply) {
        reply.say("\u23F3 Loading channel...");
        String target = YouTube.channelTarget(url);
        pf.log("Fetching channel videos: " + target);
        listFetcher.submit(() -> {
            YouTube.LinkList l = null;
            String err = null;
            try { l = YouTube.playlist(pf, target); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final YouTube.LinkList fl = l;
            final String fe = err;
            post(() -> {
                if (fl == null || fl.items.isEmpty()) {
                    if (fe != null) pf.log("Channel fetch exception: " + fe);
                    reply.say("No videos found on that channel. Please make sure the channel URL is correct.");
                    return;
                }
                pf.log("Channel fetch complete: " + fl.items.size() + " videos found.");
                queueLinkList(fl.items, nick, reply, "youtube_channel",
                        "Loading channel: " + fl.items.size() + " videos queued. Now playing: " + fl.items.get(0)[1]);
            });
        });
    }

    /** Python: "Fetching playlist info...", then the numbered question (choose_action). */
    private void fetchPlaylistLink(int uid, String url, Replier reply) {
        reply.say("\u23F3 Fetching playlist info...");
        String target = YouTube.playlistTarget(url);
        pf.log("Fetching playlist: " + target);
        listFetcher.submit(() -> {
            YouTube.LinkList l = null;
            String err = null;
            try { l = YouTube.playlist(pf, target); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final YouTube.LinkList fl = l;
            final String fe = err;
            post(() -> {
                if (fl == null || fl.items.isEmpty()) {
                    pf.log("Playlist fetch failed: " + (fe != null ? fe : "no entries"));
                    reply.say("\u274C Could not fetch playlist. Check the link and try again.");
                    return;
                }
                if (fl.total > fl.items.size()) pf.log("fetch_playlist_videos: warning - only got " + fl.items.size() + "/" + fl.total + " tracks");
                String title = fl.title.isEmpty() ? "Playlist" : fl.title;
                pf.log("Playlist '" + title + "': " + fl.items.size() + " tracks");
                LinkState st = new LinkState();
                st.url = url;
                st.title = title;
                st.videos = fl.items;
                linkState.put(uid, st);
                reply.say("\uD83D\uDCCB \"" + title + "\" \u2014 " + fl.items.size() + " tracks\n"
                        + "What do you want to do?\n"
                        + "  1 \u2014 Play all now (add to queue)\n"
                        + "  2 \u2014 Add to an existing playlist\n"
                        + "  3 \u2014 Save as new playlist\n"
                        + "  0 \u2014 Cancel");
            });
        });
    }

    /** 2.13: a Bandcamp album, an Audiomack album or playlist, or a Mixcloud playlist: every track
     *  is queued in order and the first one plays, the same way a YouTube playlist does. */
    private void queueStreamAlbum(String nick, String url, Replier reply) {
        final String site = StreamSites.siteNameFor(url);
        reply.say("\u23F3 Fetching the tracks of this " + site + " album...");
        pf.log(site + " album: " + url);
        listFetcher.submit(() -> {
            YouTube.LinkList l = null;
            String err = null;
            try { l = YouTube.playlist(pf, url); } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final YouTube.LinkList fl = l;
            final String fe = err;
            post(() -> {
                if (fl == null || fl.items.isEmpty()) {
                    pf.log(site + " album fetch failed: " + (fe != null ? fe : "no entries"));
                    reply.say("\u274C Could not fetch this " + site + " album. Check the link and try again.");
                    return;
                }
                String title = fl.title.isEmpty() ? site + " album" : fl.title;
                pf.log(site + " album '" + title + "': " + fl.items.size() + " tracks");
                queueLinkList(fl.items, nick, reply, site,
                        "\uD83D\uDCCB \"" + title + "\" \u2014 " + fl.items.size() + " tracks", site,
                        YouTube.startSeconds(url));
            });
        });
    }

    /** Python play_playlist / play_channel: the queue is replaced by the list and the first one plays. */
    private void queueLinkList(List<String[]> items, String nick, Replier reply, String source, String said) {
        queueLinkList(items, nick, reply, source, said, "YouTube", 0);
    }

    private void queueLinkList(List<String[]> items, String nick, Replier reply, String source, String said,
                               String trackSource) {
        queueLinkList(items, nick, reply, source, said, trackSource, 0);
    }

    /** 2.14: firstStart is where the first track begins, for an album link with a timestamp. */
    private void queueLinkList(List<String[]> items, String nick, Replier reply, String source, String said,
                               String trackSource, double firstStart) {
        List<Track> tracks = new ArrayList<>();
        for (String[] e : items) {
            Track r = Track.request(e[0], nick);
            r.title = e[1];
            r.source = trackSource;
            tracks.add(r);
        }
        if (tracks.isEmpty()) return;
        if (firstStart > 0) tracks.get(0).startAt = firstStart;   // 2.14: the link's t= on track one
        pmClear();
        biliList = null;
        reply.say(said);
        pf.log("Queued " + tracks.size() + " tracks (" + source + ")");
        for (Track it : tracks) {
            it.reply = reply;
            it.viaQueue = true;
            queue.add(it);
        }
        pmIndex = 0;
        Track first = tracks.get(0);
        first.viaQueue = true; // like Python's _resolve_and_play_channel_item: a broken first video moves on
        playItem(first, reply, false);
    }

    /** Python's characters a playlist name can't have: \ / : * ? " < > | */
    static String safePlaylistName(String s) {
        String out = s.trim();
        for (char c : "\\/:*?\"<>|".toCharArray()) out = out.replace(String.valueOf(c), "");
        return out.replaceAll("\\p{Cntrl}", "").trim();
    }

    /** Python _handle_playlist_confirm: the user's answer to the playlist-link question. */
    private void linkAnswer(int uid, String nick, String text, Replier reply) {
        LinkState st = linkState.get(uid);
        text = text.trim();
        switch (st.step) {
            case "choose_action":
                if (text.equals("0")) { linkState.remove(uid); reply.say("\u274C Cancelled."); return; }
                if (text.equals("1")) {
                    linkState.remove(uid);
                    reply.say("\u23F3 Loading " + st.videos.size() + " tracks into queue...");
                    queueLinkList(st.videos, nick, reply, "youtube_playlist",
                            "\uD83D\uDCCB Playlist: " + st.title + " \u2014 " + st.videos.size() + " tracks queued. \u25B6 Now loading: " + st.videos.get(0)[1]);
                    return;
                }
                if (text.equals("2")) {
                    List<Playlists.Info> pls = playlistList(reply);
                    if (pls.isEmpty()) {
                        linkState.remove(uid);
                        reply.say("\u274C No saved playlists found. Use option 3 to create one.");
                        return;
                    }
                    st.step = "choose_existing";
                    StringBuilder sb = new StringBuilder("\uD83D\uDCC2 Choose a playlist to add to:");
                    for (int i = 0; i < pls.size(); i++)
                        sb.append("\n  ").append(i + 1).append(" \u2014 ").append(pls.get(i).name).append(" (").append(pls.get(i).count).append(" tracks)");
                    sb.append("\n  0 \u2014 Cancel");
                    reply.say(sb.toString());
                    return;
                }
                if (text.equals("3")) {
                    String safe = safePlaylistName(st.title);
                    if (safe.isEmpty()) safe = "Playlist";
                    st.step = "confirm_new_name";
                    st.suggested = safe;
                    reply.say("\uD83D\uDCBE Save as new playlist named:\n  \"" + safe + "\"\n"
                            + "Reply 'ok' to confirm, type a different name to rename, or '0' to cancel.");
                    return;
                }
                reply.say("Please reply 1, 2, 3, or 0 to cancel.");
                return;
            case "choose_existing": {
                if (text.equals("0")) { linkState.remove(uid); reply.say("\u274C Cancelled."); return; }
                int idx;
                try { idx = Integer.parseInt(text) - 1; } catch (NumberFormatException e) { reply.say("Please enter a number, or '0' to cancel."); return; }
                List<Playlists.Info> pls = playlists.list();
                if (idx < 0 || idx >= pls.size()) { reply.say("\u274C Invalid number. Try again or reply '0' to cancel."); return; }
                String name = pls.get(idx).name;
                linkState.remove(uid);
                reply.say("\u23F3 Adding " + st.videos.size() + " tracks to \"" + name + "\"...");
                try {
                    int[] r = playlists.addAll(name, st.videos, "youtube_playlist", nick);
                    pf.log("Playlist " + name + ": +" + r[0] + " from a playlist link, " + r[1] + " already in it");
                    String out = "\u2705 Added " + r[0] + " tracks to \"" + name + "\".";
                    if (r[1] > 0) out += " (" + r[1] + " skipped \u2014 already in playlist)";
                    reply.say(out);
                } catch (Exception e) {
                    reply.say("\u274C " + e.getMessage());
                }
                return;
            }
            case "confirm_new_name": {
                if (text.equals("0")) { linkState.remove(uid); reply.say("\u274C Cancelled."); return; }
                String name;
                if (text.equalsIgnoreCase("ok")) name = st.suggested;
                else {
                    name = safePlaylistName(text);
                    if (name.isEmpty()) { reply.say("\u274C Invalid name. Try again or reply '0' to cancel."); return; }
                }
                linkState.remove(uid);
                reply.say("\u23F3 Saving " + st.videos.size() + " tracks as \"" + name + "\"...");
                String err = playlists.create(name);
                if (err != null) { reply.say("\u274C " + err); return; }
                try {
                    int[] r = playlists.addAll(name, st.videos, "youtube_playlist", nick);
                    pf.log("Playlist made from a link: " + playlists.path(name) + " (" + r[0] + " tracks)");
                    reply.say("\u2705 Playlist \"" + name + "\" created with " + r[0] + " tracks.");
                } catch (Exception e) {
                    reply.say("\u274C " + e.getMessage());
                }
                return;
            }
            default:
                linkState.remove(uid);
        }
    }

    /** gl: the link of what is playing, like Python's get_shareable_url: the YouTube page, the
     *  radio station's stream, or the Bilibili.tv page. null when there is none. */
    private String currentLink() {
        return linkOf(current);
    }

    static String linkOf(Track c) {
        if (c == null) return null;
        if (c.radio) {
            if (isHttp(c.webpageUrl)) return c.webpageUrl;
            if (isHttp(c.streamUrl)) return c.streamUrl;
            return null;
        }
        if (c.bili) {
            if (isHttp(c.webpageUrl)) return c.webpageUrl;
            if (isHttp(c.query)) return c.query;
            return null;
        }
        if (c.id != null && c.id.matches("[\\w-]{11}")) return "https://www.youtube.com/watch?v=" + c.id;
        if (isHttp(c.webpageUrl)) return c.webpageUrl;
        if (isHttp(c.query)) return c.query;
        return null;
    }

    private static boolean isHttp(String u) {
        return u != null && (u.startsWith("http://") || u.startsWith("https://"));
    }

    /** The song that is playing, the way Python's ad saves it. */
    private Map<String, Object> currentForPlaylist() {
        Track c = current;
        if (c == null) return null;
        String url;
        String source;
        if (c.radio) { url = c.webpageUrl != null && !c.webpageUrl.isEmpty() && c.directRadio ? c.webpageUrl : c.streamUrl; source = "Radio"; }
        else if (c.bili) { url = c.webpageUrl != null && !c.webpageUrl.isEmpty() ? c.webpageUrl : c.query; source = "Bilibili.tv"; }
        else if (c.id != null && !c.id.isEmpty() && !c.directRadio) { url = "https://www.youtube.com/watch?v=" + c.id; source = "YouTube"; }
        else { url = c.webpageUrl != null && !c.webpageUrl.isEmpty() ? c.webpageUrl : c.query; source = c.source; }
        if (url == null || url.isEmpty()) return null;
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("title", c.radio && c.station != null && !c.station.isEmpty() ? c.station : c.title);
        m.put("url", url);
        m.put("source", source);
        return m;
    }

    private String addTrack(String name, Map<String, Object> track, int uid) {
        return playlists.add(name, Json.str(track, "title"), Json.str(track, "url"),
                Json.str(track, "source"), uid);
    }

    private void cmdPlaylistAdd(int uid, Replier reply) {
        Map<String, Object> track = currentForPlaylist();
        if (track == null) { reply.say("Nothing is playing to add."); return; }
        List<Playlists.Info> pls = playlistList(reply);
        if (pls.isEmpty()) {
            PlState st = new PlState();
            st.step = "ADDING_NEW";
            st.track = track;
            plState.put(uid, st);
            reply.say("Enter playlist name:");
            return;
        }
        if (pls.size() == 1) { addAndSay(pls.get(0).name, track, uid, reply); return; }
        PlState st = new PlState();
        st.step = "ADDING";
        st.track = track;
        plState.put(uid, st);
        reply.say("Which playlist? (enter number)" + plLines(pls, false) + "\n  0. [New playlist]");
    }

    private void addAndSay(String name, Map<String, Object> track, int uid, Replier reply) {
        String err = addTrack(name, track, uid);
        if (err == null) pf.log("Playlist " + name + ": added " + Json.str(track, "title") + " -> " + playlists.path(name));
        reply.say(err == null ? "\u2705 Added to playlist '" + name + "'." : "Error adding to playlist: " + err);
    }

    private void cmdPlaylistNew(int uid, String arg, Replier reply) {
        if (!arg.isEmpty()) {
            // pln <name> makes it at once, as Python's help says (its code always asked for the name).
            createPlaylist(Playlists.cleanName(arg), reply);
            return;
        }
        PlState st = new PlState();
        st.step = "CREATING_PLAYLIST";
        plState.put(uid, st);
        reply.say("What should the new playlist be called? Type the name. (Or use pln <name>.)");
    }

    private void createPlaylist(String name, Replier reply) {
        if (name.isEmpty()) { reply.say("Cancelled."); return; }
        String err = playlists.create(name);
        if (err != null) { reply.say("Error creating playlist: " + err); return; }
        pf.log("Playlist made: " + playlists.path(name));
        reply.say("\u2705 Playlist '" + name + "' created.");
    }

    private void cmdPlaylistDel(int uid, Replier reply) {
        List<Playlists.Info> pls = playlistList(reply);
        if (pls.isEmpty()) { reply.say(PL_EMPTY); return; }
        PlState st = new PlState();
        st.step = "DELETING_SELECT_PL";
        plState.put(uid, st);
        reply.say("Which playlist? (enter number)" + plLines(pls, true));
    }

    private void cmdPlaylistGet(int uid, String arg, Replier reply) {
        List<Playlists.Info> pls = playlistList(reply);
        if (pls.isEmpty()) { reply.say(PL_EMPTY); return; }
        if (!arg.isEmpty()) {
            int idx;
            try { idx = Integer.parseInt(arg.trim()) - 1; } catch (NumberFormatException e) { reply.say("Invalid selection."); return; }
            if (idx < 0 || idx >= pls.size()) { reply.say("Invalid selection."); return; }
            sharePlaylist(pls.get(idx).name, reply);
            return;
        }
        if (pls.size() == 1) {
            pf.log("Auto-sharing only playlist: " + pls.get(0).name);
            sharePlaylist(pls.get(0).name, reply);
            return;
        }
        PlState st = new PlState();
        st.step = "GETTING_PLAYLIST";
        plState.put(uid, st);
        reply.say("\uD83D\uDCCB Playlists:" + plLines(pls, true) + "\n\nReply with the number of the playlist to send.");
    }

    /** glp: uploads the playlist's .json file to the channel, like Python's playlist_get. */
    private void sharePlaylist(String name, Replier reply) {
        File src = playlists.path(name);
        if (!src.isFile()) { reply.say("Error sharing playlist: " + name + ".json is missing"); return; }
        try {
            File dir = new File(pf.workDir(), "share");
            dir.mkdirs();
            File copy = new File(dir, src.getName());
            Compat.copy(src, copy); // 1.1: java.nio.file isn't on Android 7
            upload(copy, reply, "playlist", null, null);
        } catch (Exception e) {
            reply.say("Error sharing playlist: " + e.getMessage());
        }
    }

    /** The answer to a playlist question (Python's playlist_state): the user's next message. */
    private void playlistAnswer(int uid, String text, Replier reply) {
        PlState st = plState.remove(uid);
        text = text.trim();
        List<Playlists.Info> pls = playlists.list();
        int n;
        switch (st.step) {
            case "CREATING_PLAYLIST":
                createPlaylist(Playlists.cleanName(text), reply);
                return;
            case "ADDING_NEW": {
                String name = Playlists.cleanName(text);
                if (name.isEmpty()) { reply.say("Cancelled."); return; }
                addAndSay(name, st.track, uid, reply);
                return;
            }
            case "ADDING": {
                try { n = Integer.parseInt(text); } catch (NumberFormatException e) { reply.say("Invalid selection."); return; }
                int idx = n - 1;
                if (idx >= 0 && idx < pls.size()) {
                    addAndSay(pls.get(idx).name, st.track, uid, reply);
                } else if (n == 0 || idx == pls.size()) {
                    PlState next = new PlState();
                    next.step = "ADDING_NEW";
                    next.track = st.track;
                    plState.put(uid, next);
                    reply.say("Enter playlist name:");
                } else {
                    reply.say("Invalid selection.");
                }
                return;
            }
            case "DELETING_SELECT_PL": {
                try { n = Integer.parseInt(text); } catch (NumberFormatException e) { reply.say("Invalid selection."); return; }
                int idx = n - 1;
                if (idx < 0 || idx >= pls.size()) { reply.say("Invalid selection."); return; }
                String name = pls.get(idx).name;
                List<Map<String, Object>> tracks = playlists.load(name);
                if (tracks.isEmpty()) { reply.say("Playlist is empty."); return; }
                StringBuilder sb = new StringBuilder("Which song to delete from '" + name + "'? (enter number)");
                for (int i = 0; i < tracks.size(); i++)
                    sb.append("\n  ").append(i + 1).append(". ").append(Json.str(tracks.get(i), "title"));
                sb.append("\nEnter the song number to delete:");
                PlState next = new PlState();
                next.step = "DELETING_SELECT_TRACK";
                next.playlist = name;
                plState.put(uid, next);
                reply.say(sb.toString());
                return;
            }
            case "DELETING_SELECT_TRACK": {
                try { n = Integer.parseInt(text); } catch (NumberFormatException e) { reply.say("Invalid selection."); return; }
                try {
                    Map<String, Object> removed = playlists.remove(st.playlist, n - 1);
                    if (removed == null) reply.say("Error removing track: Invalid index.");
                    else {
                        pf.log("Playlist " + st.playlist + ": removed " + Json.str(removed, "title"));
                        reply.say("\u2705 Removed track '" + Json.str(removed, "title") + "' from '" + st.playlist + "'.");
                    }
                } catch (Exception e) {
                    reply.say("Error removing track: " + e.getMessage());
                }
                return;
            }
            case "GETTING_PLAYLIST": {
                try { n = Integer.parseInt(text); } catch (NumberFormatException e) { reply.say("Invalid selection."); return; }
                if (n < 1 || n > pls.size()) { reply.say("Invalid selection."); return; }
                sharePlaylist(pls.get(n - 1).name, reply);
                return;
            }
            default:
        }
    }

    // ------------------------------------------------------------------ dlp (Python's _handle_dlp_confirm)

    private void cmdDlp(int uid, Replier reply) {
        List<Playlists.Info> pls = playlistList(reply);
        if (pls.isEmpty()) { reply.say(PL_EMPTY); return; }
        dlpState.put(uid, new DlpState());
        reply.say("\uD83D\uDCE5 Which playlist do you want to download? Reply with the number:" + plLines(pls, true)
                + "\n\nReply '0' to cancel.");
    }

    private void dlpAnswer(int uid, String text, Replier reply) {
        DlpState st = dlpState.get(uid);
        text = text.trim();
        if (text.equals("0")) { dlpState.remove(uid); reply.say("\u274C Cancelled."); return; }
        switch (st.step) {
            case "choose_playlist": {
                int idx;
                try { idx = Integer.parseInt(text) - 1; } catch (NumberFormatException e) {
                    reply.say("Please enter a number, or '0' to cancel.");
                    return;
                }
                List<Playlists.Info> pls = playlists.list();
                if (idx < 0 || idx >= pls.size()) { reply.say("\u274C Invalid number. Try again, or reply '0' to cancel."); return; }
                st.name = pls.get(idx).name;
                st.tracks = playlists.load(st.name);
                if (st.tracks.isEmpty()) { dlpState.remove(uid); reply.say("\u274C Playlist \"" + st.name + "\" is empty."); return; }
                st.step = "choose_format";
                reply.say("\uD83C\uDFA7 \"" + st.name + "\" \u2014 " + st.tracks.size() + " tracks.\nDownload as Audio or Video?\n"
                        + "  1 \u2014 Audio (MP3 128kbps)\n  2 \u2014 Video (MP4)\n  0 \u2014 Cancel");
                return;
            }
            case "choose_format": {
                String c = text.toLowerCase(Locale.ROOT);
                if (c.equals("1") || c.equals("a") || c.equals("audio") || c.equals("mp3")) st.media = "audio";
                else if (c.equals("2") || c.equals("v") || c.equals("video") || c.equals("mp4")) st.media = "video";
                else { reply.say("Please reply 1 (Audio), 2 (Video), or 0 to cancel."); return; }
                int total = st.tracks.size();
                double mb = total * (st.media.equals("audio") ? 4.0 : 25.0);   // Python's AVG_*_MB_PER_TRACK
                String est = mb >= 1024 ? String.format(Locale.ROOT, "%.1f GB", mb / 1024) : String.format(Locale.ROOT, "%.0f MB", mb);
                st.step = "confirm_download";
                reply.say("\uD83D\uDCE6 \"" + st.name + "\" \u2014 " + total + " track" + (total != 1 ? "s" : "") + " ("
                        + (st.media.equals("audio") ? "Audio/MP3" : "Video/MP4") + ").\nEstimated size: ~" + est
                        + "\nAre you sure you want to download and upload to the server?\n  1 \u2014 Yes\n  0 \u2014 Cancel");
                return;
            }
            case "confirm_download": {
                if (!text.equals("1")) { reply.say("Please reply 1 (Yes) or 0 (Cancel)."); return; }
                dlpState.remove(uid);
                if (dlpBusy) { reply.say("\u23F3 A playlist download is already running. Please wait."); return; }
                startDlp(st, reply);
                return;
            }
            default:
                dlpState.remove(uid);
        }
    }

    private void startDlp(DlpState st, Replier reply) {
        dlpBusy = true;
        final boolean audio = st.media.equals("audio");
        final List<Map<String, Object>> tracks = new ArrayList<>(st.tracks);
        final String name = st.name;
        final int total = tracks.size();
        final String plural = total != 1 ? "s" : "";
        reply.say("\u23F3 Downloading " + total + " track" + plural + " from \"" + name + "\" as "
                + (audio ? "Audio (MP3)" : "Video (MP4)") + "...");
        pf.log("DLP: downloading playlist '" + name + "' as " + st.media + " (" + total + " tracks)");
        Thread th = new Thread(() -> {
            String safePl = safeName(name);
            if (safePl.isEmpty()) safePl = "Playlist";
            String uid8 = java.util.UUID.randomUUID().toString().substring(0, 8);
            File work = new File(pf.workDir(), safePl + "_" + uid8);
            work.mkdirs();
            List<File> got = new ArrayList<>();
            int fail = 0;
            int i = 0;
            for (Map<String, Object> t : tracks) {
                i++;
                if (!running) break;
                String title = Json.str(t, "title");
                if (title.isEmpty()) title = "track_" + i;
                Track req = playlistTrack(t, "dlp");
                if (req == null || req.directRadio) { fail++; pf.log("DLP track skipped (no link): " + title); continue; }
                String clean = safeName(title);
                if (clean.isEmpty()) clean = "track_" + i;
                String ext = audio ? ".mp3" : ".mp4";
                File out = new File(work, clean + ext);
                for (int n = 1; out.exists(); n++) out = new File(work, clean + "_" + n + ext);
                try {
                    if (audio) toMp3(YouTube.resolve(pf, req.query), title, out);
                    else {
                        File tmpDir = new File(work, "v" + i);
                        tmpDir.mkdirs();
                        File f = YouTube.downloadVideo(pf, req.query, tmpDir, "video");
                        String fx = f.getName().substring(f.getName().lastIndexOf('.'));
                        if (!fx.equals(ext)) out = new File(work, out.getName().replaceAll("\\.mp4$", fx));
                        if (!f.renameTo(out)) throw new Exception("can't save " + out.getName());
                        deleteTree(tmpDir);
                    }
                    got.add(out);
                    pf.log("DLP: " + i + "/" + total + " done: " + out.getName() + " (" + out.length() / 1024 + " KB)");
                } catch (Throwable e) {
                    pf.log("DLP track error (" + title + "): " + e.getMessage());
                    out.delete();
                    fail++;
                }
            }
            if (got.isEmpty()) {
                deleteTree(work);
                post(() -> { dlpBusy = false; reply.say("\u274C No tracks from \"" + name + "\" could be downloaded."); });
                return;
            }
            File zip = new File(pf.workDir(), safePl + "_" + uid8 + ".zip");
            try {
                zipFiles(got, zip);
            } catch (Exception e) {
                deleteTree(work);
                zip.delete();
                post(() -> { dlpBusy = false; reply.say("Error downloading playlist: " + e.getMessage()); });
                return;
            }
            deleteTree(work);
            final long size = zip.length();
            final int ok = got.size();
            final int failed = fail;
            post(() -> {
                if (!running) { dlpBusy = false; zip.delete(); return; }
                final String zipName = zip.getName();
                final int chan = tt.getMyChannelID();
                pf.log("DLP: uploading playlist zip to channel " + chan + ": " + zipName);
                upload(zip, reply, "zip", () -> {
                    dlpBusy = false;
                    String msg = "\u2705 Downloaded " + ok + "/" + total + " track" + plural + " from \"" + name + "\".\n"
                            + "\uD83D\uDCE6 Uploaded: " + zipName + " (" + String.format(Locale.ROOT, "%.1f", size / 1048576.0) + " MB)";
                    if (failed > 0) msg += "\n\u26A0 " + failed + " track" + (failed != 1 ? "s" : "") + " failed to download.";
                    reply.say(msg);
                    after(DLP_KEEP_MS, () -> removeChannelFile(chan, zipName));
                }, () -> dlpBusy = false);
            });
        }, "parekoy-dlp");
        th.setDaemon(true);
        th.start();
    }

    /** Removes an upload from the channel when its time is up (dl 5 min, dlp zip 45 min, wp and
     *  lyrics and gltt 3 min, like Python). */
    private void removeChannelFile(int chan, String name) { removeChannelFile(chan, name, 0); }

    private void removeChannelFile(int chan, String name, int tries) {
        if (!running) return;
        if ((tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) == 0) {
            // 1.0 fix: when the time ran out during a dropped connection, the file used to stay in
            // the channel for good. Try again every 30 s for up to 30 minutes, after the reconnect.
            if (tries < 60) after(30_000L, () -> removeChannelFile(chan, name, tries + 1));
            return;
        }
        RemoteFile rf = channelFile(chan, name);
        if (rf != null) {
            tt.doDeleteFile(chan, rf.nFileID);
            pf.log("Auto-deleting remote file: " + name + " (ID: " + rf.nFileID + "), its time is up");
        }
    }

    /** One playlist song as a 128 kbps MP3 (Python: bestaudio + FFmpegExtractAudio mp3 128). */
    private void toMp3(Track src, String title, File out) throws Exception {
        File tmp = new File(out.getParentFile(), "tmp_" + System.nanoTime() + ".mp3");
        String err = ffmpegMp3(src, title, src.uploader, tmp);
        if (err != null || tmp.length() == 0) { tmp.delete(); throw new Exception(err == null ? "no audio" : err); }
        if (!tmp.renameTo(out)) { tmp.delete(); throw new Exception("can't save " + out.getName()); }
    }

    private static String safeName(String s) {
        // Python: only letters, digits, spaces, - and _ stay.
        String t = Playlists.cleanName(s == null ? "" : s);
        if (t.length() > 100) t = t.substring(0, 100).trim();
        return t;
    }

    private static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File c : k) deleteTree(c);
        f.delete();
    }

    private static void zipFiles(List<File> files, File zip) throws Exception {
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
            z.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
            byte[] buf = new byte[65536];
            for (File f : files) {
                z.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
                }
                z.closeEntry();
            }
        }
    }

    // ------------------------------------------------------------------ auto follow
    //
    // Python's _auto_follow_crowd_loop: with an empty Channel box the bot goes to the channel
    // with the most people (root when nobody is in a channel). Someone who moves the bot pins it:
    // it stays there while people are there. fw always wins: while the bot follows a person,
    // auto follow does nothing.
    //
    // The NVGT web manager test on Nov 3 at 9:02 showed two weak spots of that loop, fixed here:
    //  - when someone moved the bot into a channel that was still empty (or the user list was not
    //    up to date yet), the pin was dropped in the same second ("moved to channel 3" and "last
    //    person left channel 3" together), the bot went to empty channel 1 and came back 8 s
    //    later. Now a pin holds for a grace time (20 s) and is only dropped after the channel
    //    has stayed empty for 5 s, and the bot never leaves for a channel with nobody in it
    //    while a pin holds.
    //  - the loop counted its own move as done as soon as it asked to join, so a slow or refused
    //    join looked like "someone moved me". Now the bot's own move is tracked until it
    //    arrives or fails, and a channel that refuses it is left alone for a minute.

    private void afPin(int ch, long now) {
        afPinned = ch;
        afPinnedAt = now;
        afEmptySince = 0;
    }

    /** Someone joined, left or moved: look again soon instead of waiting for the next 3 s tick. */
    private void afSoon() {
        if (!autoFollow) return;
        long t = System.currentTimeMillis() + 800;
        if (t < nextAfTick) nextAfTick = t;
    }

    /** Logs a line about auto follow only when it says something new, so the phone's log shows
     *  why the bot moved or stayed without repeating it every 3 seconds. */
    private void afReport(String line) {
        if (line.equals(afLastReport)) return;
        afLastReport = line;
        pf.log("Auto-follow: " + line);
    }

    /** Without the "see all users" right (and not an admin) the server only tells the bot about
     *  the people in its own channel, so it can't see where anyone else is. */
    private void afCheckRights() {
        try {
            UserAccount a = new UserAccount();
            if (!tt.getMyUserAccount(a)) return;
            boolean admin = (a.uUserType & UserType.USERTYPE_ADMIN) != 0;
            boolean seeAll = (a.uUserRights & UserRight.USERRIGHT_VIEW_ALL_USERS) != 0;
            afCantSeeAll = !admin && !seeAll;
            if (afCantSeeAll)
                pf.log("Auto-follow: WARNING: the account " + (cfg.username.isEmpty() ? "(no username)" : cfg.username)
                        + " can't see users in other channels (it has no 'see all users' right), so auto follow"
                        + " can't find people outside the bot's channel. Give the account that right on the server.");
            else pf.log("Auto-follow: the account can see users in every channel" + (admin ? " (admin)" : ""));
        } catch (Throwable e) {
            pf.log("Auto-follow: couldn't read the account's rights: " + e);
        }
    }

    /** The bot is in channel ch now (from the user events). Decides who moved it. */
    private void afArrived(int ch) {
        long now = System.currentTimeMillis();
        if (ch == afLastKnown) return;
        if (afPendingCid != 0 && ch == afPendingCid) {
            // our own auto-follow move (or the first join after logging in) arrived
            boolean first = afLastKnown == 0;
            afPendingCid = 0;
            afJoinCmd = -1;
            afLastKnown = ch;
            if (first) {
                pf.log("Auto-follow: in " + chanName(ch) + "; looking for people");
                nextAfTick = now + 300;   // look at once, not 3 s later
            }
            return;
        }
        if (followUid != 0) {
            // a fw move: Python's _follow_join_channel pins it
            afLastKnown = ch;
            afPin(ch, now);
            return;
        }
        if (afLastKnown == 0) {
            afLastKnown = ch;
            afPendingCid = 0;
            afJoinCmd = -1;
            pf.log("Auto-follow: in " + chanName(ch) + "; looking for people");
            nextAfTick = now + 300;
            return;
        }
        // someone else moved the bot (or a join we gave up on arrived late): stay with them
        afLastKnown = ch;
        afPendingCid = 0;
        afJoinCmd = -1;
        afPin(ch, now);
        int people = afCounts().getOrDefault(ch, 0);
        pf.log("Auto-follow: moved to " + chanName(ch) + " by someone (" + people + (people == 1 ? " person" : " people")
                + " there); staying while people are there");
    }

    private void afJoinFailed(String why) {
        int cid = afPendingCid;
        afPendingCid = 0;
        afJoinCmd = -1;
        if (cid > 0) {
            afFailed.put(cid, System.currentTimeMillis() + AF_RETRY_MS);
            pf.log("Auto-follow: couldn't join " + chanName(cid) + " (" + why + "); trying it again in "
                    + AF_RETRY_MS / 1000 + " s at the earliest"
                    + (cid != tt.getRootChannelID() && cfg.channelPassword.isEmpty() ? ". If it has a password, put it in the Channel password box" : ""));
        }
    }

    private void afConnectionDown() {
        // come back to the same channel after the reconnect
        int ch = afLastKnown;
        if (ch > 0) {
            try { afRejoinPath = tt.getChannelPath(ch); } catch (Throwable e) { afRejoinPath = ""; }
            if (afRejoinPath == null || afRejoinPath.equals("/")) afRejoinPath = "";
        }
        afPendingCid = 0;
        afJoinCmd = -1;
        afPinned = 0;
        afFailed.clear();
        afLastReport = "";
    }

    /** People per channel: every user the bot can see except itself, the way Python counts
     *  (_count_human_users_in_channel). */
    private Map<Integer, Integer> afCounts() {
        Map<Integer, Integer> counts = new HashMap<>();
        try {
            IntPtr n = new IntPtr();
            if (tt.getServerUsers(null, n) && n.value > 0) {
                User[] users = new User[n.value];
                for (int i = 0; i < users.length; i++) users[i] = new User();
                if (tt.getServerUsers(users, n)) {
                    int me = tt.getMyUserID();
                    for (int i = 0; i < Math.min(n.value, users.length); i++) {
                        User u = users[i];
                        if (u == null || u.nUserID == 0 || u.nUserID == me || u.nChannelID <= 0) continue;
                        if (jail.jailChannelId() != 0 && u.nChannelID == jail.jailChannelId()) continue;   // 0.15: never the jail
                        counts.merge(u.nChannelID, 1, Integer::sum);
                    }
                }
            }
        } catch (Throwable e) {
            pf.log("Auto-follow: user list error: " + e);
        }
        return counts;
    }

    private String countsText(Map<Integer, Integer> counts) {
        if (counts.isEmpty()) return "nobody else is in any channel";
        StringBuilder sb = new StringBuilder("people per channel: ");
        boolean firstItem = true;
        for (Map.Entry<Integer, Integer> e : new java.util.TreeMap<>(counts).entrySet()) {
            if (!firstItem) sb.append(", ");
            firstItem = false;
            sb.append(chanName(e.getKey())).append(' ').append(e.getValue());
        }
        return sb.toString();
    }

    private String chanName(int cid) {
        try {
            if (cid == tt.getRootChannelID()) return "root (channel " + cid + ")";
            String p = tt.getChannelPath(cid);
            return (p == null || p.isEmpty() ? "" : p + " ") + "(channel " + cid + ")";
        } catch (Throwable e) {
            return "channel " + cid;
        }
    }

    /** Python: when the bot itself has been muted on the server, it stays where it is. */
    private boolean afBotMuted() {
        try {
            User me = new User();
            if (tt.getUser(tt.getMyUserID(), me)) return (me.uUserState & UserState.USERSTATE_MUTE_VOICE) != 0;
        } catch (Throwable ignored) { }
        return false;
    }

    private void autoFollowTick(long now) {
        if (connecting || (tt.getFlags() & ClientFlag.CLIENT_AUTHORIZED) == 0) return;  // not logged in yet
        if (followUid != 0) {                       // fw wins
            afReport("waiting: fw is following " + followName);
            return;
        }
        int current = tt.getMyChannelID();          // 0: in no channel (the first join failed)
        if (afPendingCid != 0) {
            if (current > 0 && current == afPendingCid) afArrived(current);
            else if (now - afPendingAt < AF_JOIN_WAIT_MS) return;  // still on its way
            else afJoinFailed("no answer from the server");
        }
        if (current > 0 && current != afLastKnown) afArrived(current);    // a move whose event we missed
        if (current > 0 && afBotMuted()) {
            afReport("staying in " + chanName(current) + ": the bot is muted on the server");
            return;
        }
        Map<Integer, Integer> counts = afCounts();
        int root = tt.getRootChannelID();
        String seen = countsText(counts) + (afCantSeeAll ? " (this account only sees its own channel)" : "");

        if (afPinned != 0 && current > 0) {
            if (afPinned != current) {
                afPinned = 0;
            } else if (counts.getOrDefault(current, 0) > 0) {
                afEmptySince = 0;
                afReport("staying in " + chanName(current) + ": the bot was brought here (by fw or by someone) and people are here; " + seen);
                return;                                  // people here: stay
            } else {
                if (afEmptySince == 0) afEmptySince = now;
                if (now - afPinnedAt < AF_PIN_GRACE_MS || now - afEmptySince < AF_EMPTY_CONFIRM_MS) {
                    afReport("staying in " + chanName(current) + " for now: the bot was brought here (by fw or by someone); "
                            + "it waits a little before leaving an empty channel");
                    return;
                }
                pf.log("Auto-follow: nobody in " + chanName(current) + " for " + (now - afEmptySince) / 1000
                        + " s; released");
                afPinned = 0;
                afEmptySince = 0;
            }
        } else if (current <= 0) {
            afPinned = 0;
        }

        // the channel with the most people (root doesn't count, like Python); a tie keeps the bot
        // where it is
        afFailed.values().removeIf(t -> t <= now);
        int best = 0, bestCount = 0;
        int here = current <= 0 || current == root ? 0 : counts.getOrDefault(current, 0);
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            int cid = e.getKey(), c = e.getValue();
            if (cid == root || afFailed.containsKey(cid)) continue;
            if (c > bestCount || (c == bestCount && cid == current)) { best = cid; bestCount = c; }
        }
        if (bestCount > 0 && bestCount == here) best = current;
        int target = bestCount > 0 ? best : root;
        if (target == current) {
            afReport("staying in " + chanName(current) + " ("
                    + (bestCount > 0 ? (bestCount == 1 ? "1 person" : bestCount + " people") + " here, the most of any channel"
                    : "nobody is in another channel") + "); " + seen);
            return;
        }
        if (afFailed.containsKey(target)) {
            afReport("can't move: " + chanName(target) + " refused the bot a moment ago; " + seen);
            return;
        }
        String why = bestCount > 0 ? bestCount + (bestCount == 1 ? " person" : " people") + " there"
                : "nobody is in a channel";
        pf.log("Auto-follow: moving from " + (current > 0 ? chanName(current) : "no channel") + " to " + chanName(target)
                + " (" + why + "); " + seen);
        afLastReport = "";
        afPendingCid = target;
        afPendingAt = now;
        afJoinCmd = tt.doJoinChannelByID(target, target == root ? "" : cfg.channelPassword);
        if (afJoinCmd <= 0) afJoinFailed("the join wasn't sent");
    }

    /** Python _find_user_by_name: [uid, name] for one clear match (exact nickname or
     *  username first, else one partial match), or [null, list of names]. */
    private Object[] findUser(String name) {
        String target = name.trim().toLowerCase(Locale.ROOT);
        List<Object[]> exact = new ArrayList<>(), part = new ArrayList<>();
        try {
            IntPtr n = new IntPtr();
            if (tt.getServerUsers(null, n) && n.value > 0) {
                User[] users = new User[n.value];
                for (int i = 0; i < users.length; i++) users[i] = new User();
                if (tt.getServerUsers(users, n)) {
                    int me = tt.getMyUserID();
                    for (int i = 0; i < Math.min(n.value, users.length); i++) {
                        User u = users[i];
                        if (u == null || u.nUserID == 0 || u.nUserID == me) continue;
                        String nick = u.szNickname == null ? "" : u.szNickname.trim();
                        String un = u.szUsername == null ? "" : u.szUsername.trim();
                        String display = !nick.isEmpty() ? nick : (!un.isEmpty() ? un : "User " + u.nUserID);
                        String nl = nick.toLowerCase(Locale.ROOT), ul = un.toLowerCase(Locale.ROOT);
                        if (nl.equals(target) || ul.equals(target)) exact.add(new Object[]{u.nUserID, display});
                        else if (nl.contains(target) || ul.contains(target)) part.add(new Object[]{u.nUserID, display});
                    }
                }
            }
        } catch (Throwable e) {
            pf.log("findUser error: " + e);
        }
        if (!exact.isEmpty()) return exact.get(0);
        if (part.size() == 1) return part.get(0);
        List<String> names = new ArrayList<>();
        for (Object[] o : part) names.add((String) o[1]);
        return new Object[]{null, names};
    }

    // ------------------------------------------------------------------ timers

    private void after(long ms, Runnable r) { timers.add(new Object[]{System.currentTimeMillis() + ms, r}); }

    private void runTimers(long now) {
        if (timers.isEmpty()) return;
        List<Runnable> due = new ArrayList<>();
        for (java.util.Iterator<Object[]> it = timers.iterator(); it.hasNext(); ) {
            Object[] t = it.next();
            if ((Long) t[0] <= now) { due.add((Runnable) t[1]); it.remove(); }
        }
        for (Runnable r : due) {
            try { r.run(); } catch (Throwable e) { pf.log("Timer error: " + e); }
        }
    }

    static String changelogText() {
        return "Parekoy Android " + VERSION + "\nWhat's New\n\n"
                + "New in 1.9.29: stopping cancels a song lookup in progress; slow server logins and channel joins time out clearly; playlist and saved settings are more reliable.\n\n"
                + "New in 1.9.28: xn <search or XNXX URL> and ph <search or Pornhub URL> search and play adult videos from private messages; nn and bb move through the results. DJ mode shows Parekoy radio and the DJ name in status, not the track title.\n\n"
                + "New in 1.9.13: Guess the Song has 20-second rounds, session-wide no-repeat, a scoreboard and a 10-point win. Gemini mute/voice selection and text voice commands. DJ uses local-time genre slots, no-repeat tracks, encrypted recorded cues, and eight randomized ordered talk-show topics per DJ.\n\n"
                + "New in 1.9.8: ch shows What's New and recent changes, newest first, with a pause between entries; h now shows only the command list\n\n"
                + "New in 1.9.7: p <song> plays that song now again; p alone still resumes or restarts the current song. A message starting with a space is not a song request. Equalizer bands are named for TalkBack with current gain\n\n"
                + "New in 1.9.6: the bot's phone can back up everything (servers, equalizer, playlists, language and all settings) in More options, Backup and Restore. The backup is a file in the Parekoy folder that stays after an uninstall, and Restore puts it back\n\n"
                + "New in 1.9.3: on phones with little memory (Android Go, or 3 GB or less, such as the realme C30s) Parekoy uses much less memory per playing bot, so Android no longer closes it with many bots running. Other phones keep the same sound as before\n\n"
                + "New in 1.9.3: on a phone with 4 GB or less, the app says when it opens how many bots the phone can run at the same time, and starting more than that gives a short note\n\n"
                + "New in 1.9.3: the crash on Android 15 after an update from inside the app is fixed, and the log line about the phone closing Parekoy now always says how many bots were running\n\n"
                + "New in 1.9.1: languages are now files you add. English is built in; put a translation file (fa.txt, es.txt and so on) in the language folder inside the Parekoy folder, using template.txt there as the start. The owner picks it in More options, Language (the app), and in Edit server, Bot language, or with cl (the bot). Anything a file doesn't translate stays English\n\n"
                + "New in 1.9.1: cm sends my replies to requests made by private message to the channel (cm on, cm off); cn <name> changes my nickname; bm <message> sends a broadcast to the whole server; setmotd <text> sets the welcome message; cl picks the language for my messages. All admin only, and saved for the server\n\n"
                + "New in 1.9.1: the status message (st) and channel messages can also be set in the app's Edit server\n\n"
                + "New in 1.9.1: Update yt-dlp in More options can use the Nightly channel, with the newest fixes every day, for when YouTube songs stop playing; Stable stays the default\n\n"
                + "New in 1.9.1: Filo videos that didn't play now play (the bot uses the stream Filo's own player uses), and the ffmpeg crash when a song ends (Assertion best_input) is fixed\n\n"
                + "New in 1.9.1: the app's updates come from Parekoy's GitHub releases, and the download's progress is spoken every 10 percent\n\n"
                + "New in 1.9: fl searches and plays Filo videos (ifilo.net); nn and bb go through the results, and a Filo link plays too (filo works too)\n\n"
                + "New in 1.9: ffmpeg, the music decoder, no longer crashes each time a song ends or stops (seen on some Samsung phones). It never stopped the music, but it filled the crash reports\n\n"
                + "New in 1.8.1: fixes the crash right after a Gemini voice chat (gm) starts with no music playing. ah plays the Ahangify songs that failed with \"Ahangify has no file for this song (404)\": the bot now asks Ahangify for the song the way its own player does, with your account. If a copy can't play, it tries up to 3 copies with the same name and says how many it tried. If Ahangify still fails, send ahangify_debug.log from the Parekoy folder\n\n"
                + "New in 1.8: gm starts a voice chat with Gemini, Google's AI, right in this channel: everyone here can talk to it and hear its answers, and the music goes down while it's on. gm stop ends it. The bot's owner adds a Google AI (Gemini) API key in the app first (More options, Gemini API key)\n\n"
                + "New in 1.7: ap now searches and plays Aparat videos, like YouTube; Aparat Music songs moved to apm. ah plays Ahangify songs that used to fail with \"isn't on Ahangify any more\", and says the real reason when a song can't play\n\n"
                + "New in 1.6.1: the static (crackle) that 1.6 added to the music is fixed. If the sound is ever wrong, send parekoy_audio.log from the Parekoy folder: it notes the sound every 10 seconds\n\n"
                + "New in 1.6: cleaner, fuller sound, above all with the equalizer: every preset re-tuned and kept as loud as Flat, a smoother Dolby Atmos-style preset (an effect, not real Atmos), and no more crackle or crunch at v70 to v100\n\n"
                + "New in 1.5.1: no more silence with a short crossfade (xf 0 to 3); a slow or broken new song never fades the music out; t shows the right time during a fade\n\n"
                + "New in 1.5: anything that starts a new song or station (p, u, ap, ah, rf, nn, bb, n, b, s...) never stops the music: the song playing keeps going until the new one is ready, then fades out as the new one fades in, over your crossfade time (xf)\n\n";
    }

    static String helpText() {
        return "Parekoy Android " + VERSION + "\n"
                + "p <song> - play a song now (links too); p alone resumes or restarts the current song\n"
                + "p <song or YouTube link> - play it now (empties the queue; nn and bb go through the search results); a search with \"live\" plays a live stream\n"
                + "p alone - resume if paused, or start the song that's playing again\n"
                + "x - pause or resume\n"
                + "u <link> - play any link: YouTube, radio stream, audio file, other sites. A YouTube playlist link asks: play, add to a playlist or save as new. When it ends, the queue comes back and the song it cut off goes on where it stopped\n"
                + "q <song> - add to the end of the queue (the song that's playing is number 1); q alone shows the queue\n"
                + "pn <song or link> - play next: puts it at the top of the queue, right after the song that's playing (a playlist link goes in as a block, in order; with nothing playing, it plays now)\n"
                + "pq - play the queue; pq <number> plays that song in the queue\n"
                + "qd <number> - remove a song from the queue\n"
                + "m 2/3/4 - play once / repeat one / repeat all; m alone shows the mode\n"
                + "sh - shuffle on or off\n"
                + "xf <seconds> - crossfade between songs (10 by default, 0 turns it off); xf alone shows it. It's also how long a new song or station takes to blend in over the one playing (0: a quick 0.3-second fade)\n"
                + "n - next song in the queue (like s; with nothing left and autoplay on, autoplay picks one)\n"
                + "b - back to the song that played before; n then comes back to the song you left\n"
                + "nn - next search result (empties the queue; with radio on: the next station)\n"
                + "bb - back one search result (with radio on: the station before)\n"
                + "s - stop this song: it leaves the queue and the next one plays (after x it loads paused, until x)\n"
                + "ss - stop and empty the queue\n"
                + "ytm - YouTube Music: searches and autoplay play official Topic songs only (saved for this server)\n"
                + "yt - back to regular YouTube searches\n"
                + "un - autoplay on or off: when the queue runs out, keeps playing YouTube's suggestions for the song, by different artists\n"
                + "rf <station> - play an FM radio station, e.g. rf wish 107.5\n"
                + "dl - upload the song that's playing to this channel's files as an MP3\n"
                + "fw - I follow you to whatever channel you go to; fw <name> follows someone else; fw off stops\n"
                + "Auto follow: when the server's Channel box is empty, I go to the channel with the most people (fw comes first)\n"
                + "il <search or bilibili.tv link> - play from Bilibili.tv; nn plays the next result (bili works too)\n"
                + "ap <search or Aparat link> - search and play Aparat videos, like YouTube (Persian or English words); nn and bb go through the results (aparat works too)\n"
                + "apm <search or Aparat Music link> - search and play songs from Aparat Music; nn and bb go through the results (aparatmusic works too)\n"
                + "fl <search or Filo link> - search and play Filo videos (ifilo.net; Persian or English words); nn and bb go through the results (filo works too)\n"
                + "sc <search or SoundCloud link> - search and play SoundCloud tracks; nn and bb go through the results (soundcloud works too)\n"
                + "dm <search or Dailymotion link> - search and play Dailymotion videos; nn and bb go through the results (dailymotion works too)\n"
                + "ah <search or Ahangify link> - play full songs from Ahangify (needs an Ahangify account on the phone: More options, Ahangify account); nn and bb go through the results (ahangify works too)\n"
                + "pl - list playlists; pl <number> plays one\n"
                + "ad - add the song that's playing to a playlist\n"
                + "pln <name> - make a new playlist\n"
                + "del - remove a song from a playlist\n"
                + "glp - send a playlist file to the channel\n"
                + "dlp - download a playlist as a zip of MP3s or MP4s and upload it to the channel\n"
                + "wp - download a Wattpad story as TXT or EPUB, by email, Telegram or upload to this channel (cancel stops it)\n"
                + "ly <title> - get lyrics as a TXT file, by upload to this channel, email or Telegram (Song by Artist or Artist - Song works best; ly alone uses your last song request; cancel stops it)\n"
                + "ai <question> - ask the AI\n"
                + "gm - talk to Gemini by voice in this channel: everyone in the channel is heard and Gemini answers out loud (in your language); the music goes down while it's on. gm stop ends it (anyone in the channel can); it also ends after 2 minutes with nobody talking, or when everyone leaves. gemini and gemini stop work too. Needs the owner's Gemini API key in the app (More options, Gemini API key): a free key from aistudio.google.com works but has limits, and Google may charge for use beyond the free allowance. Gemini isn't offered in some countries (Iran, for example) without a VPN\n"
                + "v <0-250> - volume; v alone shows it\n"
                + "np - what's playing\n"
                + "2 to 10 - request that many songs at once (2 Double, 3 Triple, 4 Quad): just you, or a shared playlist where everyone in this channel takes turns (skip passes)\n"
                + "ded or ded <name> - dedicate a song to someone, with a message that's sent when it plays\n"
                + "j <seconds> - jump to that point in the song, e.g. j 90 goes to 1:30\n"
                + "+ or +<seconds> - skip ahead (15 seconds by default); - or -<seconds> goes back\n"
                + "t - where the song is and how long it is\n"
                + "ct - the title of the song that's playing\n"
                + "oras or c - say the time now (needs a voice pack in Parekoy/Bot Clock)\n"
                + "pm <name> <message> - send someone a private message; if they're offline, they get it when they log in\n"
                + "lc - lock your channel: anyone who walks in is sent back and you answer 1/Y or 2/N\n"
                + "ulc - unlock your channel (the owner or an admin)\n"
                + "tl <name> - hand your channel lock to someone in the channel\n"
                + "Admins only (the server's Bot admins box):\n"
                + "st <text> - set the bot's status; st alone clears it (no status while nothing plays). It shows in the app's Edit server too\n"
                + "cm - channel messages: cm on sends my replies to requests made by private message to the channel instead (song requests, queued and coming-up notes, now playing, search results); cm off goes back to private messages (the default). Errors, help, pm, playlists, AI chats, menus and admin replies always stay private. Saved for this server\n"
                + "cn <name> - change the bot's nickname now; cn alone goes back to Parekoy. Saved for this server\n"
                + "bm <message> - send a broadcast message to the whole server (the bot's account needs the broadcast right)\n"
                + "setmotd <text> - set the MOTD, the greeting for people who come in; setmotd off turns it off; setmotd alone shows it. Saved for this server\n"
                + "cl - list the languages for the bot's messages; cl <number or name> picks one (English, or a translation file in the Parekoy language folder). Saved for this server\n"
                + "lock - lock the bot to admins only (type lock again, or unlock, to unlock)\n"
                + "unlock - unlock the bot\n"
                + "jail <name> <minutes> [reason] - put someone in the jail channel\n"
                + "unjail <name> [reason] - let someone out of jail early\n"
                + "jailtime <name> <+/-minutes> <reason> - add or take away jail time\n"
                + "jailed - who's in jail and for how long\n"
                + "filter - how many banned words were loaded and from where (filter reload reads the file again)\n"
                + "br - bring the people in other channels to your channel (one channel: at once; more: pick one or move all). bring, rb and rootmove work too\n"
                + "rv - move you to where the people are (one channel: at once; more: pick one)\n"
                + "k <off/1/5/30/60> - say the time every 1, 5, 30 or 60 minutes; k alone shows it (saved for this server)\n"
                + "tm - list the voice packs in Parekoy/Bot Clock; tm <number> or tm1, tm2... picks one; tmm goes back to Time\n"
                + "gltt - upload a .tt file for this server and your account to this channel's files (deleted after 3 minutes)\n"
                + "rs - restart the bot (asks for a delay and a reason, then reconnects; the song pauses and goes on where it stopped)\n"
                + "qq - quit: the bot stops, and 2 seconds later the app closes with every server (quit, qt and exit work too)\n"
                + "gl - get the link of what's playing (YouTube page, radio stream or Bilibili page)\n"
                + "cr - credits\n"
                + "ch or changes - show what's new and recent changes\n"
                + "Type ch to see what's new\n"
                + "gs - start Guess the Song; gs score shows standings; gs stop ends the game\n"
                + "dj - start/show the device-local DJ slot; dj stop ends the set\n"
                + "gm mute/unmute - mute or resume Gemini listening\n"
                + "gm voice <name> - choose Gemini's voice; gm voice shows options";
    }

    private void djCommand(String arg, Replier reply) {
        String a=arg==null?"":arg.trim().toLowerCase(Locale.ROOT);
        if("stop".equals(a)) { stopDj(reply, "DJ mode stopped."); return; }
        if(!a.isEmpty() && !"start".equals(a)) { reply.say("Usage: dj to start/show the scheduled set, or dj stop to end it."); return; }
        if(dj.active()) { reply.say("DJ mode is on: " + dj.slot().name + " on " + dj.slot().showTitle + ". " + dj.slot().genre + ". " + dj.playedTrackCount() + " tracks played this session."); return; }
        djSavedRepeatMode=true; djPreviousRepeatMode=pmMode; djSavedQueue=new ArrayList<>(queue); djSavedForward=new ArrayDeque<>(forward); djSavedPmIndex=pmIndex;
        pmMode=2; djNoCandidatePasses=0; djLastSlot="";
        djGeneration=dj.start(localHour()); djChosenTopic=-2;
        // DjSession has per-run state; its rotation guard is owned by the bot and survives stop/start.
        djChosenTopic=dj.pickTopic(pf.djTopicCount(dj.slot().assetKey));
        if(djChosenTopic>=0) dj.selectTopic(djChosenTopic);
        djSharedPlayed.clear(); djStationIdPending=true; djTopicStingerPlayed=false; djSharedCueJustPlayed=false; djPendingTopicPart=-1;
        // Keep the recent song history across stop/start so restarting DJ mode can't replay the same set.
        refreshStatus();
        reply.say("Starting " + dj.slot().name + " on " + dj.slot().showTitle + ". " + dj.slot().genre + " set.");
        announceDjIntro(dj.slot());
        fetchDjSet(djGeneration,0);
    }

    private static int localHour() { return java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY); }

    private void djTick() {
        if(!dj.active()) return;
        java.util.Calendar c=java.util.Calendar.getInstance(); int hour=c.get(java.util.Calendar.HOUR_OF_DAY);
        long before=djGeneration;
        djGeneration=dj.switchSlot(hour);
        if(djGeneration!=before) {
            djCueActive=false; djAfterCueNext=false; djTopicStingerPlayed=false; djPendingTopicPart=-1; djSharedCueJustPlayed=false;
            DjSchedule.Slot slot=dj.slot(); djChosenTopic=dj.pickTopic(pf.djTopicCount(slot.assetKey)); if(djChosenTopic>=0) dj.selectTopic(djChosenTopic); djNoCandidatePasses=0;
            player.stop(); current=null; loading=null; loadSeq++; pmClear();
            refreshStatus();
            announceDjIntro(slot); fetchDjSet(djGeneration,0);
        }
        int mins=c.get(java.util.Calendar.MINUTE);
        int end=(dj.slot().startHour+3)%24;
        if(hour==((end+23)%24) && mins>=55 && dj.signoffNeeded()) announceDjSignoff();
    }

    private void waitDjCueThenContinue(long token) {
        if(!dj.active() || token!=djGeneration) return;
        if(player.voiceBusyNow()) { after(80, () -> waitDjCueThenContinue(token)); return; }
        djCueActive=false;
        if(djSharedCueJustPlayed) { announceDjBreak(); return; }
        if(djAfterCueNext) { djAfterCueNext=false; advance(); }
    }

    private void announceDjIntro(DjSchedule.Slot slot) {
        if(!dj.active() || slot==null || !dj.introNeeded()) return; dj.markIntro(); announceDjCue(slot.assetKey,"intro",-1);
    }
    private void waitDjIntroThenContinue(long token) {
        if(!dj.active() || token!=djGeneration) return;
        if(player.voiceBusyNow()) { after(80, () -> waitDjIntroThenContinue(token)); return; }
        djCueActive=false;
        if(djStationIdPending) { djStationIdPending=false; playRandomStationCue("station_ids",token,false); return; }
        dj.introPlaybackComplete();
        Track first=dj.takeFirstTrackIfReady();
        if(first!=null) { pmIndex=queue.indexOf(first); pf.log("DJ intro complete; starting staged track: "+first.title); playItem(first,null,false); }
        else pf.log("DJ intro complete; waiting for first candidate search result");
    }
    private void announceDjBreak() {
        DjSchedule.Slot slot=dj.slot(); if(slot==null) return;
        final long token=djGeneration; final int slotStart=slot.startHour;
        if(!djSharedCueJustPlayed && (dj.totalCompleted()==10 || (dj.totalCompleted()>0 && dj.totalCompleted()%5==0))) {
            String kind=dj.totalCompleted()==10?"station_ids":"stingers"; playRandomStationCue(kind,token,true); return;
        }
        djSharedCueJustPlayed=false;
        int topicCount=pf.djTopicCount(slot.assetKey);
        if(djChosenTopic==-2) { djChosenTopic=dj.pickTopic(topicCount); if(djChosenTopic>=0) dj.selectTopic(djChosenTopic); pf.log("DJ topic chosen for "+slot.name+": "+djChosenTopic+" of "+topicCount); }
        int topic=djChosenTopic;
        int part=dj.topicPartsPlayed();
        pf.log("DJ break state: completed="+dj.totalCompleted()+", topic="+topic+", part="+part+", topicParts="+(topic<0?0:pf.djTopicPartCount(slot.assetKey,topic)));
        if(topic<0 || part>=pf.djTopicPartCount(slot.assetKey,topic)) {
            dj.setTopicIndex(-1); int n=dj.nextBreakIndex();
            if(n>=0) announceDjCue(slot.assetKey,"breaks",n); else { djAfterCueNext=false; advance(); }
            return;
        }
        if(!djTopicStingerPlayed) { djTopicStingerPlayed=true; djPendingTopicPart=part; playRandomStationCue("stingers",token,true); return; }
        djTopicStingerPlayed=false; djPendingTopicPart=-1;
        searches.submit(() -> {
            short[] pcm=null; try { pcm=pf.djTopicCue(slot.assetKey,topic,part); } catch(Throwable ignored) { }
            if(pcm!=null && pcm.length>0) { short[] ready=pcm; post(() -> { if(dj.active()&&token==djGeneration&&dj.slot()!=null&&dj.slot().startHour==slotStart) { dj.nextTopicPart(); djCueActive=true; player.say(ready); waitDjCueThenContinue(token); } }); }
            else { post(() -> { if(dj.active()&&token==djGeneration&&dj.slot()!=null&&dj.slot().startHour==slotStart) { dj.nextTopicPart(); int n=dj.nextBreakIndex(); if(n>=0) announceDjCue(slot.assetKey,"breaks",n); else { djAfterCueNext=false; advance(); } } }); }
        });
    }
    private void announceDjSignoff() { DjSchedule.Slot slot=dj.slot(); if(slot==null || !dj.signoffNeeded()) return; dj.markSignoff(); announceDjCue(slot.assetKey,"signoff",-1); }

    private final Object djClipLock=new Object();
    private volatile long djClipGeneration;
    private volatile boolean djCueActive;
    private boolean djAfterCueNext;
    private int djChosenTopic=-2;
    private final Set<String> djSharedPlayed=new java.util.HashSet<>();
    private boolean djStationIdPending;
    private boolean djSharedCueJustPlayed;
    private boolean djTopicStingerPlayed;
    private int djPendingTopicPart=-1;
    private void playRandomStationCue(String kind,long token,boolean thenTopic) {
        int count=pf.djSharedCueCount(kind); if(count<=0) { if(thenTopic) { djSharedCueJustPlayed=true; announceDjBreak(); } else waitDjIntroThenContinue(token); return; }
        java.util.ArrayList<Integer> choices=new java.util.ArrayList<>();
        for(int i=0;i<count;i++) if(!djSharedPlayed.contains(kind+":"+i)) choices.add(i);
        if(choices.isEmpty()) { for(int i=0;i<count;i++) choices.add(i); }
        int ix=choices.get(djRandom.nextInt(choices.size())); djSharedPlayed.add(kind+":"+ix);
        searches.submit(() -> { short[] pcm=pf.djSharedCue(kind,ix); post(() -> {
            if(!dj.active() || token!=djGeneration) return;
            if(pcm==null || pcm.length==0) { if(thenTopic) { djSharedCueJustPlayed=true; announceDjBreak(); } else waitDjIntroThenContinue(token); return; }
            djCueActive=true; player.say(pcm); if(thenTopic) { djSharedCueJustPlayed=true; waitDjCueThenContinue(token); } else waitDjIntroThenContinue(token);
        }); });
    }
    private void announceDjCue(String djName,String kind,int index) {
        final long token=djGeneration; final String slotKey=djName; final int slotStart=dj.slot()==null?-1:dj.slot().startHour;
        searches.submit(() -> {
            short[] pcm=pf.djCue(slotKey,kind,index);
            post(() -> {
                if(!dj.active() || token!=djGeneration || dj.slot()==null || dj.slot().startHour!=slotStart || !dj.slot().assetKey.equals(slotKey)) return;
                if(pcm==null || pcm.length==0) {
                    if("intro".equals(kind)) waitDjIntroThenContinue(token);
                    else if("breaks".equals(kind) && djAfterCueNext) { djAfterCueNext=false; advance(); }
                    return;
                }
                djCueActive=true; player.say(pcm);
                if("intro".equals(kind)) waitDjIntroThenContinue(token);
                if("breaks".equals(kind)) waitDjCueThenContinue(token);
            });
        });
    }

    private void fetchDjSet(long generation,int attempt) {
        if(!dj.active() || generation!=djGeneration) return;
        DjSchedule.Slot slot=dj.slot();
        if(slot==null) return;
        int n=Math.min(100,30+attempt*20);
        searches.submit(() -> {
            List<YouTube.MixEntry> results=null; String error="";
            try {
                results=new ArrayList<>(YouTube.searchList(pf,slot.searchQuery()+" official audio lyrics single song",n));
                // 2.0: a second query for the same slot, so a thin genre has more to draw on.
                String alt=DjSchedule.altSearchQuery(slot);
                if(!alt.isEmpty()) {
                    try { results.addAll(YouTube.searchList(pf,alt,n)); }
                    catch(Throwable e2) { pf.log("DJ second search for "+slot.name+" failed: "+(e2.getMessage()==null?e2.toString():e2.getMessage())); }
                }
            }
            catch(Throwable e) { error=e.getMessage()==null?e.toString():e.getMessage(); }
            final List<YouTube.MixEntry> found=results; final String why=error;
            post(() -> {
                if(!dj.active() || generation!=djGeneration || dj.slot()!=slot) return;
                if(found==null || found.isEmpty()) { pf.log("DJ search failed for "+slot.name+": "+why); djNoCandidatePasses++; if(djNoCandidatePasses<4) fetchDjSet(generation,attempt+1); else stopDj(null,"DJ set stopped: no songs found in the "+slot.genre+" slot."); return; }
                List<YouTube.MixEntry> accepted=new ArrayList<>();
                List<YouTube.MixEntry> sameGenre=new ArrayList<>();
                List<YouTube.MixEntry> repeat=new ArrayList<>();
                List<YouTube.MixEntry> oldest=new ArrayList<>();
                int genreOk=0, titleOk=0;
                for(YouTube.MixEntry e:found) {
                    if(e!=null && DjSchedule.matchesGenre(slot,e.title,e.channel)) genreOk++;
                    if(e!=null && e.id!=null && e.id.matches("[\\w-]{11}") && e.duration>=60 && e.duration<=420
                            && (e.title+" "+e.channel).toLowerCase(Locale.ROOT).matches("(?s).*(lyrics|lyric video|official audio|audio track|topic|audio).*")) titleOk++;
                    if(!DjSchedule.safeCandidate(e)) continue;
                    if(dj.played(e)) continue;                  // 1.9.32: never twice in one set
                    if(djRotation.contains(e)) {
                        // 2.0: a track played inside the repeat window is not a candidate at all;
                        // only one old enough to have fallen out of the window may be reused.
                        if(!djRotation.recent(e, DJ_REPEAT_WINDOW_MS)) repeat.add(e);
                        else oldest.add(e);   // 2.1: kept for the never-stop tier below
                        continue;
                    }
                    if(DjSchedule.matchesGenre(slot,e.title,e.channel)) accepted.add(e);
                    else sameGenre.add(e);
                }
                pf.log("DJ candidates for "+slot.name+": search="+found.size()+", genreMatch="+genreOk+", audioTitleMatch="+titleOk+", strictUnused="+accepted.size()+", sameGenreUnused="+sameGenre.size()+", repeatable="+repeat.size()+", inWindow="+oldest.size()+", repeatWindowH="+(DJ_REPEAT_WINDOW_MS/3600000L));
                // 1.9.32: a slot used to stop with nothing rather than relax its genre keyword. These
                // tracks came from the slot's own genre search, so they ARE the genre it has; the
                // keyword was a second, stricter guess at the same thing and it emptied whole slots.
                if(accepted.isEmpty() && !sameGenre.isEmpty()) {
                    pf.log("DJ: no title keyword for "+slot.genre+"; playing the slot's own search results");
                    accepted.addAll(sameGenre);
                }
                if(accepted.isEmpty() && !repeat.isEmpty()) {
                    pf.log("DJ: nothing fresh in "+slot.genre+" outside the "+(DJ_REPEAT_WINDOW_MS/3600000L)+"h repeat window; reusing the oldest of them rather than silence");
                    accepted.addAll(repeat);
                }
                boolean byAge=false;
                if(accepted.isEmpty() && !oldest.isEmpty()) {
                    // 2.1: the set never goes quiet for lack of material. Everything this slot found
                    // is still inside the repeat window, so continue with the track that has waited
                    // longest. Ordered, not shuffled, so "least recently played" is what actually plays.
                    oldest.sort(java.util.Comparator.comparingLong(djRotation::lastPlayed));
                    accepted.addAll(oldest);
                    byAge=true;
                    pf.log("DJ: every "+slot.genre+" track is inside the repeat window; continuing with the least recently played rather than stopping");
                }
                if(accepted.isEmpty()) { djNoCandidatePasses++; if(djNoCandidatePasses<4) fetchDjSet(generation,attempt+1); else { pf.log("DJ: zero genre-approved unused tracks for "+slot.name+" ("+slot.genre+"); stopping rather than relaxing the genre gate"); stopDj(null,"DJ set stopped: no fresh songs found in the "+slot.genre+" genre. I will not play a different genre."); } return; }
                djNoCandidatePasses=0;
                int limit=Math.min(DJ_SET_SIZE,accepted.size());
                List<YouTube.MixEntry> picked=new ArrayList<>();
                Collections.shuffle(accepted,djRandom);
                if(byAge) accepted.sort(java.util.Comparator.comparingLong(djRotation::lastPlayed));
                Set<String> pickedIds = new java.util.HashSet<>(), pickedTitles = new java.util.HashSet<>();
                for (YouTube.MixEntry e : accepted) {
                    if (picked.size() >= limit) break;
                    if (pickedIds.contains(e.id) || SongKey.matches(e.title, e.channel, pickedTitles)) continue;
                    picked.add(e);
                    pickedIds.add(e.id);
                    pickedTitles.addAll(SongKey.keys(e.title, e.channel));
                }
                if(picked.isEmpty()) { pf.log("DJ: no additional unused "+slot.genre+" tracks remain in this result page; retrying only this genre"); fetchDjSet(generation,attempt+1); return; }
                pmClear();
                // Mark every queued pick in the session before it can be played, so later searches can't repeat it.
                for(YouTube.MixEntry e:picked) { djRotation.remember(e); Track q=Track.request("https://www.youtube.com/watch?v="+e.id,"DJ "+slot.name); q.title=e.title; q.keepTitle=true; q.djGameToken=generation; q.viaQueue=true; queue.add(q); }
                pmMode=4; // DJ queue is a forward set, not repeat-once; retain the current slot across tracks.
                pmIndex=-1;
                Track first=queue.isEmpty()?null:queue.get(0);
                if(first!=null) {
                    pf.log("DJ queue ready: "+picked.size()+" candidate(s), first="+first.title+", introComplete="+dj.introComplete());
                    if(!dj.introComplete()) {
                        dj.stageFirstTrack(first);
                        if(dj.introNeeded()) announceDjIntro(slot);
                    } else {
                        Track start=upNext();
                        if(start!=null) playItem(start,null,false);
                    }
                }
            });
        });
    }

    private boolean djPlayedForSession(YouTube.MixEntry e) { return djRotation.contains(e); }

    private boolean djCandidateAllowed(DjSchedule.Slot slot,YouTube.MixEntry e) {
        return DjSchedule.candidateAllowed(slot,e) && !djRotation.contains(e);
    }

    private void startDjTrack(YouTube.MixEntry e,DjSchedule.Slot slot,long generation) {
        if(!dj.active() || generation!=djGeneration || dj.slot()!=slot) return;
        Track req=Track.request("https://www.youtube.com/watch?v="+e.id,"DJ "+slot.name); req.title=e.title; req.keepTitle=true;
        req.djGameToken=generation; req.announce="";
        djRotation.remember(e);
        pmPlayNow(req); loadStartedAt=System.currentTimeMillis(); playItem(req,null,false);
    }

    private void stopDj(Replier reply,String message) {
        if(!dj.active()) { if(reply!=null) reply.say("DJ mode is not running."); return; }
        dj.stop(); djChosenTopic=-2; djCueActive=false;
        if(current!=null && current.djGameToken!=0) { player.stop(); current=null; loading=null; loadSeq++; pmClear(); }
        queue.clear(); if(djSavedQueue!=null) queue.addAll(djSavedQueue);
        forward.clear(); if(djSavedForward!=null) forward.addAll(djSavedForward);
        pmIndex=djSavedPmIndex; pmMode=djPreviousRepeatMode; djSavedQueue=null; djSavedForward=null; djSavedRepeatMode=false;
        refreshStatus(); if(reply!=null) reply.say(message); else if(inChannel) sendChannel(message);
    }
    private void guessSongCommand(String arg, String nick, Replier reply) {
        String a = arg == null ? "" : arg.trim();
        if (a.equalsIgnoreCase("stop")) {
            if (!guessSong.active()) { reply.say("Guess the Song isn't running."); return; }
            stopGuessSong("Guess the Song stopped. " + guessSong.scoreboard(), reply); return;
        }
        if (a.equalsIgnoreCase("score")) { reply.say(guessSong.scoreboard()); return; }
        if (!a.isEmpty() && !a.equalsIgnoreCase("start")) { reply.say("Usage: gs to start Guess the Song, gs score for standings, or gs stop to end it."); return; }
        if (guessSong.active()) { reply.say("Guess the Song is already running. " + guessSong.scoreboard()); return; }
        guessSessionGeneration = guessSong.start(); guessEndingToken = 0;
        reply.say("Guess the Song is starting. A fresh song will play for 20 seconds each round. Guess in the channel or by private message. First to 10 points wins. No song repeats during this game.");
        fetchGuessSongCandidates(guessSessionGeneration,0,nick);
    }

    private void fetchGuessSongCandidates(long generation, int attempt, String startedBy) {
        if (!guessSong.active() || generation != guessSessionGeneration) return;
        int count = attempt == 0 ? 25 : Math.min(100, 25 * (attempt + 1));
        searches.submit(() -> {
            List<YouTube.MixEntry> candidates = null;
            String error = "";
            try {
                candidates = YouTube.searchList(pf, attempt < 2 ? "OPM official audio" : "Filipino OPM hit songs", count);
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final List<YouTube.MixEntry> results = candidates;
            final String why = error;
            post(() -> {
                if (!guessSong.active() || generation != guessSessionGeneration) return;
                if (results == null || results.isEmpty()) {
                    pf.log("Guess the Song search failed: " + why);
                    if (attempt < 3) { fetchGuessSongCandidates(generation, attempt + 1, startedBy); return; }
                    stopGuessSong("Guess the Song couldn't find fresh songs. Try gs again later.", null);
                    return;
                }
                GuessSongGame.Round round = guessSong.choose(results, generation);
                if (round == null) {
                    if (attempt < 3) { fetchGuessSongCandidates(generation, attempt + 1, startedBy); return; }
                    stopGuessSong("No fresh songs were found. Guess the Song has ended rather than repeating a song.", null);
                    return;
                }
                startGuessRound(round);
            });
        });
    }

    private int guessPreviousRepeatMode = 2;
    private boolean guessSavedRepeatMode;
    private List<Track> guessSavedQueue;
    private ArrayDeque<Track> guessSavedForward;
    private int guessSavedPmIndex;

    private void startGuessRound(GuessSongGame.Round round) {
        if (!guessSong.active() || round == null || round.sessionGeneration != guessSessionGeneration) return;
        // A game round is a single play, independent of the user's repeat setting.
        // Save it once at session start and restore it when the game ends.
        if (!guessSavedRepeatMode) {
            guessPreviousRepeatMode = pmMode;
            guessSavedRepeatMode = true;
            guessSavedQueue = new ArrayList<>(queue);
            guessSavedForward = new ArrayDeque<>(forward);
            guessSavedPmIndex = pmIndex;
        }
        pmMode = 2;
        Track req = Track.request("https://www.youtube.com/watch?v=" + round.id, "Guess the Song");
        req.link = true;
        req.title = round.title;
        req.keepTitle = true;
        req.guessGameToken = round.generation;
        req.announce = "Guess the song!";
        loadSeq++;
        final int seq = loadSeq;
        loading = req;
        loadingReply = null;
        current = null;
        player.stop();
        pmPlayNow(req);
        playItem(req, null, false);
    }

    private void guessRoundTimeout(long token) {
        if (!guessSong.active()) return;
        GuessSongGame.Round round = guessSong.current();
        if (round == null || round.generation != token || guessEndingToken == token) return;
        Track playing = current;
        if (playing != null && playing.guessGameToken == token) {
            player.stop();
            current = null;
            loadSeq++;
            loading = null;
            loadingReply = null;
            pmClear();
        }
        endGuessRound(round, "Time is up. The song was " + round.title + ".", null, null);
    }

    private void endGuessRound(GuessSongGame.Round round, String message, String winner, Replier reply) {
        if (round == null || guessEndingToken == round.generation) return;
        guessEndingToken = round.generation;
        if (current != null && current.guessGameToken == round.generation) {
            player.stop(); current = null; loadSeq++; loading = null; loadingReply = null; pmClear();
        }
        if (reply != null) reply.say(message);
        else if (inChannel) sendChannel(message);
        guessSong.finishRound(guessSessionGeneration);
        String score = guessSong.scoreboard();
        if (reply != null) reply.say(score); else if (inChannel) sendChannel(score);
        if (winner != null && !winner.isEmpty()) {
            stopGuessSong(winner + " wins Guess the Song with 10 points! " + score, reply);
            return;
        }
        if (guessSong.active()) {
            if (reply != null) reply.say("Okay, next song.");
            else if (inChannel) sendChannel("Okay, next song.");
            fetchGuessSongCandidates(guessSessionGeneration, 0, "");
        }
    }

    private void stopGuessSong(String message, Replier reply) {
        guessSong.stop();
        if (current != null && current.guessGameToken != 0) {
            player.stop(); current = null; loadSeq++; loading = null; loadingReply = null; pmClear();
        }
        if (guessSavedRepeatMode) {
            pmMode = guessPreviousRepeatMode;
            if (current == null && loading == null) {
                queue.clear(); if (guessSavedQueue != null) queue.addAll(guessSavedQueue);
                forward.clear(); if (guessSavedForward != null) forward.addAll(guessSavedForward);
                pmIndex = guessSavedPmIndex;
            }
            guessSavedQueue = null; guessSavedForward = null; guessSavedRepeatMode = false;
            refreshStatus();
        }
        if (reply != null) reply.say(message);
        else if (inChannel) sendChannel(message);
    }

    private void replyToMessage(boolean priv, int uid, String message) {
        if (priv) sendPrivate(uid, message); else if (inChannel) sendChannel(message);
    }

    private void setAutoplay(boolean on) {
        autoplay = on;
        cfg.autoplay = on;
        pf.saveAutoplay(on);
        pf.log("Autoplay " + (on ? "on" : "off"));
        if (on) {
            if (current != null) prefetch();
        } else {
            autoNext = null;
            autoWaiting = false;
        }
    }

    // ------------------------------------------------------------------ playing

    /**
     * Plays a request: at once when its link was looked up ahead of time, else after
     * a lookup. announce: say "Getting..." first (only for p).
     */
    private void playItem(Track req, Replier reply, boolean announce) {
        if (reply != null) holdOnStart = false;   // a song someone asked for plays (0.16)
        xfItem = null;
        xfFrom = null;
        xfStarted = false;
        int seq = ++loadSeq;
        if (!autoWaiting || loadStartedAt == 0) loadStartedAt = System.currentTimeMillis();
        autoWaiting = false;
        loading = req;
        loadingReply = reply;
        if (req.resolved != null && req.resolved.isFresh()) {
            Track f = req.resolved;
            req.resolved = null;
            pf.log("Starting " + f.title + " (looked up ahead of time)");
            onResolved(seq, req, f, null);
            return;
        }
        req.resolved = null;
        if (req.resolving) {
            // Its lookup is already running; onPrefetched hands it over.
            req.waitSeq = seq;
            pf.log("Waiting for the lookup already running for " + req.title);
            return;
        }
        if (announce && reply != null) reply.say("\uD83D\uDD0E Getting " + req.title + "...");
        pf.log("Looking up: " + req.query);
        lookups.submit(() -> {
            Track found = null;
            String err = null;
            try {
                found = resolveRequest(req);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final Track f = found;
            final String e2 = err;
            post(() -> onResolved(seq, req, f, e2));
        });
    }

    /** Copies what the request knows onto the looked-up song (also for a crossfade). */
    private void prepareFound(Track req, Track found) {
        found.requestedBy = req.requestedBy;
        found.query = req.query;
        found.auto = req.auto;
        found.seed = req.seed;
        found.request = req;
        found.guessGameToken = req.guessGameToken;
        found.djGameToken = req.djGameToken;
        found.bili = req.bili;
        found.fromPlaylist = req.fromPlaylist;
        found.directRadio = req.directRadio || found.directRadio;
        found.link = req.link;
        found.source = req.source;
        if (Aparat.link(req.query) != null) found.source = Aparat.sourceOf(Aparat.link(req.query)); // 1.3
        if (Ahangify.songId(req.query) != null) found.source = "Ahangify";                         // 1.4
        if (Filo.link(req.query) != null) found.source = "Filo";                                    // 1.9
        if (req.announce != null) found.announce = req.announce;
        found.startAt = req.startAt;
        if (req.keepTitle && req.title != null && !req.title.isEmpty()) found.title = req.title; // 0.17
        if (req.title == null || req.title.isEmpty() || req.title.equals(req.query)) req.title = found.title;
    }

    private void onResolved(int seq, Track req, Track found, String err) {
        if (seq != loadSeq) return; // a newer p, n or s came in meanwhile
        if (found == null) {
            if (req.djGameToken != 0 && dj.active() && req.djGameToken==djGeneration) { loading=null; loadingReply=null; pf.log("DJ track failed, getting a fresh candidate: "+req.title); fetchDjSet(djGeneration,1); return; }
            if (ahOtherCopy(req, err)) return;   // 1.7
            if (Ahangify.SAME_FILE.equals(err) && ahFirstErr != null) err = ahFirstErr; // 1.8.1
            err = err + ahTriedNote(req, err) + ahNoCopyNote(req, err);               // 1.8.1
            pf.log("Could not play " + req.title + ": " + err);
            if (loadingReply != null) loadingReply.say("\u274C Could not play " + req.title + ": " + err);
            loading = null;
            loadingReply = null;
            afterFailure(req);
            return;
        }
        prepareFound(req, found);
        req.starts++;
        loading = found;
        found.startPaused = holdOnStart;
        pf.log("Found: " + found.title + (found.live ? " (live)" : "") + ", starting" + (holdOnStart ? " paused (s after x)" : ""));
        startFound(found);
    }

    /**
     * 1.5: every new song or station starts here. With something playing, the song on now plays on
     * at full volume while the new one opens, and the two blend over the crossfade time (xf; 0.3 s
     * when it's off) the moment the new one's audio is ready: no silence. Nothing playing, paused, or s after x: it starts
     * the normal way at once.
     */
    private void startFound(Track t) {
        Player.Session cur = player.current();
        if (cur != null && !t.startPaused && running && inChannel) {
            Player.Session q = player.blendTo(cur, t, player.blendSec());
            if (q != null) {
                blendSession = q;
                pf.log("Blend: opening " + t.title + " while " + cur.track.title + " plays on");
                return;
            }
        }
        blendSession = null;
        player.play(t);
    }

    /** 1.5: a song that was to blend in failed before it was heard: the song on now just plays on. */
    /** 1.5.1: the song blending in now (the bot already said Now Playing for it), the song it
     *  blends in over, and where its Now Playing went. */
    private Track blendTrack;
    private Player.Session blendFrom;
    private Replier blendReply;

    private void onBlendFailed(Player.Session in, String error) {
        if (in != blendSession) {
            // 1.5.1 fix: it broke off in the middle of its fade, after Now Playing: the song it was
            // fading in over comes back up (the player does that) and is the song on again.
            if (in.track == blendTrack && current == in.track) onBlendBrokeOff(in, error);
            return; // else a newer request replaced it
        }
        blendSession = null;
        Track t = in.track;
        Replier r = loadingReply;
        String why = error == null || error.isEmpty() ? "" : ": " + error;
        pf.log("Could not play " + t.title + why + " (the song on now plays on)");
        if (t.radio) {
            loading = null;
            loadingReply = null;
            Radio.Listing l = radioList;
            if (l != null && l.stations.size() > 1 && ++radioFails < 3) {
                pf.log("Radio: trying the next station");
                radioStep(1, r != null ? r : x -> { });
                return;
            }
            radioFails = 0;
            loadStartedAt = 0;
            if (r != null) r.say("\u274C Could not play " + t.title + why);
            refreshStatus();
            return;
        }
        Track req = t.request;
        if (req != null && !req.auto && req.starts < 2) {
            pf.log("Looking " + req.title + " up again for a fresh link");
            req.resolved = null;
            req.fresh = true;
            playItem(req, r, false);
            return;
        }
        if (r != null) r.say("\u274C Could not play " + t.title + why);
        loading = null;
        loadingReply = null;
        afterFailure(req != null ? req : t);
    }

    private void onBlendBrokeOff(Player.Session in, String error) {
        Track t = in.track;
        Replier r = blendReply;
        Player.Session back = blendFrom;
        blendTrack = null; blendFrom = null; blendReply = null;
        String why = error == null || error.isEmpty() ? "" : ": " + error;
        Player.Session on = player.current();
        if (back == null || on != back || back.isCancelled()) {
            // nothing to go back to (it was stopped meanwhile): like any song that stops partway
            pf.log("Blend: " + t.title + " stopped during its fade" + why + "; nothing to go back to");
            if (r != null) r.say("\u274C Could not keep playing " + t.title + why + ".");
            current = on != null ? on.track : null;
            refreshStatus();
            if (on == null) { loadStartedAt = System.currentTimeMillis(); advance(); }
            return;
        }
        Track old = back.track;
        current = old;
        // b's history: the song on again isn't "before" any more
        Track rr = replayRequest(old);
        Track last = history.peekLast();
        if (rr != null && last != null && last.query.equals(rr.query)) history.pollLast();
        lastStarted = old;
        lastWasYouTube = !old.radio && old.webpageUrl != null
                && (old.webpageUrl.contains("youtube.com") || old.webpageUrl.contains("youtu.be"));
        pf.log("Blend: " + t.title + " stopped during its fade" + why + "; back to " + old.title);
        String msg = "\u274C Could not keep playing " + t.title + why + ". " + old.title + " plays on.";
        if (r != null) r.say(msg); else sendChannel(msg);
        refreshStatus();
    }

    /** 1.5: n, b and s leave the song on playing until the next one blends in; if nothing is on
     *  its way any more (it failed, nothing left), it stops after a moment. */
    private void lingerTick(long now) {
        long lg = player.lingering(now);
        if (lg < 3000 || loading != null || autoWaiting || blendSession != null) return;
        pf.log("Nothing new came to blend in; stopping the song that was left playing");
        player.stop();
        refreshStatus();
    }

    /** Looks a request up: yt-dlp for songs and links, a plain stream check for a radio station
     *  saved in a playlist. */
    private Track resolveRequest(Track req) throws Exception {
        AdultVideo.Site adult = AdultVideo.siteFor(req.query);
        if (adult != null) return AdultVideo.resolve(pf, adult, req.query);
        if (req.source != null && (req.source.equals(AdultVideo.Site.XNXX.label) || req.source.equals(AdultVideo.Site.PORNHUB.label))) {
            AdultVideo.Site site = req.source.equals(AdultVideo.Site.XNXX.label) ? AdultVideo.Site.XNXX : AdultVideo.Site.PORNHUB;
            return AdultVideo.resolve(pf, site, req.query);
        }
        String apLink = Aparat.link(req.query);
        if (apLink != null && !req.directRadio) return Aparat.resolve(pf, apLink);   // 1.3: ap, and Aparat links in p, q, pn, u
        String flLink = Filo.link(req.query);
        if (flLink != null && !req.directRadio) return Filo.resolve(pf, flLink);     // 1.9: fl, and Filo links in p, q, pn, u
        if (Ahangify.songId(req.query) != null && !req.directRadio) return Ahangify.resolve(pf, req.query, ahSkipFor(req)); // 1.4: ah, and Ahangify links in p, q, pn
        if (req.directRadio) {
            Radio.Check chk = Radio.checkStream(req.query, 7000, 0);
            if (!chk.ok) throw new Exception("no working stream (" + chk.reason + ")");
            Track t = new Track();
            t.radio = true;
            t.live = true;
            t.title = req.title;
            t.station = req.title;
            t.webpageUrl = req.query;
            t.streamUrl = chk.url;
            t.userAgent = chk.ua;
            return t;
        }
        if (req.link) return resolveLink(req);
        if (!req.bili && !req.fromPlaylist && YouTube.wantsLive(req.query)) {
            // 0.20: words that ask for a live stream play one that's live now, in yt or ytm mode
            try {
                Track t = YouTube.liveSearch(pf, req.query);
                if (t != null) { pf.log("Live search: playing the live stream " + t.title); return t; }
                pf.log("Live search: no live stream fits \"" + req.query + "\"; using the normal search");
            } catch (Exception e) {
                pf.log("Live search failed (" + e.getMessage() + "); using the normal search");
            }
        }
        if (ytm && !req.bili && !req.query.matches("(?is)^(https?://|[a-z]+search\\d*:).*")) {
            // 0.17, Python ytm: search words go to YouTube Music, official Topic songs only
            List<YouTube.MixEntry> l = YouTube.ytmSearch(pf, req.query, 5);
            if (l.isEmpty()) throw new Exception("no official song found on YouTube Music");
            YouTube.MixEntry e = l.get(0);
            Track t = YouTube.resolve(pf, "https://www.youtube.com/watch?v=" + e.id, !req.fresh);
            t.title = e.title; // YouTube Music's \"Artist - Song\"
            return t;
        }
        try {
            return YouTube.resolve(pf, req.query, !req.fresh);
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            // bilibili.tv answers outside its regions with an empty play list, which yt-dlp
            // reports as a Python TypeError; say what it means
            if (req.bili && (m.contains("NoneType") || m.contains("\u7248\u6743\u5730\u533a\u53d7\u9650") || m.toLowerCase(Locale.ROOT).contains("region")))
                throw new Exception("Bilibili.tv won't play this video from this phone's location");
            throw e;
        }
    }

    /** Python do_queue: q <song> finds the song first (yt-dlp), then adds it to the end of the queue
     *  and tells you its number privately. It doesn't start playback when nothing is playing (pq
     *  does). q <YouTube playlist link> adds the whole playlist. No limit, no duplicate check. */
    private void addQueue(int uid, String nick, String arg, Replier reply) {
        final String q = arg.trim();
        if (isLink(q) && YouTube.isPlaylistUrl(q)) {
            reply.say("\u23F3 Fetching playlist/album tracks to queue...");
            lookups.submit(() -> {
                YouTube.LinkList list = null;
                String err = null;
                try { list = YouTube.playlist(pf, q); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
                final YouTube.LinkList l = list;
                final String er = err;
                post(() -> {
                    if (!running) return;
                    if (er != null) { reply.say("Queue error: " + er); return; }
                    if (l == null || l.items.isEmpty()) { reply.say("No tracks found in that playlist/album."); return; }
                    for (String[] e : l.items) {
                        Track it = Track.request(e[0], nick);
                        it.title = e[1];
                        // Python do_queue with a playlist link: queued_by only, no queued_by_uid,
                        // so there's no "coming up next" PM for each of its songs.
                        it.viaQueue = true;
                        it.reply = reply;
                        queue.add(it);
                    }
                    reply.say("\uD83D\uDCCB Added " + l.items.size() + " tracks from \"" + l.title + "\" to queue.");
                    prefetch();
                });
            });
            return;
        }
        final Track req = Track.request(q, nick);
        req.requestedUid = uid;
        req.viaQueue = true;
        req.reply = reply;
        if (isLink(q) && !YouTube.isYouTubeHost(q)) { req.link = true; req.source = "Link"; }
        req.resolving = true;
        lookups.submit(() -> {
            Track found = null;
            String err = null;
            try { found = resolveRequest(req); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final Track f = found;
            final String er = err;
            post(() -> {
                req.resolving = false;
                if (!running) return;
                if (f == null) {
                    pf.log("Queue: " + q + ": " + er);
                    reply.say(er == null || er.toLowerCase(java.util.Locale.ROOT).contains("no result")
                            ? "No results found for: " + q : "Queue error: " + er);
                    return;
                }
                req.resolved = f;
                req.title = f.title;
                queue.add(req);
                pf.log("Queued #" + queue.size() + ": " + f.title + " by " + nick);
                // Python _notify_queue_position: always a private message, numbered with the playing song.
                requestNote(uid, "Okay, " + nick + ", your requested song \"" + f.title + "\" is on number " + queue.size() + ". Please wait.");
                prefetch();
            });
        });
    }


    // ------------------------------------------------------------------ looking ahead

    /** Looks up the song that comes next while this one plays, so it starts without a wait. */
    private void prefetch() {
        if (!running) return;
        Track peekNext = xfItem != null ? xfItem : upPeek();
        if (peekNext != null && !peekNext.radio && !peekNext.directRadio) {
            final Track head = peekNext;
            if (head.resolving || (head.resolved != null && head.resolved.isFresh())) return;
            head.resolving = true;
            head.resolved = null;
            pf.log("Looking up the next song ahead of time: " + head.query);
            prefetcher.submit(() -> {
                Track found = null;
                String err = null;
                try {
                    found = resolveRequest(head);
                } catch (Throwable e) {
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                final Track f = found;
                final String e2 = err;
                post(() -> onPrefetched(head, f, e2));
            });
            return;
        }
        if (current != null && current.radio) return; // a station never ends: nothing to pick yet
        if (autoplay) pickAutoplay();
    }

    private void onPrefetched(Track req, Track found, String err) {
        req.resolving = false;
        req.resolved = found;
        req.prefetchError = err;
        req.prefetchFails = found != null ? 0 : req.prefetchFails + 1;
        if (found != null) pf.log("Ready ahead of time: " + found.title);
        else pf.log("Lookup ahead of time failed for " + req.title + ": " + err);
        if (req == xfItem && !xfStarted) {
            // 0.9: the song for the crossfade was being looked up when its time came.
            if (found != null) startCrossfade();
            else xfFrom = null;   // no fade: advance plays (or fails) xfItem the normal way when this song ends
        }
        if (req.waitSeq != 0 && req.waitSeq == loadSeq && loading == req) {
            // Its turn came while it was being looked up.
            req.waitSeq = 0;
            req.resolved = null;
            onResolved(loadSeq, req, found, err);
        }
    }

    private String seedId() {
        if (current != null && current.id != null && !current.id.isEmpty()) return current.id;
        return lastPlayedId;
    }

    /**
     * Picks the next autoplay song from YouTube's Mix of the song playing (like NVGT's un).
     * 0.15: Python takes a random song from the first half of the Mix, so after an artist's song
     * the Mix (and the Mix of that pick, and so on) kept giving the same artist. Now the pick must
     * be by an artist who isn't among the last few that played; each artist in the Mix has the
     * same chance however many songs they have there; the whole first page of the Mix (50 songs)
     * is used; and when that Mix has no other artist left, the Mixes of the last few songs and
     * then the Mix of another artist's song in it are tried before any same-artist song.
     */
    private void pickAutoplay() {
        final String seed = seedId();
        if (seed.isEmpty() || autoBusy) return;
        if (autoNext != null && autoNext.seed.equals(seed) && autoNext.isFresh()) return;
        autoNext = null;
        autoBusy = true;
        final java.util.Set<String> avoid = new java.util.HashSet<>(played);
        avoid.add(seed);
        final java.util.Set<String> avoidKeys = new java.util.HashSet<>(playedKeys);
        if (current != null) avoidKeys.addAll(SongKey.keys(current.title, current.uploader));
        final List<String> recent = new ArrayList<>(recentArtists);
        if (current != null) {
            String ca = SongKey.artist(current.title, current.uploader);
            if (!ca.isEmpty() && (recent.isEmpty() || !recent.get(recent.size() - 1).equals(ca))) recent.add(ca);
        }
        final List<YouTube.MixEntry> cached = mixLists.get(seed);
        final List<List<YouTube.MixEntry>> older = new ArrayList<>();
        for (Map.Entry<String, List<YouTube.MixEntry>> me : mixLists.entrySet()) if (!me.getKey().equals(seed)) older.add(0, me.getValue());
        final String seedTitle = current != null ? current.title : lastPlayedTitle;
        final boolean ytmPick = ytm;
        pf.log("Autoplay: finding a song related to " + (current != null ? current.title : lastPlayedTitle)
                + (recent.isEmpty() ? "" : " (not by: " + String.join(", ", recent) + ")"));
        prefetcher.submit(() -> {
            Track found = null;
            String err = null;
            List<YouTube.MixEntry> list = cached;
            try {
              if (ytmPick) {
                // 0.17, Python ytm autoplay: a Topic song from YouTube Music's radio for this song,
                // never a song that played; the last artists are skipped too (0.15 rule)
                YouTube.MixEntry pick = YouTube.ytmAuto(pf, seed, seedTitle, avoid, recent);
                if (pick == null) throw new Exception("no new YouTube Music song found for autoplay");
                pf.log("Autoplay chose from YouTube Music: " + pick.title + " [artist: " + pick.channel + "]");
                found = YouTube.resolve(pf, "https://www.youtube.com/watch?v=" + pick.id, true);
                found.title = pick.title;
                list = null;
              } else {
                if (list == null || list.isEmpty()) list = YouTube.mix(pf, seed, AUTO_MIX_SIZE);
                List<String> sameSong = new ArrayList<>();
                String how = "the Mix";
                YouTube.MixEntry pick = chooseVaried(list, avoid, avoidKeys, recent, rng, sameSong);
                for (int i = 0; pick == null && i < older.size(); i++) {
                    pick = chooseVaried(older.get(i), avoid, avoidKeys, recent, rng, sameSong);
                    if (pick != null) how = "the Mix of an earlier song";
                }
                if (pick == null && list != null) {
                    // Every song by another artist in these Mixes played already: open the Mix of
                    // another artist's song from this Mix (more seeds, a wider pool).
                    YouTube.MixEntry other = otherArtistSeed(list, recent, seed, rng);
                    if (other != null) {
                        try {
                            List<YouTube.MixEntry> l2 = YouTube.mix(pf, other.id, AUTO_MIX_SIZE);
                            pick = chooseVaried(l2, avoid, avoidKeys, recent, rng, sameSong);
                            if (pick != null) how = "the Mix of " + other.title;
                        } catch (Exception ex) {
                            pf.log("Autoplay: could not open the Mix of " + other.title + ": " + ex.getMessage());
                        }
                    }
                }
                if (pick == null) {
                    // Python's rule as the last resort, so autoplay doesn't stop: any song not played yet.
                    pick = choose(list, avoid, avoidKeys, rng, sameSong);
                    if (pick != null) how = "the Mix (no other artist left)";
                }
                if (pick == null && !seedTitle.isEmpty()) {
                    // No Mix for this video (or all of it played): search by its title instead.
                    pf.log("Autoplay: no new song in the Mix; searching for songs like it");
                    List<YouTube.MixEntry> sl = YouTube.searchList(pf, seedTitle);
                    pick = chooseVaried(sl, avoid, avoidKeys, recent, rng, sameSong);
                    if (pick == null) pick = choose(sl, avoid, avoidKeys, rng, sameSong);
                    how = "a search";
                }
                if (!sameSong.isEmpty())
                    pf.log("Autoplay skipped " + sameSong.size() + " other upload(s) of songs that already played: " + String.join(" | ", sameSong));
                if (pick == null) throw new Exception("no related song left that wasn't played already");
                pf.log("Autoplay chose from " + how + ": " + pick.title + " [artist: " + SongKey.artist(pick.title, pick.channel) + "]");
                found = YouTube.resolve(pf, "https://www.youtube.com/watch?v=" + pick.id, true);
              }
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (ytmPick != ytm) { found = null; err = "the search provider changed while picking"; } // 0.17
            final Track f = found;
            final String e2 = err;
            final List<YouTube.MixEntry> l2 = list;
            post(() -> onAutoPicked(seed, l2, f, e2));
        });
    }

    /** 0.15: how many songs of each Mix autoplay looks at (Python and 0.14: 25, then the first half). */
    static final int AUTO_MIX_SIZE = 50;

    /**
     * 0.15: autoplay's pick with variety. Skips what played (the same as {@link #choose}) and every
     * song by an artist in recent (the last few that played). Each artist left has the same chance
     * (an artist with nine songs in the Mix is no likelier than one with a single song), then one
     * of their songs is taken at random. When no artist outside recent is left, it tries again
     * with only the last two artists left out. Null when nothing is left either way.
     */
    static YouTube.MixEntry chooseVaried(List<YouTube.MixEntry> list, java.util.Set<String> avoid,
                                         java.util.Set<String> avoidKeys, List<String> recent,
                                         java.util.Random rng, List<String> sameSong) {
        if (list == null || list.isEmpty()) return null;
        List<YouTube.MixEntry> cand = new ArrayList<>();
        for (YouTube.MixEntry e : list) {
            if (e == null || e.id == null || e.id.isEmpty() || avoid.contains(e.id)) continue;
            String k = SongKey.matchedKey(e.title, e.channel, avoidKeys);
            if (k != null) {
                if (sameSong != null && !sameSong.contains(e.title + (e.channel.isEmpty() ? "" : " [" + e.channel + "]") + " = " + k))
                    sameSong.add(e.title + (e.channel.isEmpty() ? "" : " [" + e.channel + "]") + " = " + k);
                continue;
            }
            cand.add(e);
        }
        if (cand.isEmpty()) return null;
        int n = recent == null ? 0 : recent.size();
        YouTube.MixEntry pick = pickByArtist(cand, recent == null ? new ArrayList<>() : recent, rng);
        if (pick == null && n > 2) pick = pickByArtist(cand, recent.subList(n - 2, n), rng);
        return pick;
    }

    private static YouTube.MixEntry pickByArtist(List<YouTube.MixEntry> cand, List<String> exclude, java.util.Random rng) {
        java.util.LinkedHashMap<String, List<YouTube.MixEntry>> byArtist = new java.util.LinkedHashMap<>();
        outer:
        for (YouTube.MixEntry e : cand) {
            String a = SongKey.artist(e.title, e.channel);
            for (String x : exclude) if (SongKey.sameArtist(a, x)) continue outer;
            String key = a;
            for (String have : byArtist.keySet()) if (SongKey.sameArtist(have, a)) { key = have; break; }
            byArtist.computeIfAbsent(key, z -> new ArrayList<>()).add(e);
        }
        if (byArtist.isEmpty()) return null;
        List<List<YouTube.MixEntry>> groups = new ArrayList<>(byArtist.values());
        List<YouTube.MixEntry> g = groups.get(rng.nextInt(groups.size()));
        return g.get(rng.nextInt(g.size()));
    }

    /** 0.15: a song in this Mix by an artist who didn't play lately, to open its Mix too (played songs count). */
    static YouTube.MixEntry otherArtistSeed(List<YouTube.MixEntry> list, List<String> recent, String seed, java.util.Random rng) {
        List<YouTube.MixEntry> others = new ArrayList<>();
        outer:
        for (YouTube.MixEntry e : list) {
            if (e == null || e.id == null || e.id.equals(seed)) continue;
            String a = SongKey.artist(e.title, e.channel);
            for (String x : recent) if (SongKey.sameArtist(a, x)) continue outer;
            others.add(e);
        }
        return others.isEmpty() ? null : others.get(rng.nextInt(others.size()));
    }

    /** Python _get_autoplay_rec: a random song from the first half of the Mix (at least 3 songs),
     *  skipping every video in autoplay_history. 0.9 also skips another upload of a song that
     *  already played, matched by name like the DJ master list. 0.15: only the last resort. */
    static YouTube.MixEntry choose(List<YouTube.MixEntry> list, java.util.Set<String> avoid,
                                   java.util.Set<String> avoidKeys, java.util.Random rng) {
        return choose(list, avoid, avoidKeys, rng, null);
    }

    static YouTube.MixEntry choose(List<YouTube.MixEntry> list, java.util.Set<String> avoid,
                                   java.util.Set<String> avoidKeys, java.util.Random rng, List<String> sameSong) {
        if (list == null || list.isEmpty()) return null;
        List<YouTube.MixEntry> cand = new ArrayList<>();
        for (YouTube.MixEntry e : list) {
            if (e == null || e.id == null || e.id.isEmpty() || avoid.contains(e.id)) continue;
            String k = SongKey.matchedKey(e.title, e.channel, avoidKeys);
            if (k != null) {   // 0.9: same song, another upload
                if (sameSong != null && !sameSong.contains(e.title + (e.channel.isEmpty() ? "" : " [" + e.channel + "]") + " = " + k))
                    sameSong.add(e.title + (e.channel.isEmpty() ? "" : " [" + e.channel + "]") + " = " + k);
                continue;
            }
            cand.add(e);
        }
        if (cand.isEmpty()) return null;
        // Python: pool = candidates[:max(len(candidates)//2, 3)]; random.choice(pool)
        List<YouTube.MixEntry> pool = cand.subList(0, Math.min(cand.size(), Math.max(cand.size() / 2, 3)));
        return pool.get(rng.nextInt(pool.size()));
    }

    private void onAutoPicked(String seed, List<YouTube.MixEntry> list, Track found, String err) {
        autoBusy = false;
        if (list != null && !list.isEmpty()) {
            mixSeed = seed; mixCache = list;
            mixLists.remove(seed);
            mixLists.put(seed, list);
            while (mixLists.size() > 4) mixLists.remove(mixLists.keySet().iterator().next());
        }
        if (!autoplay) return;
        if (found == null) {
            pf.log("Autoplay could not find a song: " + err);
            if (autoWaiting) {
                autoFails++;
                if (autoFails < 3) pickAutoplay();
                else { autoWaiting = false; loadStartedAt = 0; refreshStatus(); }
            }
            return;
        }
        // Python: autoplay_history.add(rec_id) as soon as it's picked.
        if (found.id != null) played.add(found.id);
        playedKeys.addAll(SongKey.keys(found.title, found.uploader));
        found.auto = true;
        found.seed = seed;
        found.requestedBy = "Autoplay";
        found.query = found.webpageUrl;
        autoNext = found;
        pf.log("Autoplay picked: " + found.title);
        if (autoWaiting && current == null && loading == null) playAutoplay();
        else if (current == null && loading == null) { /* stopped meanwhile: keep it for later */ }
        if (!seed.equals(seedId())) pickAutoplay(); // the song changed while we looked
    }

    /** The queue ran out: play autoplay's pick now, or as soon as it's found. Like Python, the
     *  queue is cleared and the pick becomes its only item. */
    private void playAutoplay() {
        if (!autoplay) return;
        Track req = autoplayRequest();
        if (req != null) {
            pmPlayNow(req);
            playItem(req, null, false);
            return;
        }
        pf.log("Autoplay: waiting for the next song");
        autoWaiting = true;
        if (loadStartedAt == 0) loadStartedAt = System.currentTimeMillis();
        pickAutoplay();
    }

    /** Autoplay's pick for the song playing, ready to play, or null. */
    private Track autoplayRequest() {
        String seed = seedId();
        if (autoNext != null && autoNext.isFresh() && autoNext.seed.equals(seed)) {
            Track t = autoNext;
            autoNext = null;
            Track req = Track.request(t.webpageUrl, "Autoplay");
            req.title = t.title;
            req.auto = true;
            req.seed = t.seed;
            req.resolved = t;
            return req;
        }
        return null;
    }

    // ------------------------------------------------------------------ 0.18 multi-song requests and dedications (Python 3.3)

    /** Python _pending_multi: one person's 2-10 song request while it's being set up. */
    static final class MultiState {
        String step = "mode";
        int count;
        final List<String> songs = new ArrayList<>();
        int changeIdx;
    }
    static final class SharedSong {
        String q; final String by; final int uid;
        SharedSong(String q, String by, int uid) { this.q = q; this.by = by; this.uid = uid; }
    }
    /** Python _shared_multi: the channel takes turns giving songs (one at a time on the server). */
    static final class SharedMulti {
        int owner, total, turn, skips, changeIdx;
        List<Integer> order;
        final List<SharedSong> songs = new ArrayList<>();
        String step = "collect";
        long turnDeadline;
    }
    /** Python _pending_dedicate: the ded questions. */
    static final class DedState {
        String step;
        String recipient = "", song = "", message = "";
    }
    /** Python's "dedication" on a queue item: sent when the song plays. */
    static final class Dedication {
        final String from, to, message, delivery;
        Dedication(String from, String to, String message, String delivery) {
            this.from = from; this.to = to; this.message = message; this.delivery = delivery;
        }
    }
    private final Map<Integer, MultiState> multiState = new HashMap<>();
    private final Map<Integer, DedState> dedState = new HashMap<>();
    private SharedMulti shared;

    // 0.19 Bot Clock (Python oras / c, k, tm)
    private final TimeClock clock;
    private int timeInterval;
    private String timeLastSlot = "";

    /** Python announce_time_now: says the time over the music (the music goes down to 15% meanwhile). */
    private void sayTime(int[] dt, String why) {
        final String hm = String.format(Locale.ROOT, "%02d:%02d", dt[0], dt[1]);
        lookups.submit(() -> {
            List<java.io.File> files = clock.clipsFor(dt[0], dt[1]);
            if (files.isEmpty()) { pf.log("Bot Clock: pack " + clock.activeName() + " has no clips for " + hm); return; }
            short[] pcm = clock.decode(files);
            if (pcm == null) return;
            pf.log("Bot Clock (" + why + "): " + hm + ", " + files.size() + " clip(s), "
                    + String.format(Locale.ROOT, "%.1f", pcm.length / (double) Player.CHANNELS / Player.SAMPLE_RATE) + " s");
            player.say(pcm);
        });
    }

    private static int[] nowHm() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        return new int[] {c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE)};
    }

    /** Python _time_announce_scheduler_loop: every k minutes on the clock (k 60: on the hour). */
    private void clockTick() {
        if (timeInterval <= 0 || !inChannel || !clock.hasPack()) return;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int hr = c.get(java.util.Calendar.HOUR_OF_DAY), mi = c.get(java.util.Calendar.MINUTE);
        if (mi % timeInterval != 0) return;
        String slot = c.get(java.util.Calendar.YEAR) + "-" + c.get(java.util.Calendar.DAY_OF_YEAR) + " " + hr + ":" + mi;
        if (slot.equals(timeLastSlot)) return;
        timeLastSlot = slot;
        sayTime(new int[] {hr, mi}, "every " + timeInterval + " min");
    }

    /** Python time_announce / time_announce_interval / time_voice_select (strings from lines 1081-1091). */
    private void clockCmd(String cmd, String arg, int uid, Replier reply) {
        if (cmd.equals("oras") || cmd.equals("c")) {
            if (!clock.hasPack()) clock.scan(); // the folder may have been added since
            if (!clock.hasPack()) { reply.say(TimeClock.noPackText()); return; }
            sayTime(nowHm(), "oras");
            return; // Python: no text reply, the spoken time is the answer
        }
        if (cmd.equals("k") || cmd.equals("orasinterval")) {
            String v = arg.trim().toLowerCase(Locale.ROOT);
            if (v.isEmpty()) {
                reply.say(timeInterval > 0 ? "\uD83D\uDD52 Auto time announcement: every " + timeInterval + " minutes"
                        : "\uD83D\uDD52 Auto time announcement: OFF");
                return;
            }
            int n;
            switch (v) {
                case "off": case "0": n = 0; break;
                case "1": n = 1; break;
                case "5": n = 5; break;
                case "30": n = 30; break;
                case "60": case "1h": n = 60; break;
                default:
                    reply.say("Usage: k <off/1/5/30/60> \u2014 announces the time every so often (every X minutes). 'off' to disable.");
                    return;
            }
            timeInterval = n;
            timeLastSlot = "";
            pf.saveTimeAnnounce(timeInterval, clock.active);
            reply.say(n > 0 ? "\u2705 Auto time announcement: every " + n + " minutes" : "\u2705 Auto time announcement: OFF");
            return;
        }
        // tm (list), tm<n> / tm <n>, tmm (back to Time)
        clock.scan();
        String v = arg.trim();
        if (v.isEmpty()) { reply.say(clock.listText()); return; }
        int n;
        try { n = Integer.parseInt(v); } catch (NumberFormatException e) { n = -1; }
        if (n < 0 || !clock.hasPackNumber(n)) {
            reply.say("\u274C There's no such pack. Use 'tm' to see the list.\n\n" + clock.listText());
            return;
        }
        clock.select(n);
        pf.saveTimeAnnounce(timeInterval, clock.active);
        reply.say(clock.hasPack() ? "\u2705 Time voice pack changed: " + clock.activeName()
                : "\u26A0 '" + clock.activeName() + "' was selected, but no clips were detected in it \u2014 make sure it has hrsXX/minXX.mp3 files inside.");
    }
    // ------------------------------------------------------------------ 0.19 channel tools (Python 3.3)
    // pm (with messages kept for people who are offline), lc / ulc / tl (locked channel: people
    // who walk in are sent back and the owner answers Y/N), gltt (a .tt file of the bot's server).

    private final Object chanLock = new Object();
    /** Python pending_pms: target name (lower case) -> [message, sender]. In memory, like Python. */
    private final Map<String, List<String[]>> pendingPms = new HashMap<>();
    private static final class LockedChan { int owner; String ownerName; final java.util.Set<String> names = new java.util.HashSet<>(); }
    private final Map<Integer, LockedChan> lockedChans = new HashMap<>();
    /** Python re_join_requests: owner uid -> waiting requests [requester uid, channel id], oldest first. */
    private final Map<Integer, List<int[]>> joinRequests = new HashMap<>();
    private final java.util.Set<Long> joinPending = new java.util.HashSet<>();
    private final Map<Integer, Integer> userChan = new HashMap<>();
    private final List<UserAccount> acctList = new ArrayList<>();
    private volatile boolean acctCollecting;
    private volatile long acctLastAt;

    private User[] serverUsersArr() {
        try {
            IntPtr n = new IntPtr();
            if (!tt.getServerUsers(null, n) || n.value <= 0) return new User[0];
            User[] u = new User[n.value];
            for (int i = 0; i < u.length; i++) u[i] = new User();
            return tt.getServerUsers(u, n) ? java.util.Arrays.copyOf(u, Math.min(n.value, u.length)) : new User[0];
        } catch (Throwable t) { return new User[0]; }
    }

    /** 0.23, Python _count_human_users_in_channel: everyone in the channel except the bot itself
     *  (other bots count too). If TeamTalk can't say, 1, so it never pauses by mistake. */
    private int othersInChannel(int cid) {
        try {
            IntPtr n = new IntPtr();
            if (!tt.getChannelUsers(cid, null, n)) return 1;
            if (n.value <= 0) return 0;
            User[] u = new User[n.value];
            for (int i = 0; i < u.length; i++) u[i] = new User();
            if (!tt.getChannelUsers(cid, u, n)) return 1;
            int me = tt.getMyUserID(), count = 0;
            for (int i = 0; i < Math.min(n.value, u.length); i++)
                if (u[i].nUserID != 0 && u[i].nUserID != me) count++;
            return count;
        } catch (Throwable t) {
            pf.log("Auto-pause: could not count the channel's users: " + t);
            return 1;
        }
    }

    /** 0.23, Python _autopause_loop (every 3 s): the channel is empty and a song is playing ->
     *  pause it (status "⏸ title"); someone is back and we paused it -> it goes on from the same spot.
     *  Different from Python, which toggles mpv's pause both times: a song someone paused with x
     *  isn't touched (Python would start it in the empty channel), and resuming only lifts a pause
     *  that's still there. A new song, x or p while auto-paused makes it play; if the channel is
     *  still empty it pauses again at the next check (Python clears the flag on a new song too). */
    private void autoPauseTick() {
        if (!inChannel || tt == null) return;
        int cid;
        try { cid = tt.getMyChannelID(); } catch (Throwable t) { return; }
        if (cid <= 0) return;
        int count = othersInChannel(cid);
        boolean playing = current != null && player.current() != null;
        if (autoPaused && (!playing || !player.isPaused())) autoPaused = false; // a new song / x / p / s since
        if (count == 0 && playing && !autoPaused) {
            if (player.isPaused()) return; // paused with x: leave it as the user left it
            player.setPaused(true);
            autoPaused = true;
            pf.log("Auto-pause: channel empty, music paused.");
            refreshStatus();
        } else if (count > 0 && autoPaused) {
            autoPaused = false;
            player.setPaused(false);
            pf.log("Auto-resume: " + count + " user(s) in channel, music resumed.");
            refreshStatus();
        }
    }

    private User[] channelUsersArr(int cid) {
        try {
            IntPtr n = new IntPtr();
            if (!tt.getChannelUsers(cid, null, n) || n.value <= 0) return new User[0];
            User[] u = new User[n.value];
            for (int i = 0; i < u.length; i++) u[i] = new User();
            return tt.getChannelUsers(cid, u, n) ? java.util.Arrays.copyOf(u, Math.min(n.value, u.length)) : new User[0];
        } catch (Throwable t) { return new User[0]; }
    }

    private static String plainName(String n) { return n == null ? "" : n.trim().toLowerCase(Locale.ROOT); }

    private String userLabel(User u) {
        return u.szNickname != null && !u.szNickname.isEmpty() ? u.szNickname : (u.szUsername == null ? "?" : u.szUsername);
    }

    /** Python "pm": pm <name> <message>, to an online user, or kept for when they log in. */
    private void pmCmd(int uid, String arg, Replier reply) {
        String a = arg.trim();
        int sp = a.indexOf(' ');
        if (a.isEmpty() || sp < 0 || a.substring(sp + 1).trim().isEmpty()) { reply.say("Usage: pm <name> <message>"); return; }
        String target = a.substring(0, sp).trim(), msg = a.substring(sp + 1).trim();
        String tl = plainName(target);
        List<User> matches = new ArrayList<>();
        for (User u : serverUsersArr()) {
            if (u == null || u.nUserID == tt.getMyUserID()) continue;
            if (plainName(u.szNickname).equals(tl) || plainName(u.szUsername).equals(tl)) matches.add(u);
        }
        if (matches.isEmpty()) {
            for (User u : serverUsersArr()) {
                if (u == null || u.nUserID == tt.getMyUserID()) continue;
                if (plainName(u.szNickname).contains(tl) || plainName(u.szUsername).contains(tl)) matches.add(u);
            }
        }
        if (matches.size() > 1) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < Math.min(5, matches.size()); i++) b.append(i == 0 ? "" : ", ").append(userLabel(matches.get(i)));
            reply.say("Multiple users match '" + target + "': " + b + ". Please be more specific.");
            return;
        }
        String sender = nickOf(uid);
        if (matches.isEmpty()) {
            synchronized (chanLock) { pendingPms.computeIfAbsent(tl, k -> new ArrayList<>()).add(new String[]{msg, sender}); }
            pf.log("PM to offline '" + target + "' kept for later");
            reply.say("\u23F3 '" + target + "' is offline or not found. The message will be delivered when they come online.");
            return;
        }
        User t = matches.get(0);
        if (t.nUserID == uid) { reply.say("\u26A0 You can't PM yourself."); return; }
        sendPrivate(t.nUserID, "Message from " + sender + ":\n" + msg);
        reply.say("\u2705 Message sent to " + userLabel(t) + ".");
    }

    /** Python _deliver_pending_pms: on log in and on channel join (nickname or username). */
    private void deliverPendingPms(User u) {
        if (u == null || u.nUserID <= 0 || u.nUserID == tt.getMyUserID()) return;
        List<String[]> out = new ArrayList<>();
        synchronized (chanLock) {
            if (pendingPms.isEmpty()) return;
            for (String key : new String[]{plainName(u.szNickname), plainName(u.szUsername)}) {
                if (key.isEmpty()) continue;
                List<String[]> l = pendingPms.remove(key);
                if (l != null) out.addAll(l);
            }
        }
        for (String[] m : out) sendPrivate(u.nUserID, "Message from " + m[1] + " (sent while you were offline):\n" + m[0]);
        if (!out.isEmpty()) pf.log("Delivered " + out.size() + " offline PM(s) to " + userLabel(u));
    }

    /** Python lock_channel / unlock_channel / transfer_lock. */
    private void lockChanCmd(String cmd, int uid, String arg, Replier reply) {
        User me = new User();
        if (!tt.getUser(uid, me) || me.nChannelID <= 0) { reply.say("\u26A0 Error: I can't find your channel."); return; }
        int cid = me.nChannelID;
        if (cmd.equals("lc")) {
            if (cid == tt.getRootChannelID()) { reply.say("\u26A0 You can't lock the root channel."); return; }
            synchronized (chanLock) {
                LockedChan lc = lockedChans.get(cid);
                if (lc != null && lc.owner != uid) {
                    reply.say("\u26A0 This channel is already locked by someone else. Only the owner or an admin can unlock it.");
                    return;
                }
                if (lc == null) { lc = new LockedChan(); lockedChans.put(cid, lc); }
                lc.owner = uid;
                lc.ownerName = userLabel(me);
            }
            reply.say("Channel locked. Anyone who wants to join will need to ask you first (Y/N). Type 'ulc' to unlock.");
            pf.log("Channel " + tt.getChannelPath(cid) + " locked by " + userLabel(me));
            return;
        }
        LockedChan lc;
        synchronized (chanLock) { lc = lockedChans.get(cid); }
        if (lc == null) { reply.say("\u26A0 This channel isn't locked."); return; }
        if (lc.owner != uid && !isAdmin(uid)) {
            reply.say("\u26A0 Only the channel owner (" + lc.ownerName + ") or an admin can " + (cmd.equals("ulc") ? "unlock it." : "transfer it."));
            return;
        }
        if (cmd.equals("ulc")) {
            synchronized (chanLock) { lockedChans.remove(cid); dropJoinRequests(cid); }
            reply.say("Channel unlocked. Anyone can join freely now.");
            pf.log("Channel " + tt.getChannelPath(cid) + " unlocked");
            return;
        }
        String target = arg.trim();
        if (target.isEmpty()) { reply.say("Usage: tl <name> \u2014 hands the channel lock over to someone else in this channel."); return; }
        User found = null;
        for (User u : channelUsersArr(cid)) {
            if (u == null || u.nUserID == tt.getMyUserID()) continue;
            String n = plainName(u.szNickname), un = plainName(u.szUsername), t = plainName(target);
            if (n.equals(t) || un.equals(t) || n.contains(t) || un.contains(t)) { found = u; break; }
        }
        if (found == null) { reply.say("\u274C '" + target + "' isn't in this channel. The lock can only go to someone already inside."); return; }
        if (found.nUserID == lc.owner) { reply.say("\u26A0 " + userLabel(found) + " is already the owner."); return; }
        String old = lc.ownerName;
        synchronized (chanLock) {
            lc.owner = found.nUserID;
            lc.ownerName = userLabel(found);
            List<int[]> waiting = joinRequests.remove(uid);
            if (waiting != null) joinRequests.computeIfAbsent(found.nUserID, k -> new ArrayList<>()).addAll(waiting);
        }
        reply.say("\u2705 Lock transferred to " + userLabel(found) + ".");
        sendPrivate(found.nUserID, old + " transferred the channel lock to you. You will approve or deny anyone who wants to join (Y/N). Type 'ulc' to unlock.");
    }

    private void dropJoinRequests(int cid) {
        for (List<int[]> l : joinRequests.values()) l.removeIf(r -> r[1] == cid);
        joinRequests.values().removeIf(List::isEmpty);
        joinPending.removeIf(k -> (int) (k >> 32) == cid);
    }

    /** Python _guard_private_channel_join: someone walked into a locked channel. */
    private void guardLockedJoin(User u, int prev) {
        if (u == null || u.nUserID == tt.getMyUserID() || u.nChannelID <= 0) return;
        final LockedChan lc;
        final int cid = u.nChannelID;
        synchronized (chanLock) {
            lc = lockedChans.get(cid);
            if (lc == null || u.nUserID == lc.owner) return;
            if (lc.names.contains(plainName(u.szUsername)) || lc.names.contains(plainName(u.szNickname))) return;
            User o = new User();
            if (!tt.getUser(lc.owner, o) || o.nChannelID != cid) {
                // the owner left: the lock goes with them (Python clears it when the owner is gone)
                lockedChans.remove(cid);
                dropJoinRequests(cid);
                return;
            }
        }
        int back = prev > 0 && prev != cid ? prev : tt.getRootChannelID();
        try { tt.doMoveUser(u.nUserID, back); } catch (Throwable ignored) { }
        long key = ((long) cid << 32) | (u.nUserID & 0xffffffffL);
        synchronized (chanLock) {
            if (!joinPending.add(key)) return;
            joinRequests.computeIfAbsent(lc.owner, k -> new ArrayList<>()).add(new int[]{u.nUserID, cid});
        }
        String name = userLabel(u);
        sendPrivate(u.nUserID, "This channel is locked. I've asked " + lc.ownerName + " if you can come in. Please wait.");
        sendPrivate(lc.owner, name + " wants to join your locked channel.\nReply with:\n1/Y \u2014 Allow\n2/N \u2014 Deny");
    }

    /** Python _handle_re_join_confirm: the owner's Y/N (1/2) for the oldest waiting request. */
    private boolean lockAnswer(int owner, String text, Replier reply) {
        int[] req;
        synchronized (chanLock) {
            List<int[]> l = joinRequests.get(owner);
            if (l == null || l.isEmpty()) return false;
            String a = text.trim().toLowerCase(Locale.ROOT);
            boolean yes = a.equals("1") || a.equals("y") || a.equals("yes");
            boolean no = a.equals("2") || a.equals("n") || a.equals("no");
            if (!yes && !no) return false; // other commands still work while a request waits
            req = l.remove(0);
            if (l.isEmpty()) joinRequests.remove(owner);
            joinPending.remove(((long) req[1] << 32) | (req[0] & 0xffffffffL));
            if (no) {
                reply.say("Denied.");
                sendPrivate(req[0], "Sorry, your request to join was denied.");
                return true;
            }
            LockedChan lc = lockedChans.get(req[1]);
            User u = new User();
            if (lc == null) { reply.say("The channel isn't locked anymore."); return true; }
            if (!tt.getUser(req[0], u)) { reply.say("That person has logged out."); return true; }
            lc.names.add(plainName(u.szUsername));
            lc.names.add(plainName(u.szNickname));
        }
        try { tt.doMoveUser(req[0], req[1]); } catch (Throwable ignored) { }
        reply.say("Allowed. They've been moved in.");
        sendPrivate(req[0], "Your request was approved. Welcome in!");
        return true;
    }

    /** Python gltt: a .tt file for the bot's server and the asker's account, uploaded to the channel. */
    private void glttCmd(int uid, Replier reply) {
        lookups.submit(() -> {
            String uname = "", pass = "";
            User me = new User();
            if (tt.getUser(uid, me)) uname = me.szUsername == null ? "" : me.szUsername;
            synchronized (acctList) { acctList.clear(); }
            acctCollecting = true;
            int c = tt.doListUserAccounts(0, 1000000);
            long end = System.currentTimeMillis() + 5000;
            while (c > 0 && acctCollecting && System.currentTimeMillis() < end) {
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                synchronized (acctList) { if (!acctList.isEmpty() && System.currentTimeMillis() - acctLastAt > 800) break; }
            }
            acctCollecting = false;
            synchronized (acctList) {
                for (UserAccount ua : acctList) if (ua.szUsername != null && ua.szUsername.equalsIgnoreCase(uname)) { pass = ua.szPassword == null ? "" : ua.szPassword; break; }
            }
            ServerProperties props = new ServerProperties();
            String srv = tt.getServerProperties(props) && props.szServerName != null && !props.szServerName.trim().isEmpty() ? props.szServerName.trim() : cfg.host;
            com.parekoy.android.ServerProfile p = new com.parekoy.android.ServerProfile();
            p.name = srv; p.host = cfg.host; p.tcpPort = cfg.tcpPort; p.udpPort = cfg.udpPort; p.encrypted = cfg.encrypted;
            p.username = uname; p.password = pass; p.nickname = userLabel(me);
            String safe = srv.replaceAll("[^A-Za-z0-9 _.-]", "").trim();
            if (safe.isEmpty()) safe = "server";
            File gd = new File(pf.workDir(), "gltt"); gd.mkdirs();
            File f = new File(gd, safe + ".tt");
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), java.nio.charset.StandardCharsets.UTF_8)) {
                w.write(com.parekoy.android.TtFile.write(java.util.Collections.singletonList(p)));
            } catch (Exception e) { reply.say("\u274C Couldn't make the .tt file: " + e.getMessage()); return; }
            pf.log("gltt: " + acctList.size() + " account(s) listed, password for " + uname + (pass.isEmpty() ? " not found" : " found"));
            final String fname = f.getName();
            final boolean noPass = pass.isEmpty();
            post(() -> {
                RemoteFile old = channelFile(tt.getMyChannelID(), fname); // a fresh file each time
                if (old != null) tt.doDeleteFile(old.nChannelID, old.nFileID);
            });
            try { Thread.sleep(700); } catch (InterruptedException e) { return; }
            post(() -> {
                final int gchan = tt.getMyChannelID();
                upload(f, reply, "zip", () -> {
                    reply.say("\u2705 '" + fname + "' is now in this channel's files" + (noPass ? " (without a password: I couldn't read your account's password)." : ".")
                            + "\nIt will be deleted automatically after 3 minutes, so download it right away.");
                    // 1.0: Python _gltt_cleanup removes the .tt (it holds a login) from the channel
                    // after 3 minutes; Android left it there for good. The phone's copy is already
                    // deleted when the upload finishes.
                    after(GLTT_KEEP_MS, () -> removeChannelFile(gchan, fname));
                }, null);
            });
        });
    }

    /** Python _SHARED_TURN_TIMEOUT (120 s); a property so the Linux test can shorten it. */
    static final long SHARED_TURN_MS = Long.getLong("parekoy.sharedTurnMs", 120_000L);
    private static final String[] MULTI_ORD = {"first", "second", "third", "fourth", "fifth",
            "sixth", "seventh", "eighth", "ninth", "tenth"};
    private static final String DELIVERY_ASK_YOUR = "How would you like your request message to be delivered?\n"
            + "1 - Broadcast message (sent to everyone on the server)\n"
            + "2 - Channel message (sent to this channel only)\n"
            + "Reply 1 or 2, or 0 to cancel.";
    private static final String DELIVERY_ASK_THE = DELIVERY_ASK_YOUR.replace("your request", "the request");
    private static final String DELIVERY_RETRY = "Please reply 1 (Broadcast message), 2 (Channel message), or 0 to cancel.";
    /** Broadcasts whose refusal (no broadcast right) sends the text to the channel instead. */
    private final Map<Integer, String> fallbackBroadcasts = new HashMap<>();

    static String multiName(int count) {
        switch (count) {
            case 2: return "Double";
            case 3: return "Triple";
            case 4: return "Quad";
            case 5: return "Five Song Request";
            default: return count + " Song Request";
        }
    }

    private static String numWord(int n) {
        String[] w = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight",
                "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
                "sixteen", "seventeen", "eighteen", "nineteen", "twenty"};
        return n >= 0 && n < w.length ? w[n] : String.valueOf(n);
    }

    /** Python multi_request: a bare 2 to 10. */
    private void multiStart(int uid, int count, Replier reply) {
        MultiState st = new MultiState();
        st.count = count;
        multiState.put(uid, st);
        reply.say("Welcome to " + multiName(count) + ". How would you like to take requests?\n"
                + "1 - Just me\n"
                + "2 - Shared playlist (everyone in this channel takes turns)\n"
                + "Reply 1 or 2, or 0 to cancel.");
    }

    private String multiConfirmText(MultiState st) {
        StringBuilder b = new StringBuilder("Please confirm your " + st.songs.size() + " songs:");
        for (int i = 0; i < st.songs.size(); i++) b.append('\n').append(i + 1).append(". \"").append(st.songs.get(i)).append('"');
        b.append("\nReply 1 to confirm.");
        b.append("\nTo change a song, reply c1 to c").append(st.songs.size()).append(" (for example, c2 changes the second song).");
        b.append("\nReply 0 to cancel.");
        return b.toString();
    }

    private static int changeIndex(String low, int count) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^c(?:hange)?\\s*(\\d{1,2})$").matcher(low);
        if (!m.matches()) return -1;
        int n = Integer.parseInt(m.group(1));
        return n >= 1 && n <= count ? n - 1 : -1;
    }

    /** Python _handle_multi_request (the solo part). */
    private void multiAnswer(int uid, String text, Replier reply) {
        MultiState st = multiState.get(uid);
        if (st == null) return;
        text = text.trim();
        if (text.equals("0")) { multiState.remove(uid); reply.say("\u274C Request cancelled."); return; }
        switch (st.step) {
            case "mode":
                if (text.equals("1")) { st.step = "collect"; reply.say("Please give me your " + MULTI_ORD[0] + " song."); }
                else if (text.equals("2")) sharedStart(uid, st, reply);
                else reply.say("Please reply 1 (Just me), 2 (Shared playlist), or 0 to cancel.");
                return;
            case "collect": {
                st.songs.add(text);
                int n = st.songs.size();
                if (n < st.count) reply.say("Please give me your " + MULTI_ORD[n] + " song.");
                else { st.step = "confirm"; reply.say(multiConfirmText(st)); }
                return;
            }
            case "confirm": {
                if (text.equals("1")) { st.step = "delivery"; reply.say(DELIVERY_ASK_YOUR); return; }
                int idx = changeIndex(text.toLowerCase(Locale.ROOT), st.count);
                if (idx >= 0) {
                    st.step = "change";
                    st.changeIdx = idx;
                    reply.say("Please give me your new " + MULTI_ORD[idx] + " song.");
                    return;
                }
                reply.say("Reply 1 to confirm, c1 to c" + st.count + " to change a song, or 0 to cancel.");
                return;
            }
            case "change":
                st.songs.set(st.changeIdx, text);
                st.step = "confirm";
                reply.say(multiConfirmText(st));
                return;
            case "delivery": {
                String delivery;
                if (text.equals("1")) delivery = "broadcast";
                else if (text.equals("2")) delivery = "channel";
                else { reply.say(DELIVERY_RETRY); return; }
                multiState.remove(uid);
                reply.say("\u23F3 Preparing your " + st.songs.size() + " requests...");
                queueMultiRequests(new ArrayList<>(st.songs), nickOf(uid), uid, reply, delivery, null);
                return;
            }
            default:
                multiState.remove(uid);
        }
    }

    /** The users in the bot's channel (not the bot, and not other music bots like it). */
    private List<Integer> channelPeople() {
        List<Integer> out = new ArrayList<>();
        try {
            int cid = tt.getMyChannelID();
            dk.bearware.IntPtr n = new dk.bearware.IntPtr();
            if (cid <= 0 || !tt.getChannelUsers(cid, null, n) || n.value <= 0) return out;
            User[] users = new User[n.value];
            for (int i = 0; i < users.length; i++) users[i] = new User();
            if (!tt.getChannelUsers(cid, users, n)) return out;
            for (User u : users) {
                if (u == null || u.nUserID == tt.getMyUserID()) continue;
                String cn = u.szClientName == null ? "" : u.szClientName.trim();
                if (cn.equals("Parekoy Android") || cn.startsWith("Parekoy Version ") || cn.startsWith("Parekoy Music Bot")) continue; // Python _is_same_kind_bot
                out.add(u.nUserID);
            }
        } catch (Throwable e) {
            pf.log("Shared playlist: can't read the channel's users: " + e);
        }
        return out;
    }

    /** Python _start_shared_multi: whoever asked goes first, then everyone else in the channel. */
    private void sharedStart(int uid, MultiState st, Replier reply) {
        if (shared != null) {
            reply.say("A shared playlist is already in progress. Please wait until it finishes.");
            multiState.remove(uid);
            return;
        }
        List<Integer> order = new ArrayList<>();
        order.add(uid);
        for (int id : channelPeople()) if (id != uid) order.add(id);
        if (order.size() < 2) {
            st.step = "collect";
            reply.say("You are the only user in this channel, so this will be a solo request.\n"
                    + "Please give me your " + MULTI_ORD[0] + " song.");
            return;
        }
        multiState.remove(uid);
        SharedMulti s = new SharedMulti();
        s.owner = uid;
        s.total = st.count;
        s.order = order;
        shared = s;
        String owner = nickOf(uid);
        pf.log("Shared " + multiName(st.count) + " started by " + owner + " with " + order.size() + " users");
        sendChannel("Shared " + multiName(st.count) + ": there are " + numWord(order.size()) + " users in this channel. "
                + "We will collect " + st.count + " songs, taking turns. " + owner + " goes first.\n"
                + owner + ", please give me your " + MULTI_ORD[0] + " song. (Say skip to pass.)");
        s.turnDeadline = System.currentTimeMillis() + SHARED_TURN_MS;
    }

    private int sharedCurrent(SharedMulti s) { return s.order.get(s.turn % s.order.size()); }

    private void sharedEnd(SharedMulti s, String message) {
        if (shared == s) shared = null;
        if (message != null) sendChannel(message);
    }

    private String sharedProgress(SharedMulti s) {
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (SharedSong sg : s.songs) counts.put(sg.by, counts.getOrDefault(sg.by, 0) + 1);
        StringBuilder given = new StringBuilder();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (given.length() > 0) given.append(", ");
            given.append(e.getKey()).append(" (").append(e.getValue()).append(')');
        }
        return "Progress: " + s.songs.size() + " of " + s.total + " songs. Given so far: " + given + ".";
    }

    /** Python _shared_next_turn: the next person still in the channel; null when it ended. */
    private String sharedNextTurn(SharedMulti s) {
        java.util.Set<Integer> present = new java.util.HashSet<>(channelPeople());
        if (!present.contains(s.owner)) {
            sharedEnd(s, "\u274C Shared playlist cancelled because the host left the channel.");
            return null;
        }
        int n = s.order.size();
        boolean found = false;
        for (int i = 0; i < n; i++) {
            s.turn = (s.turn + 1) % n;
            if (present.contains(s.order.get(s.turn))) { found = true; break; }
        }
        if (!found) {
            sharedEnd(s, "\u274C Shared playlist cancelled \u2014 no one is left in the channel.");
            return null;
        }
        s.turnDeadline = System.currentTimeMillis() + SHARED_TURN_MS;
        return nickOf(sharedCurrent(s)) + ", please give me your " + MULTI_ORD[s.songs.size()] + " song. (Say skip to pass.)";
    }

    private void sharedSkip(SharedMulti s, String reason) {
        String name = nickOf(sharedCurrent(s));
        s.skips++;
        if (s.skips >= s.order.size()) {
            sharedEnd(s, "\u274C Shared playlist cancelled \u2014 no one is giving songs.");
            return;
        }
        String nxt = sharedNextTurn(s);
        if (nxt != null) sendChannel(name + " " + reason + ". " + nxt);
    }

    /** Python _shared_timeout, checked from the bot loop. */
    private void sharedTick(long now) {
        SharedMulti s = shared;
        if (s != null && s.step.equals("collect") && s.turnDeadline > 0 && now >= s.turnDeadline) {
            s.turnDeadline = 0;
            sharedSkip(s, "did not respond in time");
        }
    }

    private String sharedConfirmText(SharedMulti s) {
        StringBuilder b = new StringBuilder("Please confirm the " + s.songs.size() + " songs:");
        for (int i = 0; i < s.songs.size(); i++)
            b.append('\n').append(i + 1).append(". \"").append(s.songs.get(i).q).append("\" \u2014 ").append(s.songs.get(i).by);
        b.append('\n').append(nickOf(s.owner)).append(", reply 1 to confirm, c1 to c").append(s.songs.size())
                .append(" to change a song, or 0 to cancel.");
        return b.toString();
    }

    /** Python _handle_shared_multi. False: not part of the shared playlist (a normal command). */
    private boolean sharedAnswer(int uid, String text, Replier reply) {
        SharedMulti s = shared;
        if (s == null) return false;
        text = text.trim();
        String low = text.toLowerCase(Locale.ROOT);
        if (s.step.equals("collect")) {
            int cur = sharedCurrent(s);
            if (uid != cur && uid != s.owner) return false;
            if (text.equals("0") && uid == s.owner) { sharedEnd(s, "\u274C Shared playlist cancelled."); return true; }
            if (low.equals("skip") || (text.equals("0") && uid == cur)) { sharedSkip(s, "passed"); return true; }
            if (uid != cur) return false; // the host, but not their turn: a normal command
            if (text.isEmpty()) return true;
            String name = nickOf(uid);
            s.songs.add(new SharedSong(text, name, uid));
            s.skips = 0;
            int n = s.songs.size();
            String msg = name + " has given the " + MULTI_ORD[n - 1] + " song request. The title is: \"" + text + "\".";
            if (n < s.total) {
                String nxt = sharedNextTurn(s);
                if (nxt != null) sendChannel(msg + "\n" + sharedProgress(s) + "\n" + nxt);
            } else {
                s.step = "confirm";
                s.turnDeadline = 0;
                sendChannel(msg + "\nAll " + s.total + " songs are in!\n" + sharedConfirmText(s));
            }
            return true;
        }
        if (uid != s.owner) return false;
        if (text.equals("0")) { sharedEnd(s, null); reply.say("\u274C Shared playlist cancelled."); return true; }
        if (s.step.equals("confirm")) {
            if (text.equals("1")) { s.step = "delivery"; reply.say(DELIVERY_ASK_THE); return true; }
            int idx = changeIndex(low, s.total);
            if (idx >= 0) {
                s.step = "change";
                s.changeIdx = idx;
                reply.say("Please give me the new " + MULTI_ORD[idx] + " song.");
                return true;
            }
            reply.say("Reply 1 to confirm, c1 to c" + s.total + " to change a song, or 0 to cancel.");
            return true;
        }
        if (s.step.equals("change")) {
            if (text.isEmpty()) return true;
            s.songs.get(s.changeIdx).q = text;
            s.step = "confirm";
            reply.say(sharedConfirmText(s));
            return true;
        }
        if (s.step.equals("delivery")) {
            String delivery;
            if (text.equals("1")) delivery = "broadcast";
            else if (text.equals("2")) delivery = "channel";
            else { reply.say(DELIVERY_RETRY); return true; }
            List<String> songs = new ArrayList<>();
            List<String> authors = new ArrayList<>();
            for (SharedSong sg : s.songs) { songs.add(sg.q); authors.add(sg.by); }
            sharedEnd(s, null);
            reply.say("\u23F3 Preparing the " + songs.size() + " requests...");
            queueMultiRequests(songs, nickOf(s.owner), s.owner, reply, delivery, authors);
            return true;
        }
        return false;
    }

    /** Python _resolve_song_entry: one song (words or a link), the way p finds it (ytm included). */
    private Track resolveSong(String q, String by) throws Exception {
        Track req = Track.request(q.trim(), by);
        if (isLink(req.query) && !YouTube.isYouTubeHost(req.query)) { req.link = true; req.source = "Link"; }
        return resolveRequest(req);
    }

    /** A request for the queue, made from a song that was just found. */
    private Track requestFor(Track f, String q, String by, int uid) {
        Track it = Track.request(q, by);
        it.resolved = f;
        it.title = f.title;
        it.requestedUid = uid;
        f.request = it;
        return it;
    }

    /** True when nothing plays or is on its way (Python: not is_playing). */
    private boolean playerIdle() { return current == null && loading == null && player.current() == null; }

    /** Python: the next songs go after the playing one, behind the requests and dedications already there. */
    private int insertPos() {
        int pos = pmIndex >= 0 && pmIndex < queue.size() ? pmIndex + 1 : 0;
        while (pos < queue.size() && (queue.get(pos).dedication != null || queue.get(pos).requestGroup)) pos++;
        return pos;
    }

    /** Python _queue_multi_requests: find every song, announce them, then play the first now (nothing
     *  playing) or put them all next, in order. */
    private void queueMultiRequests(List<String> songs, String requester, int uid, Replier reply, String delivery, List<String> authors) {
        lookups.submit(() -> {
            List<Track> found = new ArrayList<>();
            List<String> foundQ = new ArrayList<>();
            List<String> foundBy = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (int i = 0; i < songs.size(); i++) {
                String q = songs.get(i);
                try {
                    Track f = resolveSong(q, requester);
                    found.add(f);
                    foundQ.add(q);
                    foundBy.add(authors != null ? authors.get(i) : requester);
                } catch (Throwable e) {
                    pf.log("Multi-request: resolve error for '" + q + "': " + e.getMessage());
                    failed.add(q);
                }
            }
            post(() -> {
                if (!running) return;
                if (found.isEmpty()) { reply.say("\u274C I couldn't find any of your songs. Please try again."); return; }
                if (!failed.isEmpty()) {
                    StringBuilder b = new StringBuilder("\u26A0 I couldn't find: ");
                    for (int i = 0; i < failed.size(); i++) b.append(i > 0 ? ", " : "").append('"').append(failed.get(i)).append('"');
                    reply.say(b.toString());
                }
                StringBuilder ann = new StringBuilder();
                if (authors != null) {
                    List<String> names = new ArrayList<>();
                    for (String a : foundBy) if (!names.contains(a)) names.add(a);
                    String joined = names.size() == 1 ? names.get(0)
                            : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
                    ann.append("Shared Playlist \u2014 here are the requests of ").append(joined).append(':');
                    for (int i = 0; i < found.size(); i++)
                        ann.append('\n').append(i + 1).append(". \"").append(found.get(i).title).append("\" (").append(foundBy.get(i)).append(')');
                } else {
                    ann.append("Here are the requests of ").append(requester).append(':');
                    for (int i = 0; i < found.size(); i++) ann.append('\n').append(i + 1).append(". \"").append(found.get(i).title).append('"');
                }
                ann.append("\nEnjoy while listening to your request.");
                announce(ann.toString(), delivery);
                List<Track> items = new ArrayList<>();
                for (int i = 0; i < found.size(); i++) {
                    Track it = requestFor(found.get(i), foundQ.get(i), foundBy.get(i), uid);
                    it.requestGroup = true;
                    items.add(it);
                }
                pf.log("Multi-request by " + requester + ": " + items.size() + " songs, " + (playerIdle() ? "playing now" : "queued next"));
                if (playerIdle()) {
                    List<Track> stash = new ArrayList<>(queue);
                    Track first = items.get(0);
                    int rest = items.size() - 1;
                    first.announce = "\u25B6 Now playing \"" + first.title + "\"."
                            + (rest > 0 ? " The other " + rest + " song" + (rest != 1 ? "s" : "") + " will play next." : "");
                    biliList = null;
                    pmPlayNow(first);
                    for (int i = 1; i < items.size(); i++) queue.add(items.get(i));
                    queue.addAll(stash);
                    pmIndex = 0;
                    playItem(first, reply, false);
                } else {
                    int pos = insertPos();
                    for (int k = 0; k < items.size(); k++) queue.add(pos + k, items.get(k));
                    reply.say("\u2705 Queued your " + items.size() + " song" + (items.size() != 1 ? "s" : "") + " as the next songs, in order.");
                    prefetch();
                }
            });
        });
    }

    /** Python _send_announcement: a broadcast (to the channel instead if the server refuses it) or a channel message. */
    private void announce(String text, String delivery) {
        if ("broadcast".equals(delivery) && inChannel) {
            List<String> parts = split(tr(text), 480);
            for (String part : parts) {
                TextMessage msg = new TextMessage();
                msg.nMsgType = TextMsgType.MSGTYPE_BROADCAST;
                msg.nToUserID = 0;
                msg.nChannelID = 0;
                msg.szMessage = bmp(part);
                msg.bMore = false;
                int id = tt.doTextMessage(msg);
                if (id <= 0) {
                    pf.log("Broadcast failed (could not send) \u2014 using a channel message instead.");
                    sendChannel(text);
                    return;
                }
                if (fallbackBroadcasts.size() > 50) fallbackBroadcasts.clear();
                // Python sends the whole text to the channel when a broadcast is refused
                fallbackBroadcasts.put(id, part == parts.get(0) ? text : null);
            }
            return;
        }
        sendChannel(text);
    }

    /** A refused announcement broadcast (CMD_ERROR): Python sends it as a channel message instead. */
    private boolean broadcastRefused(int cmdId, String error) {
        if (!fallbackBroadcasts.containsKey(cmdId)) return false;
        String text = fallbackBroadcasts.remove(cmdId);
        if (text != null) {
            pf.log("Broadcast failed (" + error + ") \u2014 using a channel message instead.");
            sendChannel(text);
        }
        return true;
    }

    /** Python dedicate (ded, dedicate [name]). */
    private void dedStart(int uid, String arg, Replier reply) {
        DedState st = new DedState();
        String recipient = arg.trim();
        if (!recipient.isEmpty()) {
            st.step = "ask_song";
            st.recipient = recipient;
            reply.say("What song would you like to dedicate to " + recipient + "? (Reply 0 to cancel.)");
        } else {
            st.step = "ask_recipient";
            reply.say("Who would you like to dedicate a song to? (Reply 0 to cancel.)");
        }
        dedState.put(uid, st);
    }

    /** Python _handle_dedicate_confirm. */
    private void dedAnswer(int uid, String text, Replier reply) {
        DedState st = dedState.get(uid);
        if (st == null) return;
        text = text.trim();
        if (text.equals("0")) { dedState.remove(uid); reply.say("\u274C Dedication cancelled."); return; }
        switch (st.step) {
            case "ask_recipient":
                st.recipient = text;
                st.step = "ask_song";
                reply.say("What song would you like to dedicate to " + text + "? (Reply 0 to cancel.)");
                return;
            case "ask_song":
                st.song = text;
                st.step = "ask_reason";
                reply.say("What is your message for " + st.recipient + "? (Reply 0 to cancel.)");
                return;
            case "ask_reason":
                st.message = text;
                st.step = "ask_delivery";
                reply.say("How would you like your dedication message to be delivered?\n"
                        + "1 - Broadcast message (sent to everyone on the server)\n"
                        + "2 - Channel message (sent to this channel only)\n"
                        + "Reply 1 or 2, or 0 to cancel.");
                return;
            case "ask_delivery": {
                String c = text.toLowerCase(Locale.ROOT);
                String delivery;
                if (c.equals("1") || c.equals("broadcast")) delivery = "broadcast";
                else if (c.equals("2") || c.equals("channel")) delivery = "channel";
                else { reply.say(DELIVERY_RETRY); return; }
                dedState.remove(uid);
                String from = nickOf(uid);
                reply.say("\u23F3 Looking up \"" + st.song + "\"... it'll be queued as a dedication to " + st.recipient + ".");
                queueDedication(st.song, st.recipient, st.message, from, uid, reply, delivery);
                return;
            }
            default:
                dedState.remove(uid);
        }
    }

    /** Python _queue_dedication: find the song, then play it now (nothing playing) or put it next. */
    private void queueDedication(String song, String to, String message, String from, int uid, Replier reply, String delivery) {
        lookups.submit(() -> {
            Track found = null;
            String err = null;
            try { found = resolveSong(song, from); } catch (Throwable e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final Track f = found;
            final String er = err;
            post(() -> {
                if (!running) return;
                if (f == null) {
                    pf.log("Dedication: " + song + ": " + er);
                    reply.say(er == null || er.toLowerCase(Locale.ROOT).contains("no result") || er.toLowerCase(Locale.ROOT).contains("no official song")
                            ? "No results found for: " + song : "Dedicate error: " + er);
                    return;
                }
                Track it = requestFor(f, song, from, uid);
                it.dedication = new Dedication(from, to, message, delivery);
                pf.log("Dedication by " + from + " to " + to + ": " + f.title + ", " + (playerIdle() ? "playing now" : "queued next"));
                if (playerIdle()) {
                    List<Track> stash = new ArrayList<>(queue);
                    dedicationIntro(it);
                    it.announce = "\u25B6 Now playing \"" + it.title + "\" \u2014 dedicated by " + from + " to " + to + ".";
                    biliList = null;
                    pmPlayNow(it);
                    queue.addAll(stash);
                    pmIndex = 0;
                    playItem(it, reply, false);
                } else {
                    queue.add(insertPos(), it);
                    reply.say("\u2705 Queued \"" + it.title + "\" as the next song \u2014 dedicated by " + from + " to " + to + ".");
                    prefetch();
                }
            });
        });
    }

    /** Python _play_dedication_intro_blocking: the dedication, sent when its song plays. */
    private void dedicationIntro(Track item) {
        Dedication d = item == null ? null : item.dedication;
        if (d == null) return;
        StringBuilder b = new StringBuilder("Song Dedication");
        b.append("\nFrom: ").append(d.from == null || d.from.isEmpty() ? "Someone" : d.from);
        b.append("\nTo: ").append(d.to == null || d.to.isEmpty() ? "Someone" : d.to);
        if (d.message != null && !d.message.trim().isEmpty()) b.append("\nMessage: ").append(d.message.trim());
        if (item.title != null && !item.title.trim().isEmpty()) b.append("\nNow playing: ").append(item.title.trim());
        pf.log("Dedication message (" + d.delivery + ") for " + item.title);
        announce(b.toString(), d.delivery);
    }

    // ------------------------------------------------------------------ 0.18 j, +, -, t, ct (Python 3.3)

    static String fmtTime(double seconds) {
        int s = (int) Math.max(0, seconds);
        int h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, sec) : String.format(Locale.ROOT, "%02d:%02d", m, sec);
    }

    /** Where the listeners are in the playing song, in seconds (-1: nothing playing). */
    private double playPosition() {
        Player.Session s = player.current();
        if (s == null || current == null) return -1;
        // 1.5 fix: during a blend the song fading in is already "now playing": t showed 00:00 / 00:00
        if (s.track != current) return s.heardPositionOf(current);
        return s.heardPosition();
    }

    /** Python get_time_info (t). */
    private String timeInfo() {
        double pos = playPosition();
        if (pos < 0 || current == null) return "Time: 00:00 / 00:00";
        double total = current.live || current.radio ? 0 : current.duration;
        if (total <= 0) return pos > 0 ? "Time: " + fmtTime(pos) + " (Live)" : "Time: 00:00 / 00:00";
        double rem = Math.max(0, total - pos);
        return "Time: " + fmtTime(pos) + " / " + fmtTime(total) + " (Remaining: " + fmtTime(rem) + ")";
    }

    /** Python seek (j, +, -): the same song from a new point (the stream link it already has). */
    private void seekCmd(String cmd, String val, Replier reply) {
        int secs;
        boolean relative = !cmd.equals("j");
        try {
            if (relative) secs = val.isEmpty() ? 15 : Integer.parseInt(val.trim());
            else secs = Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            reply.say(cmd.equals("+") ? "Usage: + 30 (or +30) \u2014 skips ahead 30 seconds; + alone skips 15"
                    : cmd.equals("-") ? "Usage: - 30 (or -30) \u2014 goes back 30 seconds; - alone goes back 15"
                    : "Usage: j 90 (jumps to 1:30; the number is seconds)");
            return;
        }
        double pos = playPosition();
        if (pos < 0 || current == null) { reply.say("Nothing is playing yet."); return; }
        if (current.live || current.radio || current.duration <= 0) { reply.say("\u26A0 This is a live stream, so it can't jump or skip."); return; }
        double target = cmd.equals("+") ? pos + secs : cmd.equals("-") ? pos - secs : secs;
        if (target < 0) target = 0;
        if (target > current.duration - 1) target = Math.max(0, current.duration - 1); // mpv: past the end, the song ends
        Track t = current;
        boolean paused = player.isPaused();
        pf.log("Seek (" + cmd + " " + val + "): " + t.title + " from " + fmtTime(pos) + " to " + fmtTime(target));
        if (!t.isFresh() && t.webpageUrl != null && !t.webpageUrl.isEmpty()) {
            // the stream link may have run out: look the same video up again by its link
            Track req = Track.request(t.webpageUrl, t.requestedBy);
            req.link = true;
            req.bili = t.bili;
            req.requestedUid = t.requestedUid;
            req.title = t.title;
            req.keepTitle = true;
            req.startAt = target;
            holdOnStart = paused;   // 1.0 fix: mpv keeps the pause here too (it used to play on)
            playItem(req, null, false);
        } else {
            xfItem = null;
            xfFrom = null;
            xfStarted = false;
            loadSeq++;
            t.startAt = target;
            loading = t;
            loadingReply = null;
            t.startPaused = paused;   // mpv: a seek keeps the pause (1.0: held from the first block)
            player.play(t);
        }
        if (cmd.equals("+")) reply.say("\u23E9 +" + secs + "s");
        else if (cmd.equals("-")) reply.say("\u23EA -" + secs + "s");
        else { int at = (int) target; reply.say("\u23E9 Jumped to " + (at / 60) + ":" + String.format(Locale.ROOT, "%02d", at % 60)); }
    }

    // ------------------------------------------------------------------ sending

    private void sendPrivate(int uid, String text) { send(TextMsgType.MSGTYPE_USER, uid, 0, text); }

    /** 1.4: Python's identities (username, else nickname, lower case) already greeted in this run. */
    private final java.util.Set<String> motdSent = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** 1.4, copied from Python's _maybe_send_motd: the server's MOTD as a channel message
     *  "Welcome <nick>, <MOTD>", once per person (username, else nickname) per run of the bot.
     *  Not for the bot itself, and not for someone whose username or nickname is on the filter
     *  (Python only greets in the branch where the name check passed). */
    void maybeSendMotd(User u) {
        if (u == null || u.nUserID <= 0 || u.nUserID == tt.getMyUserID()) return;
        String text = cfg.motd == null ? "" : cfg.motd.trim();
        if (text.isEmpty()) return;
        if (jail.containsFilterWord(u.szUsername) != null || jail.containsFilterWord(u.szNickname) != null) return;
        String uname = u.szUsername == null ? "" : u.szUsername;
        String nick = u.szNickname == null ? "" : u.szNickname;
        String identity = (!uname.isEmpty() ? uname : nick).trim().toLowerCase(java.util.Locale.ROOT);
        if (!identity.isEmpty() && !motdSent.add(identity)) return;
        String display = !nick.isEmpty() ? nick : !uname.isEmpty() ? uname : "User " + u.nUserID;
        try { sendChannel("Welcome " + display + ", " + text); } catch (Exception ignored) { }
    }

    private void sendChannel(String text) { send(TextMsgType.MSGTYPE_CHANNEL, 0, tt.getMyChannelID(), text); }

    /** 1.9: the language the bot's messages go out in (the phone's, unless the owner picked one). */
    String lang() {
        try { return pf.botLanguage(cfg.language); } catch (Exception e) { return "en"; }
    }

    /** 1.9: a message in the bot's language, see I18n. */
    String tr(String text) { return I18n.tr(text, lang()); }

    private void send(int type, int toUser, int channel, String text) {
        text = tr(text);
        for (String part : split(text, 480)) {
            TextMessage msg = new TextMessage();
            msg.nMsgType = type;
            msg.nToUserID = toUser;
            msg.nChannelID = channel;
            msg.szMessage = bmp(part);
            msg.bMore = false;
            tt.doTextMessage(msg);
        }
    }

    /** Splits on line breaks so each message stays under TeamTalk's limit. */
    static List<String> split(String text, int max) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : text.split("\n")) {
            while (line.length() > max) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
                out.add(line.substring(0, max));
                line = line.substring(max);
            }
            if (cur.length() + line.length() + 1 > max && cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            if (cur.length() > 0) cur.append('\n');
            cur.append(line);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
}
