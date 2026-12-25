package com.parekoy.bot;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * Plays one song at a time: ffmpeg decodes the YouTube stream to 48 kHz stereo PCM,
 * and each block goes into the TeamTalk voice stream with insertAudioBlock.
 * Same ffmpeg chain as the NVGT build: even loudness (loudnorm) and the soft resampler,
 * the 403 retry for fresh YouTube links, and the volume curve (v*1.8/100)^3 with a limiter.
 */
public class Player {

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 2;
    /** 40 ms blocks. */
    public static final int BLOCK_FRAMES = 1920;
    /** 1.6: inside the player a frame is two 32-bit floats (ffmpeg's f32le), so nothing clips between
     *  stages; it becomes 16-bit only at the very end, with dither, after the true-peak limiter. */
    public static final int FRAME_BYTES = CHANNELS * 4;
    public static final int BLOCK_BYTES = BLOCK_FRAMES * FRAME_BYTES;
    /** How far ahead of the listeners we keep TeamTalk's queue (it holds 3 s at most). */
    static final int LEAD_MS = 600;
    static final int LIVE_LEAD_MS = 400;
    /** 1.5 fix: during a blend, wait for the new song's block while TeamTalk has more than this. */
    static final int NEW_WAIT_FLOOR_MS = 300;
    /** 1.5 fix: at most this much silence is skipped at the start of a song that fades in. */
    static final int LEAD_SILENCE_MAX_MS = 1500;

    /** 1.5 fix: true when a block of 16-bit stereo audio is below about -54 dBFS all through. */
    static boolean silent(byte[] b) {
        for (int i = 0; i + 3 < b.length; i += 4) {
            float v = Dsp.getF(b, i);
            if (v > 0.00195f || v < -0.00195f) return false;   // 64 of 32768, as before
        }
        return true;
    }
    /** 1.5 fix: a song fading in that sends nothing for this long is dropped; the old one comes back up. */
    static volatile long MIX_STALL_MS = 8000;
    static boolean DEBUG_LIVE = Boolean.getBoolean("parekoy.debuglive");
    static boolean DEBUG_BLEND = Boolean.getBoolean("parekoy.debugblend");
    static volatile long dbgUntil;
    void dbg(String m) { if (DEBUG_BLEND && System.currentTimeMillis() < dbgUntil) pf.log("DBG " + m); }
    private static long lastLiveDbg;
    static final int RETRIES_403 = 5;
    /** Waits between 403 retries: short first, since most fresh-link 403s clear quickly. */
    static final long[] RETRY_DELAYS_MS = {300, 700, 1200, 1500, 1500};

    static final String BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";
    static final String LEVEL_FILTER = "loudnorm=I=-14:TP=-1.5:LRA=11";
    /** 1.9.1 crash fix: loudnorm marks the end of the song before it sends its last 3 seconds, and
     *  a resampler right after it then leaves ffmpeg's filter graph with nothing to do while every
     *  input has ended: "Assertion best_input >= 0 failed at fftools/ffmpeg_filter.c:2118", SIGABRT
     *  (code 134), and the last seconds of the song lost. It depends only on the song's length (about
     *  1 song in 20 in tests), with or without crossfade, Equalizer or Atmos (those run in Java).
     *  This filter between the two takes loudnorm's frames in order, end mark last, and changes no
     *  sample (the output is bit-identical). */
    static final String LEVEL_TAIL_FIX = "asetnsamples=n=4096:p=0";
    /** 1.9.3, low-RAM phones only (Android Go, 3 GB or less; Platform.leanMemory): loudnorm keeps
     *  its audio at 192 kHz in doubles, about 50 MB per playing song (measured with six players:
     *  50 MB private each with loudnorm and soxr, 12 MB with this chain, 2 MB with no leveling).
     *  Six bots on a realme C30s were closed by Android for low memory. dynaudnorm with a target
     *  RMS evens songs out at their own sample rate (measured: -14.3 to -14.6 LUFS where loudnorm
     *  gives -13.7 to -13.8, for the same song at three levels). Other phones keep loudnorm. */
    static final String LEVEL_FILTER_LEAN = "dynaudnorm=f=500:g=15:p=0.9:m=30:r=0.2";
    /** 1.6: SoX's resampler at high quality (the Android ffmpeg is built with it), straight to float. */
    static final String RESAMPLE_FILTER = "aresample=48000:resampler=soxr:precision=24";
    /** If an ffmpeg ever lacks soxr: ffmpeg's own resampler at its high-quality settings. */
    static final String RESAMPLE_FILTER_SWR = "aresample=48000:filter_size=128:phase_shift=12:cutoff=0.98:linear_interp=1";
    static volatile boolean noSoxr;

    /** Where the PCM goes: the TeamTalk client. */
    public interface Sink {
        boolean canTransmit();
        /** false when TeamTalk's queue is full or we're not in a channel. */
        boolean insert(int streamId, byte[] pcm, int frames);
        /** Cuts the stream off right away (drops what TeamTalk still has queued). */
        void cut(int newStreamId);
        /** 1.6: true when the channel's codec is mono (the Atmos-style stage then doesn't widen). */
        default boolean monoChannel() { return false; }
    }

    static final int LIVE_RESTARTS = 10;

    public interface Listener {
        void started(Session s);
        void ended(Session s, String error);
        /** A radio station sent a new song title (ICY StreamTitle). */
        default void icyTitle(Session s, String title) {}
        /** 0.9, Python's crossfade monitor: only crossfade + 10 s are left in this song, and no next
         *  song is loading yet. Called again every second until crossfadeTo gives it one. */
        default void nearEnd(Session s, double remaining) {}
        /** 0.9: the next song that was loading for a crossfade failed before it could take over. */
        default void crossfadeFailed(Session outgoing, Session incoming, String error) {}
    }

    /** Python CROSSFADE_PRELOAD_LEAD: the next song is opened this many seconds before the fade starts. */
    public static final double PRELOAD_LEAD = 10;
    /** Python CROSSFADE_MAX_FADE_IN: the next song's fade-in never takes longer than this. */
    public static final double MAX_FADE_IN = 10;
    /** Blocks the next song may decode ahead while it waits for its turn (64 x 40 ms = 2.56 s). */
    static final int HOLD_BLOCKS = 64;
    /** 1.5: the blend for a song someone asks for (p, ap, ah, u, radio, nn/bb, n, b, s...): the song
     *  on now plays on at full volume while the new one is looked up and opened, and when the new
     *  song's audio is ready the two cross over in the server's crossfade time (xf). With xf 0 they
     *  still cross over in this short time, so there's never a hard stop. */
    public static final double BLEND_MIN_SEC = 0.3;

    /** 1.5: how long a blend into a song someone asked for takes: the crossfade setting, or a short
     *  0.3 s fade when crossfade is off. */
    public double blendSec() { double x = crossfadeSec; return x > 0 ? x : BLEND_MIN_SEC; }
    /** 1.5: the new song has this much decoded and waiting (12 x 40 ms) before the blend starts,
     *  so it never runs dry in the middle of the blend. */
    static final int QUICK_READY_BLOCKS = 12;
    /** 1.5: the song on now gave TeamTalk nothing for this long while a new song is ready: switch
     *  straight over instead of waiting for it. */
    static final long BLEND_FORCE_MS = 1500;
    /** Python crossfade_seconds (default 10, xf sets it, 0 = off). */
    private volatile double crossfadeSec = 10;
    public void setCrossfade(double sec) { crossfadeSec = Math.max(0, Math.min(60, sec)); }
    public double crossfade() { return crossfadeSec; }

    private final Platform pf;
    private final Sink sink;
    private final Listener listener;
    private volatile float gain;
    private volatile boolean leveling = true;
    private Session current;
    private int nextStreamId = 1;
    // After a song ends by itself, TeamTalk still has its last moment queued. The next
    // song goes on the same stream id so that tail plays out instead of being cut.
    private int tailStreamId;
    private long tailUntil;

    public Player(Platform pf, Sink sink, Listener listener) {
        this.pf = pf;
        this.sink = sink;
        this.listener = listener;
    }

    /** Python's curve ((v * 1.8 / 100) cubed) up to full scale (about v55). 1.6: above that it bends
     *  smoothly toward +10 dB at v100 instead of +15 dB, so v70 to v100 stay loud but the limiter is
     *  never driven into pumping and crunch. */
    static double GAIN_CEIL_DB = 10;
    public static float gainFor(int volume) {
        double g = volume * 1.8 / 100.0;
        double c = g * g * g;
        if (c <= 1) return (float) c;
        double db = 20 * Math.log10(c);
        return (float) Math.pow(10, GAIN_CEIL_DB * Math.tanh(db / GAIN_CEIL_DB) / 20);
    }

    /** 1.4 instant volume: the gain is applied at the very last step, just before TeamTalk, and a
     *  change also re-sends what listeners haven't heard yet (TeamTalk holds about 3 s) at the new
     *  level, so v is heard at once instead of after TeamTalk's queue plays out. */
    public void setVolume(int v) {
        float g = gainFor(v);
        boolean changed = g != gain;
        gain = g;
        if (changed) volumeChanged = true;
    }
    /** 1.4: set by setVolume; the feeding session re-sends the unheard part at the new level. */
    private volatile boolean volumeChanged;
    /** 2.3: the shortest gap between two volume re-sends. Dragging the volume slider changes the
     *  volume many times a second (2.2 gave Listen Mode the stream's own volume, so its slider
     *  drives setVolume on every step), and every re-send starts a new TeamTalk stream, which drops
     *  the old queue: a 20-step drag restarted the stream 19 times, so the listeners heard the same
     *  moment start over and over. The gain itself still changes on the very next block, so the
     *  volume stays immediate; only the re-send of the queued audio is held back. */
    static final long RESEND_MIN_MS = 250;
    private volatile long lastResendAt;
    /** 1.4: the gain on the last sample sent (the ramp goes from here to gain) and the limiter's
     *  state. Player-wide, because the stream goes on across songs and crossfades. */
    private float outGain = -1f;
    /** 1.6: the output stage, shared by every song so a blend or a handover runs through it unbroken. */
    private final Object outLock = new Object();
    private final Dsp.Limiter limiter = new Dsp.Limiter(SAMPLE_RATE);
    private final Dsp.Output output = new Dsp.Output();
    private float[] outL = new float[0], outR = new float[0];
    private int limStream = -1;
    // ---------------------------------------------------------------- 1.6.1 audio log + safety net
    /** Counters for parekoy_audio.log, reset every 10 s. Written by the player threads; a lost
     *  increment now and then doesn't matter, it's only a log. */
    volatile long procNs, readWaitNs, retries, blocksSent, sentAudioMs, lowQueue, underruns, badSamples, oddReads;
    volatile float peakIn;
    volatile long minQueue = Long.MAX_VALUE;
    volatile int peakOut;
    private long logT0 = System.currentTimeMillis(), lastClipped, lastWarnLoad;
    private volatile java.io.File audioLog;
    private volatile String audioLogName = "";
    /** 1.6.1: true once processing fell behind real time: the limiter skips its 4x peak search and
     *  new songs use ffmpeg's lighter resampler (swr) instead of soxr. */
    private volatile boolean light = Boolean.getBoolean("parekoy.light");
    { if (light) limiter.light = true; }
    private static final Object AUDIO_LOG_LOCK = new Object();
    static final long AUDIO_LOG_MS = 10000;
    /** Processing (EQ, volume, limiter, dither) using more than this share of real time switches to light. */
    static final double LIGHT_LOAD = Double.parseDouble(System.getProperty("parekoy.lightLoad", "0.30"));

    /** Where parekoy_audio.log goes (the Parekoy folder) and the name on its lines (the server). */
    public void setAudioLog(java.io.File dir, String name) {
        audioLog = dir == null ? null : new java.io.File(dir, "parekoy_audio.log");
        audioLogName = name == null ? "" : name;
    }
    public boolean lightMode() { return light; }

    private void goLight(String why) {
        if (light) return;
        light = true;
        synchronized (outLock) { limiter.light = true; }
        noSoxr = true;
        pf.log("Audio: " + why + "; switching to the lighter sound path (swr resampler, simple peak limiter)");
        writeAudioLine("SWITCHED TO LIGHT PATH: " + why);
    }

    /** Every 10 s while music goes out: one line in parekoy_audio.log, and the safety-net check. */
    private void audioTick(Session s) {
        long now = System.currentTimeMillis();
        long wall = now - logT0;
        if (wall < AUDIO_LOG_MS) return;
        logT0 = now;
        double load = procNs / (wall * 1e6);
        double ffWait = readWaitNs / (wall * 1e6);
        long clippedNow;
        float maxRed;
        synchronized (outLock) { clippedNow = output.clipped; maxRed = limiter.maxReductionDb; limiter.maxReductionDb = 0; }
        long clips = clippedNow - lastClipped;
        lastClipped = clippedNow;
        String line = String.format(java.util.Locale.ROOT,
                "%s | got %s | resampler %s%s | processing %.1f%% of real time | ffmpeg wait %.0f%% | sent %d ms in %d ms (%d blocks, %d retried) | queue %d ms (lowest %d), low %d, underruns %d | peak in %.1f dBFS, out %.1f dBFS, limiter max %.1f dB, clipped %d | bad samples %d, odd reads %d",
                s == null ? "-" : trunc(s.track.title, 40), s == null ? "-" : s.format(),
                s == null || s.usedSoxr ? "soxr" : "swr", light ? " (light path on)" : "",
                100 * load, 100 * ffWait, sentAudioMs, wall, blocksSent, retries,
                s == null ? -1 : s.leadNow(), minQueue == Long.MAX_VALUE ? -1 : minQueue, lowQueue, underruns,
                peakIn > 0 ? 20 * Math.log10(peakIn) : -120.0, peakOut > 0 ? 20 * Math.log10(peakOut / 32768.0) : -120.0,
                maxRed, clips, badSamples, oddReads);
        long ur = underruns;
        procNs = 0; readWaitNs = 0; retries = 0; blocksSent = 0; sentAudioMs = 0; lowQueue = 0; underruns = 0;
        badSamples = 0; oddReads = 0; peakIn = 0; peakOut = 0; minQueue = Long.MAX_VALUE;
        writeAudioLine(line);
        // the safety net: the phone can't keep up with the full chain, so lighten it instead of crackling
        if (!light && load > LIGHT_LOAD) goLight(String.format(java.util.Locale.ROOT, "processing took %.0f%% of real time", 100 * load));
        else if (!light && ur >= 3 && ffWait > 0.85)
            goLight("ffmpeg couldn't keep up (" + ur + " underruns in 10 s)");
    }

    private static String trunc(String t, int n) { return t == null ? "" : t.length() <= n ? t : t.substring(0, n - 1) + "…"; }

    void writeAudioLine(String line) {
        java.io.File f = audioLog;
        if (f == null) return;
        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date());
        synchronized (AUDIO_LOG_LOCK) {
            try {
                if (f.length() > 512 * 1024) {
                    java.io.File old = new java.io.File(f.getParentFile(), "parekoy_audio.old.log");
                    old.delete();
                    f.renameTo(old);
                }
                try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f, true), java.nio.charset.StandardCharsets.UTF_8)) {
                    w.write(ts + " [" + audioLogName + "] " + line + "\n");
                }
            } catch (Throwable ignored) { }
        }
    }

    /** For the tests and the log: how hard the limiter worked. */
    public String limiterStats() {
        synchronized (outLock) {
            long fr = Math.max(1, limiter.frames);
            return String.format(java.util.Locale.ROOT, "limiter active %.1f%% of the time, max %.1f dB, clipped samples %d, gain movement %.1f dB/s",
                    100.0 * limiter.reducedFrames / fr, limiter.maxReductionDb, output.clipped, limiter.moveDb * SAMPLE_RATE / fr);
        }
    }
    /** 1.4: a volume change ramps over 40 ms, so it doesn't click. */
    static final int GAIN_RAMP_FRAMES = SAMPLE_RATE * 40 / 1000;
    public void setLeveling(boolean on) { leveling = on; }

    /** 0.16, Python x: the song holds where it is (nothing more is sent to TeamTalk) until x again.
     *  A new song or s clears it, so a new song never starts silent. */
    private volatile boolean userPaused;

    /** 0.16: pause (true) or resume (false) the song that is playing. */
    public void setPaused(boolean p) { userPaused = p; }

    public boolean isPaused() { return userPaused; }

    // 0.19 Bot Clock (Python announce_time_now): the spoken time goes over the music, or plays on its
    // own when nothing is playing or the song is paused. 0.23: the music is no longer turned down
    // (0.19-0.22 dropped it to 15%); it stays at full volume and the voice is added on top. Only
    // where the two together would go past full scale, a soft limit rounds the peaks off.
    static final float VOICE_DUCK = 1.0f;
    private static final float SOFT_KNEE = 24576f;
    private final Object voiceLock = new Object();
    private short[] voice;
    private int voicePos;
    private Thread voiceIdle;

    // 0.21: live sound over the music (Mic Talk-Through, Merge Server)
    private final java.util.concurrent.CopyOnWriteArrayList<LiveMix> lives = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addLive(LiveMix m) { if (m != null && !lives.contains(m)) lives.add(m); startIdleVoice(); }

    public void removeLive(LiveMix m) { lives.remove(m); }

    /** Call when a live input starts getting sound, so it is sent even with nothing playing. */
    public void liveWoke() { startIdleVoice(); }

    boolean liveActive() { if (gemini.hasVoice()) return true; for (LiveMix m : lives) if (m.active()) return true; return false; }

    private boolean liveOn() { if (gemini.isOn() || gemini.speaking()) return true; for (LiveMix m : lives) if (m.isOn()) return true; return false; }

    /** 1.8: Gemini's voice, mixed into the clean output (see GeminiVoice). */
    final GeminiVoice gemini = new GeminiVoice();
    private final Dsp.Limiter idleLimiter = new Dsp.Limiter(SAMPLE_RATE);
    private final Dsp.Output idleOutput = new Dsp.Output();
    private final float[] idleL = new float[SAMPLE_RATE / 25], idleR = new float[SAMPLE_RATE / 25];
    private int idleLimId = -1;

    /** 1.8: Gemini talks with no song playing: its voice through a limiter of its own, once per piece.
     *  1.8.1: the idle block is 16-bit stereo (4 bytes a frame), not the float blocks of the music
     *  path (8 bytes a frame); 1.8 read it as float and ran past its end (the BotClockVoice crash).
     *  It is now read as 16-bit, so the Bot Clock voice already in it is kept and nothing is dropped. */
    void mixGeminiIdle(byte[] out, int frames, int id) {
        if (!gemini.hasVoice() && !gemini.speaking()) return;
        int n = Dsp.splitS16(out, frames, idleL, idleR);
        if (n <= 0) return;
        gemini.mix(idleL, idleR, n, false);
        if (id != idleLimId) { idleLimId = id; idleLimiter.reset(0f, 0f); }
        idleLimiter.process(idleL, idleR, n);
        idleOutput.toS16(idleL, idleR, n, out);
    }

    private long idleErrAt;

    /** 1.8.1: a bad piece in the idle voice path is logged (at most every 10 s) and skipped; it never stops the app. */
    private void idleError(String where, Throwable e) {
        long now = System.currentTimeMillis();
        if (now - idleErrAt < 10000) return;
        idleErrAt = now;
        StackTraceElement[] st = e.getStackTrace();
        try { pf.log("Audio: skipped one piece of the voice-only sound (" + where + ": " + e + (st.length > 0 ? " at " + st[0] : "") + ")"); }
        catch (Throwable ignored) { }
    }

    private void mixLiveInto(byte[] out, int frames) { for (LiveMix m : lives) m.mixInto(out, frames); }

    public void say(short[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        synchronized (voiceLock) { voice = pcm; voicePos = 0; }
        startIdleVoice();
    }

    boolean voiceBusy() { synchronized (voiceLock) { return voice != null && voicePos < voice.length; } }
    boolean voiceBusyNow() { return voiceBusy(); }

    private synchronized boolean musicFlowing() {
        return current != null && current.isAlive() && !userPaused && current.firstInsert != 0 && sink.canTransmit();
    }

    private float voiceGain() { return Math.max(0.05f, Math.min(1f, gain <= 0 ? 0.5f : gain)); }

    /** 0.23: an HLS playlist link (YouTube live manifests, or a link to a .m3u8). */
    static boolean looksHls(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        if (u.contains("/hls_playlist/") || u.contains("/hls_variant/")) return true; // YouTube live (not its DASH manifests)
        int q = u.indexOf('?');
        String path = q >= 0 ? u.substring(0, q) : u;
        return path.endsWith(".m3u8") || path.contains(".m3u8/");
    }

    /** 0.23: music + voice, unchanged below SOFT_KNEE; above it the peak is rounded off (tanh) instead of clipping. */
    static float softLimit(float x) {
        float a = Math.abs(x);
        if (a <= SOFT_KNEE) return x;
        float room = 32767f - SOFT_KNEE;
        float y = SOFT_KNEE + room * (float) Math.tanh((a - SOFT_KNEE) / room);
        return x < 0 ? -y : y;
    }

    /** Mixes the next voice samples over a block (0.23: music at full volume); returns how many samples it used. */
    int mixVoiceInto(byte[] out, int frames) {
        synchronized (voiceLock) {
            if (voice == null || voicePos >= voice.length) return 0;
            int n = Math.min(frames * CHANNELS, voice.length - voicePos);
            float vg = voiceGain();
            for (int i = 0; i < frames * CHANNELS; i++) {
                if (i >= n) break; // the rest of the block is music only: leave it as it is
                int lo = out[2 * i] & 0xff, hi = out[2 * i + 1];
                float m = (short) ((hi << 8) | lo) * VOICE_DUCK;
                m += voice[voicePos + i] * vg;
                int v = clamp(softLimit(m));
                out[2 * i] = (byte) v;
                out[2 * i + 1] = (byte) (v >> 8);
            }
            return n;
        }
    }

    void voiceAdvance(int n) {
        if (n <= 0) return;
        synchronized (voiceLock) {
            voicePos += n;
            if (voice != null && voicePos >= voice.length) { voice = null; voicePos = 0; }
        }
    }

    /** Sends the voice alone while no music is going out (idle, paused, or the song still loading). */
    private synchronized void startIdleVoice() {
        if (voiceIdle != null && voiceIdle.isAlive()) return;
        voiceIdle = new Thread(this::idleVoiceLoop, "BotClockVoice");
        voiceIdle.setDaemon(true);
        voiceIdle.start();
    }

    private void idleVoiceLoop() {
        int id = -1;
        long t0 = 0, sent = 0;
        final int frames = SAMPLE_RATE / 25; // 40 ms
        byte[] out = null;
        int n = 0;
        try {
            while (voiceBusy() || liveOn()) {
                if (out == null && !voiceBusy() && !liveActive()) { Thread.sleep(40); id = -1; continue; }
                if (musicFlowing() || !sink.canTransmit()) {
                    if (id > 0 && musicFlowing() && liveOn()) { id = -1; out = null; Thread.sleep(50); continue; }
                    // the song's own feed mixes the rest; a new stream for us next time
                    if (id > 0 && musicFlowing()) return;
                    Thread.sleep(50);
                    continue;
                }
                if (id < 0) { id = freshStreamId(); t0 = System.currentTimeMillis(); sent = 0; out = null; }
                if (sent - (System.currentTimeMillis() - t0) > 400) { Thread.sleep(10); continue; }
                if (out == null) {
                    // 1.8.1: the block is made once; when TeamTalk's queue is full the same block is sent
                    // again, so Gemini's voice isn't used up twice and the limiter runs once per block
                    out = new byte[frames * CHANNELS * 2];
                    n = 0;
                    try { n = mixVoiceInto(out, frames); } catch (RuntimeException e) { idleError("Bot Clock voice", e); voiceAdvance(frames * CHANNELS); }
                    try { mixGeminiIdle(out, frames, id); } catch (RuntimeException e) { idleError("Gemini voice", e); }
                    try { mixLiveInto(out, frames); } catch (RuntimeException e) { idleError("live sound", e); }
                    if (n == 0 && !liveOn()) break;
                }
                if (sink.insert(id, out, frames)) { voiceAdvance(n); sent += 40; out = null; }
                else Thread.sleep(20);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable e) {
            // 1.8.1: never let this thread take the app down; the next sound starts it again
            idleErrAt = 0;
            idleError("voice-only sound stopped", e);
        }
    }

    public synchronized Session play(Track t) {
        // 0.26: s after x - Python's mpv stays paused, so the next song loads but is held
        userPaused = t.startPaused;
        stopInternal();
        int id;
        if (tailStreamId > 0 && System.currentTimeMillis() < tailUntil) id = tailStreamId;
        else id = nextStreamId++;
        tailStreamId = 0;
        current = new Session(t, id);
        current.start();
        return current;
    }

    /** 0.14 rs: drops the audio TeamTalk still has queued (a new stream replaces it), so it isn't
     *  played into a connection that is closing. The song itself stays where it is. */
    public synchronized void dropQueued() {
        try { sink.cut(nextStreamId++); } catch (Throwable ignored) { }
    }

    public synchronized void stop() {
        userPaused = false;
        stopInternal();
        if (tailStreamId > 0) {
            tailStreamId = 0;
            sink.cut(nextStreamId++);
        }
    }

    /** The song ended by itself: let what TeamTalk has queued play out. */
    public synchronized void finished(Session s) {
        if (current != s) return;
        current = null;
        tailStreamId = s.streamId;
        tailUntil = System.currentTimeMillis() + 5000;
    }

    public synchronized Session current() { return current; }

    private synchronized int freshStreamId() { return nextStreamId++; }

    /** 0.9, Python start_crossfade: opens the next song now, held back (decoding at most 2.5 s
     *  ahead) while this one plays. When only the crossfade is left, this song fades out (cos)
     *  while the next fades in (sin, at most 10 s): an equal-power crossfade, mixed here into the
     *  one TeamTalk stream. When this song's audio ends, the next takes over on the same stream,
     *  so there's no gap. Returns the held session, or null when there's nothing to fade from. */
    public synchronized Session crossfadeTo(Session out, Track next) {
        if (out == null || out != current || out.incoming != null || out.cancelled) return null;
        Session in = new Session(next, out.streamId);
        in.held = true;
        out.incoming = in;
        in.start();
        return in;
    }

    /** Drops a held next song (xf 0, or the next song changed). 1.5: a song someone asked for that
     *  is blending in stays; a fade already going comes back up to full volume instead of fading
     *  the song on now out to silence. */
    public synchronized void cancelCrossfade() {
        if (current != null && current.incoming != null && !current.incoming.quick) {
            Session inc = current.incoming;
            current.incoming = null;
            if (current.mixing) current.unmix = true;
            cancelChain(inc);
        }
    }

    /** 1.5: a session, the one waiting behind it, and so on. */
    private static void cancelChain(Session s) {
        while (s != null) {
            Session n = s.incoming;
            s.incoming = null;
            s.cancel();
            s = n;
        }
    }

    /**
     * 1.5 quick blend: next opens now, held (decoding at most 2.5 s ahead), while the song on now
     * keeps playing at full volume. As soon as next has its first audio decoded and waiting, the
     * song on now fades out (cos) while next fades in (sin) over sec, mixed into the one TeamTalk
     * stream; what TeamTalk still had queued of the old song is sent again with the blend in it,
     * so the change is heard at once, not seconds later. The newest request wins: one waiting is
     * dropped, and during a fade (a crossfade or another blend) next waits behind the song fading
     * in, and that fade is cut short to sec. Returns null when there's nothing to blend from (play
     * it the normal way then).
     */
    public synchronized Session blendTo(Session out, Track next, double sec) {
        if (out == null || out != current || out.cancelled || !out.startedFlag || out.decodeDone
                || userPaused || out.pausedForServer || !sink.canTransmit()) return null;
        long frames = Math.max(1, (long) (sec * SAMPLE_RATE));
        Session base = out;
        while (base.mixing && base.incoming != null && !base.incoming.cancelled && !base.incoming.failed) {
            base.hurryFrames = frames;
            base = base.incoming;
        }
        if (base.incoming != null) {
            Session old = base.incoming;
            base.incoming = null;
            cancelChain(old);
            pf.log("Blend: " + old.track.title + " won't play; a newer request came in");
        }
        if (base.mixing) base.unmix = true; // what it was fading into is gone: back up to full volume
        out.lingering = false;
        Session in = new Session(next, base.streamId);
        in.held = true;
        in.quick = true;
        in.blendFrames = frames;
        base.incoming = in;
        in.start();
        return in;
    }

    /** 1.5: n, b and s: the song on now keeps playing until the next one blends in over it. The
     *  bot stops it (stop()) if nothing comes. */
    public synchronized void linger() {
        if (current != null && !current.lingering) { current.lingering = true; lingerAt = System.currentTimeMillis(); }
    }
    private long lingerAt;

    /** 1.5: ms since the song on now was left to play on (n, b, s), or -1 when it wasn't. */
    public synchronized long lingering(long now) {
        return current != null && current.lingering && !current.cancelled ? now - lingerAt : -1;
    }

    /** 1.5: s is a song blending in (or waiting to) behind the song on now. */
    public synchronized boolean inBlend(Session s) {
        if (s == null || !s.quick || s.cancelled) return false;
        for (Session c = current; c != null; c = c.incoming) if (c.incoming == s) return true;
        return false;
    }

    /** 1.5, once a second: a new song that never gets audio is stopped (its error goes to the bot
     *  the usual way), and one that's ready while the song on now has stopped sending switches
     *  straight over, so a stalled song can't hold it back. */
    public synchronized void blendTick(long now) {
        Session s = current;
        if (s == null || s.cancelled) return;
        for (Session m = s; m != null && m.mixing && !m.fadeDone; m = m.incoming) {
            Session in = m.incoming;
            if (in == null || in.cancelled || in.failed || in.decodeDone || !in.startedFlag || !in.hold.isEmpty()) continue;
            if (now - in.lastRead > MIX_STALL_MS && in.abortReason == null) {
                pf.log("Blend: " + in.track.title + " stopped sending in the middle of the fade; " + m.track.title + " comes back up");
                abort(in, "it stopped sending (nothing for " + (now - in.lastRead) / 1000 + " s)");
            }
            break;
        }
        Session q = s.incoming;
        while (q != null && s.mixing) { s = q; q = q.incoming; }
        if (q == null || !q.quick || q.cancelled || q.failed) return;
        if (!q.startedFlag) {
            if (q.isAlive() && now - q.createdAt > NOT_STARTED_MS) {
                pf.log("Blend: " + q.track.title + " didn't start; stopping that try");
                abort(q, "it didn't start (no audio came in " + (now - q.createdAt) / 1000 + " s)");
            }
            return;
        }
        if (s != current || s.mixing || userPaused || !sink.canTransmit() || s.pausedForServer) return;
        if (now - s.lastFed < BLEND_FORCE_MS && s.isAlive()) return;
        pf.log("Blend: " + s.track.title + " stopped sending; switching straight to " + q.track.title);
        s.incoming = null;
        s.cancel();
        current = q;
        q.streamId = nextStreamId++;
        q.lastFed = now;
        q.held = false;
        q.notifyStarted();
    }

    /** The outgoing song's audio ended: the held next song takes over on the same stream. */
    private boolean promote(Session out) {
        Session in;
        synchronized (this) {
            in = out.incoming;
            if (current != out || in == null || in.cancelled || in.failed) return false;
            out.incoming = null;
            current = in;
            in.firstInsert = out.firstInsert;
            in.lastFed = System.currentTimeMillis(); // 1.1 watchdog: the new song starts its own clock
            in.sentMs = out.sentMs;
            in.evtQueueMs = out.evtQueueMs;
            in.evtTime = out.evtTime;
            in.sentAtEvt = out.sentAtEvt;
            in.recent = out.recent;
            in.recentMs = out.recentMs;
            in.streamId = out.streamId;
            if (in.incoming != null) in.incoming.streamId = in.streamId; // 1.5: a blend waiting behind it
            in.held = false;
        }
        pf.log("Crossfade: " + out.track.title + " handed over to " + in.track.title
                + (out.mixing ? "" : " (it wasn't ready in time to fade, so it starts after)"));
        if (in.startedFlag) in.notifyStarted();
        return true;
    }

    private void stopInternal() {
        if (current != null) {
            Session s = current;
            Session inc = s.incoming;
            s.incoming = null;
            cancelChain(inc); // 1.5: and a blend waiting behind it
            s.cancel();
            current = null;
            if (s != Thread.currentThread()) {
                try { s.join(500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            // A fresh stream id makes TeamTalk drop the old song's queue at once.
            sink.cut(nextStreamId++);
        }
    }

    /** TeamTalk's CLIENTEVENT_AUDIOINPUT: how much it still has queued for this stream. */
    public void onAudioInput(int streamId, int queueMs, int elapsedMs) {
        Session s;
        synchronized (this) { s = current; }
        if (s != null && s.streamId == streamId) s.progress(queueMs);
    }

    static final int TEST_SONG_SECONDS = Integer.getInteger("parekoy.test.songSeconds", 0);
    static final int TEST_LIVE_CUT = Integer.getInteger("parekoy.test.liveCut", 0);

    List<String> ffmpegArgs(Track t, boolean level) {
        List<String> a = new ArrayList<>();
        a.add("-hide_banner"); a.add("-nostdin");
        addEndMarker(a);
        if (t.radio) {
            // verbose, with the level on each line, so the station's song titles
            // ("Metadata update for StreamTitle: ...") can be read; errors are picked out below
            a.add("-loglevel"); a.add("level+verbose"); a.add("-nostats");
        } else if (t.duration <= 0 && !t.live) {
            // 0.9: a direct audio link (u/q with an .mp3) comes without a length; ffmpeg's
            // "Duration:" line gives it, so the crossfade knows when to start (mpv knows it in Python).
            a.add("-loglevel"); a.add("level+info"); a.add("-hide_banner"); a.add("-nostats");
        } else {
            a.add("-loglevel"); a.add("error");
        }
        boolean http = t.streamUrl.startsWith("http");
        if (http) {
            a.add("-user_agent"); a.add(t.userAgent.isEmpty() ? BROWSER_UA : t.userAgent);
            if (!t.headers.isEmpty()) { a.add("-headers"); a.add(t.headers); }
            if (!t.cookies.isEmpty()) { a.add("-cookies"); a.add(t.cookies); }   // 0.26: cookies.txt
            a.add("-reconnect"); a.add("1");
            a.add("-reconnect_streamed"); a.add("1");
            a.add("-reconnect_delay_max"); a.add("5");
            // 1.1: a connection that goes quiet (the server stops sending, the phone's network
            // hangs) used to leave ffmpeg waiting forever with no error, and the bot said "playing"
            // with nothing going out. Now a read that waits 8 s reconnects, and a dropped connection
            // (not only a closed one) is reconnected.
            a.add("-reconnect_on_network_error"); a.add("1");
            a.add("-rw_timeout"); a.add(String.valueOf(RW_TIMEOUT_US));
            // 1.4 Proxy setting: YouTube's stream through the phone's local proxy, which goes on
            // through the user's HTTP or SOCKS5 proxy (ffmpeg itself can't do SOCKS or a login)
            if (ProxyBridge.forUrl(t.streamUrl)) { a.add("-http_proxy"); a.add(ProxyBridge.localUrl()); }
        }
        if (http && looksHls(t.streamUrl)) {
            // 0.23: YouTube live audio comes as HLS whose segments are AAC in files named seg.ts.
            // The phone's ffmpeg (7.1.1) refuses that ("detected format aac ... mismatches allowed
            // extensions") and every live failed with "Invalid data found when processing input".
            // extension_picky is an option of the hls demuxer only, so it's set with -f hls.
            a.add("-f"); a.add("hls");
            a.add("-extension_picky"); a.add("0");
        }
        if (http && t.startAt <= 0 && t.duration > 0 && !t.live && !t.radio
                && t.streamUrl.split("[?#]", 2)[0].toLowerCase(java.util.Locale.ROOT).endsWith(".mp3")) {
            // 1.3: an MP3 file (Aparat Music) from the start, with its length known: ffmpeg
            // otherwise opens a second connection to read the tag at the end of the file before
            // it plays, 2.5 s from a far server (Iran). A jump (startAt > 0) still seeks normally.
            a.add("-seekable"); a.add("0");
        }
        // 2.14: a timestamp past the end of the song (a bad t=, or a shorter video) plays from the
        // start instead of seeking past the end and finishing at once.
        if (t.startAt > 0 && t.duration > 0 && t.startAt >= t.duration - 1) t.startAt = 0;
        if (t.startAt > 0) { a.add("-ss"); a.add(String.format(java.util.Locale.ROOT, "%.2f", t.startAt)); }
        a.add("-i"); a.add(t.streamUrl);
        a.add("-vn");
        // Linux tests only (never set on Android): play each song for at most this many seconds,
        // so a long autoplay run gets through many songs.
        if (TEST_LIVE_CUT > 0 && t.live && !t.radio) { a.add("-t"); a.add(String.valueOf(TEST_LIVE_CUT)); } // tests: a live drop
        if (TEST_SONG_SECONDS > 0 && !t.radio && !t.live) {
            a.add("-t"); a.add(String.valueOf(TEST_SONG_SECONDS));
            if (t.duration <= 0 || t.duration > TEST_SONG_SECONDS) t.duration = TEST_SONG_SECONDS;
        }
        boolean lean = pf != null && pf.leanMemory();
        // 1.9.3: a low-RAM phone also starts on ffmpeg's lighter resampler (its slow CPU runs many bots)
        String rs = noSoxr || lean ? RESAMPLE_FILTER_SWR : RESAMPLE_FILTER;
        String af = (level && !t.live) ? (lean ? LEVEL_FILTER_LEAN : LEVEL_FILTER) + "," + LEVEL_TAIL_FIX + "," + rs : rs;
        a.add("-af"); a.add(af);
        a.add("-f"); a.add("f32le");
        a.add("-ar"); a.add(String.valueOf(SAMPLE_RATE));
        a.add("-ac"); a.add(String.valueOf(CHANNELS));
        a.add("pipe:1");
        return a;
    }

    /** 1.1: a network read that waits this long (microseconds) makes ffmpeg reconnect (8 s, before the 12 s watchdog). */
    static final long RW_TIMEOUT_US = 8_000_000L;
    /** 1.1 watchdog: the playing song sent TeamTalk nothing for this long while it should have. */
    public static volatile long STALL_MS = 12000;
    /** 1.1 watchdog: a song that hasn't sent its first audio after this long is stopped (it then
     *  goes the usual way of a song that couldn't play: a fresh lookup, or the next song). */
    public static volatile long NOT_STARTED_MS = 45000;

    /** 1.1: what the watchdog found. */
    public static final class Stall {
        public final Session session;
        public final String why;
        /** TeamTalk took no audio (not ffmpeg): a new stream, then a reconnect, fix it. */
        public final boolean teamTalk;
        /** The song never sent its first audio. */
        public final boolean notStarted;
        Stall(Session s, String why, boolean teamTalk, boolean notStarted) {
            this.session = s; this.why = why; this.teamTalk = teamTalk; this.notStarted = notStarted;
        }
    }

    /**
     * 1.1 watchdog, called about once a second: the song says it's playing (started, not paused,
     * in the channel) but nothing has gone to TeamTalk for {@link #STALL_MS}. Says why, or null.
     */
    public synchronized Stall checkStall(long now) {
        Session s = current;
        if (s == null || s.cancelled || s.held) return null;
        if (userPaused || !sink.canTransmit() || s.pausedForServer) { s.lastFed = now; return null; }
        if (!s.startedFlag) {
            if (s.isAlive() && now - s.createdAt > NOT_STARTED_MS && now - s.lastFed > NOT_STARTED_MS)
                return new Stall(s, "no audio came in " + (now - s.createdAt) / 1000 + " s", false, true);
            return null;
        }
        long quiet = now - s.lastFed;
        if (quiet < STALL_MS) return null;
        String secs = quiet / 1000 + " s";
        if (!s.isAlive()) return new Stall(s, "the player stopped without ending the song (" + secs + ")", false, false);
        if (now - s.lastRead >= STALL_MS && !s.decodeDone)
            return new Stall(s, "ffmpeg sent no audio for " + secs + " (the stream stalled or its link ran out)", false, false);
        return new Stall(s, "TeamTalk took no audio for " + secs + " (queue " + s.lead() + " ms)", true, false);
    }

    /** 1.1: stops a song that never started; it ends with this error the usual way. */
    public void abort(Session s, String why) {
        s.abortReason = why;
        Process p = s.proc;
        if (p != null) killHard(p);
    }

    /** 1.5.1 fix: ffmpeg stuck reading a stream that stopped sending can ignore a plain destroy
     *  (SIGTERM) until the connection times out, so the song blending in wasn't dropped for a long
     *  time. destroyForcibly (SIGKILL) where there is one (Android 8+ and Java), else destroy. */
    /** 1.9: ffmpeg writes "progress=end" to stderr once it has written all of its output, just
     *  before it closes. With it, a crash while ffmpeg closes (the youtubedl-android package's
     *  libsoxr/libvidstab clean-up, SIGSEGV at 0x8 under exit(), seen on a Samsung A04s) can be
     *  told apart from a real failure in the middle of a song. -stats_period 600: no progress
     *  lines in between for any normal song. */
    static void addEndMarker(List<String> a) {
        a.add("-progress"); a.add("pipe:2"); a.add("-stats_period"); a.add("600");
    }

    /** A line of ffmpeg's -progress report (key=value), not an error line. */
    static boolean isProgressLine(String l) {
        return l.matches("[a-z_0-9]+=.*");
    }

    /** An exit code that means ffmpeg was ended by a signal (a crash): Java reports 128 + the signal,
     *  older Android the bare signal number (SIGILL, SIGABRT, SIGBUS, SIGFPE, SIGSEGV). */
    /** 1.9.1: ffmpeg's process id, for the crash log (Process.pid() is Java 9 / Android 13). */
    static long pidOf(Process p) {
        try { return (Long) Process.class.getMethod("pid").invoke(p); } catch (Throwable ignored) { }
        for (Class<?> c = p.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField("pid");
                f.setAccessible(true);
                return ((Number) f.get(p)).longValue();
            } catch (Throwable ignored) { }
        }
        return -1;
    }

    /** 1.9.1: the command line for the log: links cut at '?' (signed, long), headers and cookies hidden. */
    static String describeArgs(List<String> args) {
        StringBuilder b = new StringBuilder("ffmpeg");
        boolean hide = false;
        for (String a : args) {
            String v = a;
            if (hide) v = "(hidden)";
            else if (a.startsWith("http://") || a.startsWith("https://")) {
                int q = a.indexOf('?');
                if (q > 0) v = a.substring(0, q) + "?...";
                if (v.length() > 160) v = v.substring(0, 160) + "...";
            }
            hide = a.equals("-headers") || a.equals("-cookies") || a.equals("-http_proxy");
            b.append(' ');
            b.append(v.contains(" ") || v.isEmpty() ? "\"" + v + "\"" : v);
        }
        return b.toString();
    }

    static boolean crashExit(int code) {
        return (code > 128 && code < 128 + 32 && code != 128 + 9 && code != 128 + 15)
                || code == 4 || code == 6 || code == 7 || code == 8 || code == 11;
    }

    /** 1.9: how many times ffmpeg crashed while closing after it had delivered everything (ignored). */
    public static final java.util.concurrent.atomic.AtomicInteger closingCrashes = new java.util.concurrent.atomic.AtomicInteger();

    static void killHard(Process p) {
        // by reflection: Android 7 has no destroyForcibly, and a direct call would fail there
        try { Process.class.getMethod("destroyForcibly").invoke(p); } catch (Throwable e) { p.destroy(); }
    }

    public class Session extends Thread {
        public final Track track;
        /** The TeamTalk stream; a song that takes over in a crossfade gets the old song's. */
        public volatile int streamId;
        private volatile boolean cancelled;
        private volatile Process proc;
        private volatile boolean startedFlag;
        // pacing, from TeamTalk's own queue reports
        private volatile int evtQueueMs = -1;
        private volatile long evtTime;
        private volatile long sentAtEvt;
        private volatile long sentMs;
        private volatile long firstInsert;
        // 1.1 watchdog: when the song last gave TeamTalk audio, and when ffmpeg last gave the song audio
        final long createdAt = System.currentTimeMillis();
        volatile long lastFed = createdAt, lastRead = createdAt;
        volatile String abortReason;
        /** 1.1: ffmpeg ended with an error partway (an expired link, a dropped connection); null if not. */
        public volatile String brokeOff;
        /** 1.9.1 safety net: ffmpeg's filter graph aborted (best_input). The song goes on from where it
         *  stopped even near its end (ParekoyBot), since the lost part is the song's last seconds. */
        public volatile boolean graphCrash;
        private float limGain = 1f;
        // 0.12: Python's equalizer chain, one per song like each mpv player has its own; before the volume
        private final Equalizer.Processor eq = new Equalizer.Processor(SAMPLE_RATE);
        private float[] eqL = new float[0], eqR = new float[0];
        private Equalizer.Settings eqLogged;
        // 0.9 crossfade
        /** A next song opened ahead of time: it decodes into hold and waits for its turn. */
        volatile boolean held;
        volatile boolean failed;
        private volatile boolean notified;
        /** The next song, held, while this one plays out. */
        volatile Session incoming;
        final java.util.concurrent.ArrayBlockingQueue<byte[]> hold = new java.util.concurrent.ArrayBlockingQueue<>(HOLD_BLOCKS);
        volatile boolean mixing;
        /** 0.10: ffmpeg is done with this song (to its end, or it broke off): nothing more will reach hold. */
        volatile boolean decodeDone;
        /** 0.10: feed() is waiting for the server to come back (0.16: or for x to resume). */
        private volatile boolean pausedForServer;
        /** 0.16: the hold began with x (not a lost connection). */
        private boolean heldByUser;
        /** 0.14: the last REPLAY_MAX_MS of audio handed to TeamTalk, and how much of it nobody heard
         *  yet when the connection went (restart or drop): that part is sent again on the way back. */
        private java.util.ArrayDeque<byte[]> recent = new java.util.ArrayDeque<>();
        private long recentMs;
        private volatile long replayMs;
        /** 0.10: this song has faded all the way out while the next one came in: stop decoding it and
         *  hand over now, instead of decoding silence until a length that may have been guessed wrong. */
        private volatile boolean fadeDone;
        /** 1.5 fix: frames of silence skipped at the start of this song when it faded in. */
        volatile long leadSkipped;
        volatile boolean leadTrimDone;
        /** 1.5 fix: handed over to the next song (it plays on; this one only shuts its ffmpeg). */
        private volatile boolean promoted;
        private volatile long decodedFrames;
        private long mixPos, mixLen;
        private volatile long fadeInPos, fadeInLen;
        private long lastNearEnd;
        /** 1.5: a song someone asked for, blended in quickly over the song on now (see blendTo). */
        volatile boolean quick;
        volatile long blendFrames;
        /** 1.5: a newer request came in during this song's fade: cut what's left of it to this. */
        volatile long hurryFrames;
        /** 1.5: what this song was fading into is gone: come back up to full volume. */
        volatile boolean unmix;
        /** 1.5: n, b, s: the bot moved on, and this plays until the next song blends in. */
        volatile boolean lingering;
        /** 1.5: the fade going on is a quick blend (not the end of the song). */
        private boolean mixQuick;

        Session(Track t, int streamId) {
            super("parekoy-player-" + streamId);
            setDaemon(true);
            this.track = t;
            this.streamId = streamId;
        }

        public boolean hasStarted() { return startedFlag; }
        public boolean isQuick() { return quick; }
        public boolean isLingering() { return lingering; }
        public boolean isCancelled() { return cancelled; }

        /** Seconds into the song that have been decoded (a resumed song starts at its resume point). */
        public double decodedSeconds() { return decodedFrames / (double) SAMPLE_RATE; }

        /** Roughly where the listeners are now: decoded minus what TeamTalk still has queued. */
        public double position() { return Math.max(0, decodedSeconds() - lead() / 1000.0); }
        /** 0.18 t, j, + and -: where the listeners are. The song plays in real time from the first
         *  block TeamTalk got (the same estimate the pause uses); TeamTalk's queue report runs about
         *  2.4 s short on the test server, so position() alone reads ahead of what's heard. */
        public double heardPosition() {
            double pos = position();
            long fi = firstInsert;
            if (fi == 0) return pausedForServer ? Math.max(0, decodedSeconds() - replayMs / 1000.0) : pos;
            long unheard = sentMs - (System.currentTimeMillis() - fi);
            if (unheard <= 0) return pos;
            return Math.max(0, Math.min(pos, decodedSeconds() - unheard / 1000.0));
        }

        /** The next song held for a crossfade, if any. */
        public Session incoming() { return incoming; }

        /** 1.5 fix (t during a blend): where the listeners are in the song fading in after this one:
         *  the part of it mixed in so far, less what TeamTalk hasn't played yet. -1 when it isn't one. */
        public double heardPositionOf(Track t) {
            Session in = incoming;
            if (in == null || in.track != t) return -1;
            long fi = firstInsert;
            long unheard = fi == 0 ? 0 : Math.max(0, sentMs - (System.currentTimeMillis() - fi));
            double start = Math.max(0, t.startAt);
            double mixed = mixing ? (in.fadeInPos + in.leadSkipped) / (double) SAMPLE_RATE : 0;
            return Math.max(start, start + mixed - unheard / 1000.0);
        }

        private synchronized void notifyStarted() {
            if (notified) return;
            notified = true;
            listener.started(this);
        }

        void cancel() {
            cancelled = true;
            Process p = proc;
            // 1.9: SIGKILL, not SIGTERM: a killed ffmpeg runs none of its exit clean-up, which is
            // where the youtubedl-android ffmpeg crashes (we don't want its output any more anyway)
            if (p != null) killHard(p);
            interrupt();
        }

        void progress(int queueMs) {
            evtQueueMs = queueMs;
            evtTime = System.currentTimeMillis();
            sentAtEvt = sentMs;
        }

        @Override public void run() {
            String error = null;
            boolean level = leveling;
            decodedFrames = (long) (Math.max(0, track.startAt) * SAMPLE_RATE);
            try {
                int tries = 0;
                int liveRestarts = 0;
                while (!cancelled) {
                    long t0 = System.currentTimeMillis();
                    Attempt r = runFfmpeg(level);
                    if (cancelled) break;
                    if (fadeDone) break; // 1.5: faded out into the next song (a station too: no reconnect)
                    if (track.radio && (r.bytes > 0 || startedFlag)) {
                        // The station dropped. Like the Python bot's live restart: open it again,
                        // up to 10 times in a row (a restart that plays a minute resets the count).
                        if (System.currentTimeMillis() - t0 > 60000) liveRestarts = 0;
                        if (liveRestarts < LIVE_RESTARTS) {
                            liveRestarts++;
                            pf.log("Radio stream dropped" + (r.err.isEmpty() ? "" : " (" + r.err + ")")
                                    + "; reconnecting, try " + liveRestarts + " of " + LIVE_RESTARTS);
                            firstInsert = 0;
                            lastFed = lastRead = System.currentTimeMillis() + 3000; // reconnecting, not stalled
                            Thread.sleep(3000);
                            continue;
                        }
                        error = "the station stopped sending audio";
                        break;
                    }
                    if (track.live && (r.bytes > 0 || startedFlag) && !track.webpageUrl.isEmpty()) {
                        // 0.20, YouTube Live: like Python's live restart, a drop gets a fresh link
                        // (a live link stops working after some hours) and plays on, up to 10 times
                        // in a row; when YouTube says the stream isn't live anymore, the song ends.
                        if (System.currentTimeMillis() - t0 > 60000) liveRestarts = 0;
                        if (liveRestarts < LIVE_RESTARTS) {
                            liveRestarts++;
                            pf.log("Live stream dropped" + (r.err.isEmpty() ? "" : " (" + r.err + ")")
                                    + "; getting a fresh link, try " + liveRestarts + " of " + LIVE_RESTARTS);
                            Thread.sleep(2000);
                            if (cancelled) break;
                            try {
                                Track fresh = YouTube.resolve(pf, track.webpageUrl);
                                if (!fresh.live) { pf.log("The live stream has ended"); break; }
                                track.streamUrl = fresh.streamUrl;
                                track.headers = fresh.headers;
                                track.cookies = fresh.cookies;
                                track.userAgent = fresh.userAgent;
                            } catch (Exception e) {
                                pf.log("Live stream: no fresh link (" + e.getMessage() + "); trying the old one");
                            }
                            firstInsert = 0;
                            lastFed = lastRead = System.currentTimeMillis();
                            continue;
                        }
                        error = "the live stream stopped sending audio";
                        break;
                    }
                    if (r.bytes > 0) {
                        if (r.exit != 0 && !r.err.isEmpty() && !fadeDone) pf.log("ffmpeg ended with code " + r.exit + ": " + r.err);
                        if (r.exit != 0 && !fadeDone && !cancelled) brokeOff = r.err.isEmpty() ? "ffmpeg code " + r.exit : r.err;
                        // 1.1: an expired link can also end ffmpeg cleanly (code 0) partway through
                        else if (!fadeDone && !cancelled && !track.live && !track.radio && track.duration > 30
                                && decodedSeconds() < track.duration - 8)
                            brokeOff = "the stream ended at " + (int) decodedSeconds() + " s of " + (int) track.duration + " s"
                                    + (r.err.isEmpty() ? "" : " (" + r.err + ")");
                        break; // played (to the end, or the stream broke off)
                    }
                    if (r.bytes == 0 && (r.err.contains("CANNOT LINK") || r.err.contains("cannot locate symbol"))
                            && pf.ffmpegLibsFailed(r.err)) {
                        pf.log("ffmpeg didn't start with the closing-crash fix (" + r.err + "); starting it without");
                        continue;
                    }
                    if (!noSoxr && r.bytes == 0 && r.err.toLowerCase(java.util.Locale.ROOT).contains("soxr")) {
                        pf.log("ffmpeg has no soxr here; using its own high-quality resampler");
                        noSoxr = true;
                        continue;
                    }
                    if (level && r.err.contains("No such filter")) {
                        pf.log("ffmpeg has no loudnorm here; playing without even loudness");
                        level = false;
                        continue;
                    }
                    if (r.err.contains("403") && tries < RETRIES_403) {
                        tries++;
                        pf.log("403 Forbidden on a fresh link, retry " + tries + " of " + RETRIES_403);
                        Thread.sleep(RETRY_DELAYS_MS[Math.min(tries, RETRY_DELAYS_MS.length) - 1]);
                        continue;
                    }
                    error = abortReason != null ? abortReason
                            : r.err.isEmpty() ? "ffmpeg gave no audio (code " + r.exit + ")" : r.err;
                    break;
                }
                // 1.5.1 fix: a song blending in that the watchdog stopped (nothing for MIX_STALL_MS), or
                // whose stream broke off, while it was still held in the blend: it fails now. It used
                // to wait here for a turn that never came, so the old song stayed at the volume the
                // fade had reached and the bot kept saying the dropped song was playing.
                if (held && error == null && (abortReason != null || (quick && brokeOff != null)))
                    error = abortReason != null ? abortReason : "the stream broke off (" + brokeOff + ")";
                decodeDone = true;
                if (error == null && startedFlag) {
                    // A held next song that decoded to its end: wait for its turn, then play what it kept.
                    while (held && !cancelled) Thread.sleep(20);
                    drainHold();
                }
            } catch (InterruptedException e) {
                // stopped
            } catch (Throwable e) {
                // 1.1: Throwable, not Exception: an Error here used to end the thread with no
                // "ended", and the bot kept saying "playing"
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            decodeDone = true;
            if (promoted) return; // 1.5 fix: the next song took over the moment the blend ended
            if (cancelled) return;
            if (held) {
                // The next song failed before its turn: the song playing goes on and ends normally.
                failed = true;
                listener.crossfadeFailed(null, this, error == null ? "no audio" : error);
                return;
            }
            if (incoming != null && promote(this)) return; // the next song took over, no gap
            listener.ended(this, error);
        }

        private class Attempt { int exit; long bytes; String err = ""; volatile boolean sawEnd; boolean closingCrash; }

        private Attempt runFfmpeg(boolean level) throws IOException, InterruptedException {
            Attempt at = new Attempt();
            usedSoxr = !noSoxr && !(pf != null && pf.leanMemory());   // 1.6.1 log: the resampler this song's ffmpeg really got
            final List<String> args = ffmpegArgs(track, level);
            final Process p = pf.startFfmpeg(args);
            proc = p;
            final long pid = pidOf(p);
            final LinkedList<String> errTail = new LinkedList<>();
            final LinkedList<String> rawTail = new LinkedList<>();   // 1.9.1: for the crash log
            Thread errReader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = br.readLine()) != null) {
                        if (isProgressLine(l)) {
                            if (l.equals("progress=end")) at.sawEnd = true;
                            continue;
                        }
                        synchronized (rawTail) { rawTail.add(l); if (rawTail.size() > 40) rawTail.removeFirst(); }
                        if (track.radio) {
                            int k = l.indexOf("Metadata update for StreamTitle:");
                            if (k >= 0) {
                                String title = l.substring(k + "Metadata update for StreamTitle:".length()).trim();
                                if (!title.isEmpty() && !cancelled) listener.icyTitle(this, title);
                                continue;
                            }
                            int e = l.indexOf("[error] ");
                            if (e < 0) e = l.indexOf("[fatal] ");
                            if (e < 0) continue; // verbose chatter
                            l = l.substring(0, e) + l.substring(e + 8);
                        } else if (l.startsWith("[")) {
                            // level+info (a link without a length): read Duration, keep only errors
                            int d = l.indexOf("Duration: ");
                            if (d >= 0 && track.duration <= 0) {
                                java.util.regex.Matcher dm = java.util.regex.Pattern.compile("(\\d+):(\\d\\d):(\\d\\d(?:\\.\\d+)?)").matcher(l.substring(d + 10));
                                if (dm.lookingAt()) {
                                    double sec = Integer.parseInt(dm.group(1)) * 3600 + Integer.parseInt(dm.group(2)) * 60 + Double.parseDouble(dm.group(3));
                                    if (sec > 0) track.duration = sec;   // the whole file, as position() counts from 0
                                }
                            }
                            int e = l.indexOf("[error] ");
                            if (e < 0) e = l.indexOf("[fatal] ");
                            if (e < 0) continue;
                            l = l.substring(0, e) + l.substring(e + 8);
                        }
                        synchronized (errTail) { errTail.add(l); if (errTail.size() > 8) errTail.removeFirst(); }
                    }
                } catch (IOException ignored) { }
            }, "ffmpeg-stderr");
            errReader.setDaemon(true);
            errReader.start();
            if (cancelled) killHard(p);
            InputStream in = p.getInputStream();
            byte[] buf = new byte[BLOCK_BYTES];
            boolean ended = false;   // 1.0: the loop finished on its own (end of song, cancel, fade)
            try {
                while (!cancelled && !fadeDone) {
                    long tw = System.nanoTime();
                    int n = readFully(in, buf);
                    readWaitNs += System.nanoTime() - tw;
                    if (n <= 0) break;
                    if (n % FRAME_BYTES != 0) oddReads++;
                    lastRead = System.currentTimeMillis();
                    int frames = n / FRAME_BYTES;
                    if (frames == 0) break;
                    long te = System.nanoTime();
                    applyEq(buf, frames);   // 1.4: the volume is applied later, in feed()
                    procNs += System.nanoTime() - te;
                    decodedFrames += frames;
                    if (!startedFlag) {
                        startedFlag = true;
                        if (!held) notifyStarted();
                    }
                    deliver(buf, frames);
                    if (!held && startedFlag && !notified) notifyStarted();
                    at.bytes += n;
                    if (n < BLOCK_BYTES) break;
                }
                ended = true;
            } finally {
                // 1.0 fix: an error in the middle (an interrupt, a TeamTalk audio error) skipped the
                // destroy, so ffmpeg kept running, or waitFor() hung on its full pipe.
                if (cancelled || fadeDone || !ended) killHard(p);
                at.exit = p.waitFor();
                errReader.join(1000);
            }
            if (at.exit != 0 && at.sawEnd && crashExit(at.exit)) {
                // 1.9: ffmpeg had written all of its audio ("progress=end") and crashed while
                // closing. The song came out whole: a normal end, not a failure, skip or restart.
                int n = closingCrashes.incrementAndGet();
                pf.log("ffmpeg crashed while closing, after the song was fully decoded (code " + at.exit
                        + ", " + n + " so far); treated as a normal end");
                at.exit = 0;
                at.closingCrash = true;
            }
            synchronized (errTail) { at.err = pickError(errTail); }
            // 1.9.1: keep this run (command line and its last lines) for the crash log, and put a
            // real crash of the decoder in the log with both, since Android's crash record has neither
            List<String> tail;
            synchronized (rawTail) { tail = new ArrayList<>(rawTail); }
            String cmd = describeArgs(args);
            try { pf.ffmpegRun(pid, cmd, at.exit, tail); } catch (Throwable ignored) { }
            if (at.exit != 0 && !at.closingCrash && crashExit(at.exit) && !cancelled && !fadeDone) {
                pf.log("ffmpeg (pid " + pid + ") crashed with code " + at.exit + " on " + track.title
                        + " after " + String.format(java.util.Locale.ROOT, "%.1f", decodedSeconds()) + " s. Command: " + cmd);
                int from = Math.max(0, tail.size() - 12);
                for (int i = from; i < tail.size(); i++) pf.log("ffmpeg said: " + tail.get(i));
                if (at.err.contains("best_input")) graphCrash = true;
            }
            return at;
        }

        /** A held song keeps its blocks; a playing one plays them (after anything it kept). */
        private void deliver(byte[] buf, int frames) throws InterruptedException {
            if (held) {
                byte[] copy = java.util.Arrays.copyOf(buf, frames * FRAME_BYTES);
                while (held && !cancelled) {
                    if (hold.offer(copy, 50, java.util.concurrent.TimeUnit.MILLISECONDS)) return;
                }
                if (cancelled) return;
                drainHold();
                play(copy, frames);
                return;
            }
            drainHold();
            play(buf, frames);
        }

        private void drainHold() throws InterruptedException {
            byte[] b;
            while (!cancelled && !fadeDone && (b = hold.poll()) != null) play(b, b.length / FRAME_BYTES);
        }

        /** Fade-in (if this song came in by a crossfade), then the crossfade mix, then TeamTalk. */
        private void play(byte[] buf, int frames) throws InterruptedException {
            if (fadeDone) return; // 1.5: already faded out into the next song
            if (unmix) doUnmix();
            if (fadeInPos < fadeInLen) rampIn(buf, frames);
            Session q = incoming;
            if (q != null && q.quick && !mixing && (q.failed || q.cancelled)) {
                synchronized (Player.this) { if (incoming == q) incoming = null; } // its error went to the bot
                q = null;
            }
            if (q != null && q.quick) {
                // 1.5 quick blend: start it the moment the new song has audio waiting
                if (!mixing && q.startedFlag && !q.failed && !q.cancelled
                        && (q.decodeDone || q.hold.size() >= QUICK_READY_BLOCKS) && beginQuick(q)) {
                    if (resendBlended(q)) { handOver(); return; } // the whole blend went out: this block is never heard
                }
            } else checkCrossfade();
            if (mixing && hurryFrames > 0) applyHurry();
            Session in = incoming;
            if (mixing && mixQuick && (in == null || in.failed || in.cancelled)) {
                doUnmix(); // 1.5: the song blending in broke off: this one comes back up, never silence
                synchronized (Player.this) { if (incoming == in) incoming = null; }
                in = null;
            }
            if (mixing && in != null && !fadeDone && in.decodeDone && in.hold.isEmpty() && !in.failed && !in.cancelled
                    && in.abortReason == null && in.brokeOff == null && in.startedFlag) {
                // 1.5.1: the new song is shorter than the fade and has all been mixed in: the fade
                // ends here (it can't move on without the new song's audio) and the queue goes on.
                fadeDone = true;
                pf.log("Crossfade: " + in.track.title + " ended inside the fade; " + track.title + " stops here");
                double g0 = Math.cos(Math.PI / 2 * Math.min(1.0, mixPos / (double) Math.max(1, mixLen)));
                for (int f = 0; f < frames; f++) { // from where the fade is down to 0 over this block, no click
                    double g = g0 * (1 - (f + 1) / (double) frames);
                    int i = f * FRAME_BYTES;
                    Dsp.putF(buf, i, (float) (Dsp.getF(buf, i) * g));
                    Dsp.putF(buf, i + 4, (float) (Dsp.getF(buf, i + 4) * g));
                }
                feed(buf, frames);
                handOver();
                return;
            }
            if (mixing && in != null) {
                // 1.5 fix: wait for the next song's block only while TeamTalk has enough queued, so a
                // slow or broken next song can't starve the stream the listeners hear (nextIn).
                byte[] ib = nextIn(in);
                if (DEBUG_BLEND && ib == null) dbg("mix: no block from " + in.track.title + " at mixPos " + mixPos);
                mix(buf, frames, ib, in);
                if (mixPos >= mixLen && !in.cancelled && !in.failed && in.startedFlag && !fadeDone) {
                    fadeDone = true;
                    pf.log("Crossfade: " + track.title + " has faded out");
                }
            } else if (mixing) {
                fadeOutOnly(buf, frames);
            }
            feed(buf, frames);
            if (fadeDone) handOver();
        }

        /** 1.5: starts the quick blend into in (it's still the one waiting, and still wanted). */
        private boolean beginQuick(Session in) {
            synchronized (Player.this) {
                if (incoming != in || in.cancelled || cancelled || current != this) return false;
                mixLen = Math.max(1, in.blendFrames);
                mixPos = 0;
                in.fadeInLen = mixLen;
                in.fadeInPos = 0;
                mixing = true;
                mixQuick = true;
                lingering = false;
            }
            dbgUntil = System.currentTimeMillis() + 9000;
            pf.log(String.format(java.util.Locale.ROOT, "Blend: %s fades out and %s fades in over %.1f s (%d ms after it was asked for)",
                    track.title, in.track.title, mixLen / (double) SAMPLE_RATE, System.currentTimeMillis() - in.createdAt));
            in.notifyStarted(); // the bot says Now Playing and moves on now: the new song is what's heard
            return true;
        }

        /** 1.5: TeamTalk still has a few seconds of this song queued that nobody has heard yet. A
         *  new stream drops them and they're sent again with the blend mixed in, so the blend is
         *  heard right away; the listeners' clock goes on without a break, as with a volume change.
         *  True when the blend finished inside what was sent again. */
        private boolean resendBlended(Session in) throws InterruptedException {
            if (firstInsert == 0 || !sink.canTransmit() || userPaused) {
                pf.log("Blend: not sent again (" + (firstInsert == 0 ? "nothing sent yet" : "paused or off the server") + ")");
                return false;
            }
            long unheard = sentMs - (System.currentTimeMillis() - firstInsert);
            long again = Math.max(0, Math.min(unheard, recentMs));
            if (again < 80) { // almost nothing queued: the blend is heard at once anyway
                pf.log("Blend: nothing to send again (unheard " + unheard + " ms, kept " + recentMs + " ms)");
                return false;
            }
            java.util.ArrayList<byte[]> blocks = new java.util.ArrayList<>();
            long got = 0;
            while (!recent.isEmpty() && got < again) {
                byte[] b = recent.pollLast();
                blocks.add(0, b);
                long ms = blockMsOf(b);
                got += ms;
                recentMs -= ms;
            }
            int id = freshStreamId();
            if (cancelled) return false;
            streamId = id;
            in.streamId = id;
            sentMs -= got;
            sentAtEvt -= got;
            volumeChanged = false; // what's sent again already has the volume as it is now
            pf.log("Blend: " + got + " ms of " + track.title + " that listeners hadn't heard yet are sent again with the blend in them");
            for (byte[] b : blocks) {
                if (cancelled || in.cancelled) return false;
                int fr = b.length / FRAME_BYTES;
                byte[] c = b.clone();
                // ahead of the listeners here, so the new song may take a little longer for its block
                byte[] ib = nextIn(in);
                if (DEBUG_BLEND && ib == null) dbg("resend: no block from " + in.track.title + " at mixPos " + mixPos + " hold " + in.hold.size());
                mix(c, fr, ib, in); // no block: the old song goes on at the volume it's at
                insertPaced(c, fr);
                remember(c, blockMsOf(c));
                if (mixPos >= mixLen && !in.cancelled && !in.failed) {
                    fadeDone = true;
                    pf.log("Blend: " + track.title + " has faded out");
                    return true;
                }
            }
            return false;
        }

        /** 1.5: a newer request came in during this fade: what's left of it takes at most
         *  hurryFrames, from the volume it's at now (no jump). */
        private void applyHurry() {
            long hf = hurryFrames;
            hurryFrames = 0;
            long rem = mixLen - mixPos;
            if (mixLen <= 0 || rem <= hf) return;
            double p = mixPos / (double) mixLen;
            long nl = (long) Math.ceil(hf / Math.max(0.01, 1 - p));
            mixPos = (long) (p * nl);
            mixLen = Math.max(mixPos + 1, nl);
            pf.log("Blend: the fade out of " + track.title + " is cut short for a newer request");
        }

        /** 1.5: the song this one was fading into is gone: from the volume it's at now, back up to
         *  full over half a second. */
        private void doUnmix() {
            unmix = false;
            if (!mixing || fadeDone) return;
            double g = Math.cos(Math.PI / 2 * Math.min(1.0, mixPos / (double) Math.max(1, mixLen)));
            mixing = false;
            mixQuick = false;
            mixPos = 0;
            long len = SAMPLE_RATE / 2;
            fadeInLen = len;
            fadeInPos = (long) (len * Math.asin(Math.max(0, Math.min(1, g))) * 2 / Math.PI);
            pf.log("Blend: " + track.title + " comes back up to full volume");
        }

        /** Python's crossfade monitor and _start_fade_ramps, on the decoded position. */
        private void checkCrossfade() {
            double cf = crossfadeSec;
            if (cf <= 0 || track.live || track.radio || track.duration <= 0 || mixing) return;
            double rem = track.duration - decodedSeconds();
            Session in = incoming;
            if (in == null) {
                if (rem > 0 && rem <= cf + PRELOAD_LEAD) {
                    long now = System.currentTimeMillis();
                    if (now - lastNearEnd >= 1000) {
                        lastNearEnd = now;
                        listener.nearEnd(this, rem);
                    }
                }
                return;
            }
            if (rem <= cf && in.startedFlag && !in.failed) {
                double fade = Math.max(0.5, Math.min(cf, rem));
                mixLen = (long) (fade * SAMPLE_RATE);
                mixPos = 0;
                in.fadeInLen = (long) (Math.min(fade, MAX_FADE_IN) * SAMPLE_RATE);
                in.fadeInPos = 0;
                mixing = true;
                pf.log(String.format(java.util.Locale.ROOT, "Crossfade: %.1f s left, fading out %s and fading in %s over %.1f s",
                        rem, track.title, in.track.title, fade));
            }
        }

        /** The incoming song's sin ramp, for the part of its fade-in left after it took over. */
        private void rampIn(byte[] b, int frames) {
            long pos = fadeInPos, len = fadeInLen;
            for (int f = 0; f < frames; f++) {
                double g = Math.sin(Math.PI / 2 * Math.min(1.0, (pos + f) / (double) len));
                int i = f * FRAME_BYTES;
                Dsp.putF(b, i, (float) (Dsp.getF(b, i) * g));
                Dsp.putF(b, i + 4, (float) (Dsp.getF(b, i + 4) * g));
            }
            fadeInPos = pos + frames;
        }

        /** Equal power: this song cos 1 to 0, the next sin 0 to 1, summed. 1.6: in float, so the sum may
         *  go over full scale here; the one true-peak limiter at the end takes care of it smoothly. */
        private void mix(byte[] b, int frames, byte[] ib, Session in) {
            int inFrames = ib == null ? 0 : ib.length / FRAME_BYTES;
            long ip = in.fadeInPos, il = Math.max(1, in.fadeInLen);
            // 1.5 fix: the fade moves on only with the new song's audio. When its block isn't there
            // yet (a slow stream, or the burst sent again outrunning ffmpeg), the old song goes on at
            // the volume it's at, so the blend never fades into silence and keeps its full length.
            for (int f = 0; f < frames; f++) {
                float go = (float) Math.cos(Math.PI / 2 * Math.min(1.0, (mixPos + Math.min(f, inFrames)) / (double) mixLen));
                int i = f * FRAME_BYTES;
                float l = Dsp.getF(b, i) * go;
                float r = Dsp.getF(b, i + 4) * go;
                if (f < inFrames) {
                    float gi = (float) Math.sin(Math.PI / 2 * Math.min(1.0, (ip + f) / (double) il));
                    l += Dsp.getF(ib, i) * gi;
                    r += Dsp.getF(ib, i + 4) * gi;
                }
                Dsp.putF(b, i, l);
                Dsp.putF(b, i + 4, r);
            }
            mixPos += inFrames;
            in.fadeInPos = ip + inFrames;
        }

        /** 1.5 fix: the next block of the song fading in. Waits for it while TeamTalk still has more
         *  than NEW_WAIT_FLOOR_MS of audio queued (so the blend keeps pace with the new song), and
         *  gives up (null: the old song goes on at its volume for this block) before anyone would
         *  hear a gap. */
        private byte[] nextIn(Session in) throws InterruptedException {
            byte[] ib = nextInRaw(in);
            // 1.5 fix: a song that starts with silence (many YouTube uploads have 0.2 to 1 s of it)
            // would leave that much silence after a short fade. Its silent opening is skipped when it
            // starts from the beginning, up to LEAD_SILENCE_MAX_MS, so the blend lands on its music.
            while (ib != null && !in.leadTrimDone) {
                if (in.track.startAt > 0 || in.fadeInPos > 0 || in.leadSkipped >= SAMPLE_RATE * LEAD_SILENCE_MAX_MS / 1000
                        || !silent(ib)) {
                    if (in.leadSkipped > 0) pf.log("Blend: skipped " + in.leadSkipped * 1000L / SAMPLE_RATE + " ms of silence at the start of " + in.track.title);
                    in.leadTrimDone = true;
                    break;
                }
                in.leadSkipped += ib.length / FRAME_BYTES;
                ib = nextInRaw(in);
            }
            return ib;
        }

        private byte[] nextInRaw(Session in) throws InterruptedException {
            byte[] ib = in.hold.poll();
            while (ib == null && !in.decodeDone && !in.cancelled && !in.failed && !cancelled) {
                long fi = firstInsert;
                if (fi == 0 || sentMs - (System.currentTimeMillis() - fi) < NEW_WAIT_FLOOR_MS) {
                    ib = in.hold.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                    break;
                }
                ib = in.hold.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            return ib;
        }

        /** 1.5 fix: the blend is done: the new song takes over right away, not after this song's
         *  ffmpeg has been shut down (that took 0.1 to 1 s, heard as a gap when little was queued). */
        private void handOver() {
            if (!promoted && promote(this)) promoted = true;
        }

        /** Mixing, but the next song was dropped: just finish fading this one out. */
        private void fadeOutOnly(byte[] b, int frames) {
            for (int f = 0; f < frames; f++) {
                double go = Math.cos(Math.PI / 2 * Math.min(1.0, (mixPos + f) / (double) Math.max(1, mixLen)));
                int i = f * FRAME_BYTES;
                Dsp.putF(b, i, (float) (Dsp.getF(b, i) * go));
                Dsp.putF(b, i + 4, (float) (Dsp.getF(b, i + 4) * go));
            }
            mixPos += frames;
        }

        private void feed(byte[] buf, int frames) throws InterruptedException {
            long blockMs = frames * 1000L / SAMPLE_RATE;
            byte[] copy = null, out = null;
            int vn = 0, outStream = -1;
            while (!cancelled) {
                boolean userHold = userPaused;
                if (!sink.canTransmit() || userHold) {
                    // Lost the server: hold the song where it is until we're back in the channel.
                    // 0.16: x holds it the same way, and the same code sends on from there.
                    if (!pausedForServer) heldByUser = userHold && sink.canTransmit();
                    if (!pausedForServer && firstInsert != 0) {
                        // 0.14: TeamTalk gets the audio ahead of time (about 3.5 s on the test server),
                        // and whatever listeners hadn't heard yet when the connection went is lost.
                        // Audio plays in real time from the first block, so that's what was sent
                        // minus the time since then. It's sent again first when we're back.
                        long unheard = sentMs - (System.currentTimeMillis() - firstInsert);
                        replayMs = Math.max(0, Math.min(unheard, recentMs));
                        if (heldByUser) {
                            // 0.16 x: what TeamTalk still has queued would keep playing for a few
                            // seconds; a new stream id drops it, so the pause is heard at once.
                            // That part is sent again on resume, so nothing is skipped.
                            try { sink.cut(freshStreamId()); } catch (Throwable ignored) { }
                            pf.log("Paused (x): " + track.title + " holds where it is");
                        }
                    }
                    evtQueueMs = -1;
                    firstInsert = 0;
                    pausedForServer = true;
                    lastFed = System.currentTimeMillis(); // holding on purpose, not stalled
                    Thread.sleep(100);
                    continue;
                }
                if (pausedForServer) {
                    // 0.10: back in the channel. TeamTalk's clock for the old stream kept running while
                    // we were away, so it would throw away (play instantly) as many seconds of what we
                    // send next as the drop lasted: the song would jump ahead, or a crossfade would be
                    // cut short. A new stream id starts TeamTalk on a fresh clock, so the song goes on
                    // from where it was paused. A song fading in moves to the new stream with it.
                    pausedForServer = false;
                    int id = freshStreamId();
                    if (cancelled) return;
                    streamId = id;
                    Session in = incoming;
                    if (in != null) in.streamId = id;
                    pf.log((heldByUser ? "Resumed (x): new TeamTalk stream, " : "Back on the server: new TeamTalk stream, ")
                            + track.title + " goes on from where it paused"
                            + (replayMs > 0 ? " (" + replayMs + " ms that listeners hadn't heard yet are sent again)" : ""));
                    if (replayMs > 0) {
                        // the newest blocks that add up to replayMs, oldest first
                        java.util.ArrayList<byte[]> again = new java.util.ArrayList<>();
                        long got = 0;
                        java.util.Iterator<byte[]> it = recent.descendingIterator();
                        while (it.hasNext() && got < replayMs) {
                            byte[] b = it.next();
                            again.add(0, b);
                            got += (b.length / FRAME_BYTES) * 1000L / SAMPLE_RATE;
                        }
                        replayMs = 0;
                        for (byte[] b : again) insertPaced(b, b.length / FRAME_BYTES);
                    }
                }
                if (volumeChanged) { resendAtNewVolume(); out = null; }
                if (lead() > LEAD_MS || liveHold()) { Thread.sleep(10); continue; }
                // 1.6.1: the block goes through the output stage (volume, limiter, dither) ONCE, and a
                // refused insert (TeamTalk's queue full, which happens on most blocks) sends the very
                // same bytes again. 1.6 ran the limiter again on every retry; its 3 ms look-ahead then
                // held the refused copy, so the block TeamTalk took began with a jump: a click every
                // 40 ms, heard as static. A new stream (a volume re-send, a drop) processes it afresh.
                if (out == null || outStream != streamId) {
                    if (copy == null) {
                        copy = new byte[frames * FRAME_BYTES];
                        System.arraycopy(buf, 0, copy, 0, copy.length);
                    }
                    // 0.19: the spoken time goes over a copy, so a replay after x or a drop has only the music
                    // 1.4: what's remembered is before the volume, so a re-send can use the new volume
                    long tp = System.nanoTime();
                    out = applyOutGain(copy, frames);
                    procNs += System.nanoTime() - tp;
                    outStream = streamId;
                    vn = mixVoiceInto(out, frames);
                    mixLiveInto(out, frames); // 0.21 mic / merged server over the music
                } else retries++;
                if (sink.insert(streamId, out, frames)) {
                    lastFed = System.currentTimeMillis();
                    if (DEBUG_BLEND) dbg("feed " + track.title + " id=" + streamId + " lead=" + lead() + " wall=" + (firstInsert == 0 ? -1 : sentMs - (lastFed - firstInsert)) + " evtQ=" + evtQueueMs + " age=" + (lastFed - evtTime));
                    voiceAdvance(vn);
                    if (firstInsert == 0) { firstInsert = System.currentTimeMillis(); sentMs = 0; evtQueueMs = -1; }
                    sentMs += blockMs;
                    remember(copy, blockMs);
                    sentOne(blockMs);
                    return;
                }
                Thread.sleep(20); // TeamTalk's queue is full
            }
        }

        static final long REPLAY_MAX_MS = 10000;

        private void remember(byte[] block, long ms) {
            recent.addLast(block);
            recentMs += ms;
            while (recentMs - blockMsOf(recent.peekFirst()) >= REPLAY_MAX_MS) recentMs -= blockMsOf(recent.pollFirst());
        }

        private long blockMsOf(byte[] b) { return (b.length / FRAME_BYTES) * 1000L / SAMPLE_RATE; }

        /** 0.14: sends one block again after a restart or drop, paced like feed(). */
        private void insertPaced(byte[] block, int frames) throws InterruptedException {
            long blockMs = frames * 1000L / SAMPLE_RATE;
            byte[] copy = null; int vn = 0, outStream = -1;
            while (!cancelled && sink.canTransmit()) {
                if (lead() > LEAD_MS || liveHold()) { Thread.sleep(10); continue; }
                if (copy == null || outStream != streamId) { // 1.6.1: once per block, see feed()
                    long tp = System.nanoTime();
                    copy = applyOutGain(block, frames);   // 1.4: the volume, at the last step
                    procNs += System.nanoTime() - tp;
                    outStream = streamId;
                    vn = mixVoiceInto(copy, frames); // 0.19 spoken time over the music
                    mixLiveInto(copy, frames);
                } else retries++;
                if (sink.insert(streamId, copy, frames)) {
                    lastFed = System.currentTimeMillis();
                    if (DEBUG_BLEND) dbg("insP " + track.title + " id=" + streamId + " lead=" + lead() + " wall=" + (firstInsert == 0 ? -1 : sentMs - (lastFed - firstInsert)) + " evtQ=" + evtQueueMs + " age=" + (lastFed - evtTime));
                    voiceAdvance(vn);
                    if (firstInsert == 0) { firstInsert = System.currentTimeMillis(); sentMs = 0; evtQueueMs = -1; }
                    sentMs += blockMs;
                    sentOne(blockMs);
                    return;
                }
                Thread.sleep(20);
            }
        }

        /** 1.6.1: counts a block TeamTalk took, for the audio log, and checks the queue. */
        private void sentOne(long blockMs) {
            blocksSent++;
            sentAudioMs += blockMs;
            if (sentMs > 3000) {
                long l = leadNow();
                if (l < minQueue) minQueue = l;
                if (l <= 0) underruns++;
                else if (l < 300) lowQueue++;
            }
            audioTick(this);
        }

        /** How much audio TeamTalk holds by our count: sent minus the time since the stream began. */
        long leadNow() { long fi = firstInsert; return fi == 0 ? -1 : sentMs - (System.currentTimeMillis() - fi); }

        /** What ffmpeg was asked for: the player reads exactly this. */
        String format() { return "f32le " + SAMPLE_RATE + " Hz " + CHANNELS + " ch"; }
        volatile boolean usedSoxr = true;

        /** 0.21: with the mic or a merged server on, keep less of the song queued so live sound
         *  mixed into it is heard within about a second (TeamTalk keeps ~2.4 s more than it reports). */
        private boolean liveHold() {
            if (!liveOn() || firstInsert == 0) return false;
            long wall = sentMs - (System.currentTimeMillis() - firstInsert);
            boolean hold = wall > LIVE_LEAD_MS; // TeamTalk takes ~3 s before it refuses, and reports ~0
            if (DEBUG_LIVE && System.currentTimeMillis() - lastLiveDbg > 1000) {
                lastLiveDbg = System.currentTimeMillis();
                pf.log("live: wall " + wall + " ms, lead " + lead() + " ms, hold " + hold);
            }
            return hold;
        }

        /** Milliseconds of audio TeamTalk still has to send. */
        private long lead() {
            if (firstInsert == 0) return 0;
            long now = System.currentTimeMillis();
            if (evtQueueMs >= 0) return evtQueueMs - (now - evtTime) + (sentMs - sentAtEvt);
            return sentMs - (now - firstInsert);
        }

        /** 0.12 equalizer, per song, before the volume (Python's mpv chain: EQ, then volume). */
        private void applyEq(byte[] b, int frames) {
            if (!eq.active()) return;
            Equalizer.Settings now = Equalizer.live();
            if (now != eqLogged) {
                eqLogged = now;
                pf.log("Equalizer on " + track.title + ": " + Equalizer.describe(now));
            }
            if (eqL.length < frames) { eqL = new float[frames]; eqR = new float[frames]; }
            Dsp.split(b, frames, eqL, eqR);
            eq.setMono(sink.monoChannel());
            eq.process(eqL, eqR, frames);   // 1.6: float in, float out: nothing clips here
            Dsp.join(eqL, eqR, frames, b);
        }

        /** 1.4: the volume, then 1.6: the true-peak limiter and the conversion to 16-bit with dither,
         *  the last thing before TeamTalk. A volume change ramps from the old gain to the new one over
         *  40 ms, so it doesn't click. Returns the 16-bit block; the float block is left as it was. */
        private byte[] applyOutGain(byte[] b, int frames) {
            byte[] out = new byte[frames * CHANNELS * 2];
            synchronized (outLock) {
                if (outL.length < frames) { outL = new float[frames]; outR = new float[frames]; }
                float[] L = outL, R = outR;
                Dsp.split(b, frames, L, R);
                // 1.6.1 log: the loudest sample in, and anything that isn't real audio (a format mix-up
                // would show here as huge or broken numbers)
                float pk = peakIn;
                int bad = 0;
                for (int f = 0; f < frames; f++) {
                    float a = Math.abs(L[f]), c = Math.abs(R[f]);
                    if (!(a < 16f) || !(c < 16f)) { bad++; if (!(a < 16f)) L[f] = 0; if (!(c < 16f)) R[f] = 0; continue; }
                    if (a > pk) pk = a;
                    if (c > pk) pk = c;
                }
                peakIn = pk;
                if (bad > 0) badSamples += bad;
                final float target = gain;
                float g = outGain < 0 ? target : outGain;
                final float step = (target - g) / GAIN_RAMP_FRAMES;
                for (int f = 0; f < frames; f++) {
                    if (g != target) { g += step; if ((step > 0 && g > target) || (step < 0 && g < target)) g = target; }
                    L[f] *= g; R[f] *= g;
                }
                outGain = g;
                // a new TeamTalk stream (a re-send after v, a blend, a drop): the limiter starts over
                // from silence, like TeamTalk does, so the 3 ms it still held from before isn't heard
                // 1.8: Gemini's voice joins here (the music goes down for it), before the limiter
                gemini.mix(L, R, frames, true);
                if (streamId != limStream) { limStream = streamId; limiter.reset(0f, 0f); }
                limiter.process(L, R, frames);
                output.toS16(L, R, frames, out);
            }
            int po = peakOut;
            for (int i = 0; i < out.length; i += 2) {
                int v = Math.abs((short) ((out[i] & 0xff) | (out[i + 1] << 8)));
                if (v > po) po = v;
            }
            peakOut = po;
            return out;
        }

        /** 1.4 instant volume. TeamTalk already holds about 3 s of this song at the old level. Like
         *  x (0.16), a new stream id drops that, and the part listeners haven't heard yet is sent
         *  again at the new level, starting where they are now. Nothing is skipped or repeated. */
        private void resendAtNewVolume() throws InterruptedException {
            // 2.3: at most one re-send per RESEND_MIN_MS. volumeChanged stays set while the window
            // is closed, so the newest volume still gets its re-send as soon as it passes.
            long now = System.currentTimeMillis();
            if (now - lastResendAt < RESEND_MIN_MS) return;
            volumeChanged = false;
            lastResendAt = now;
            if (firstInsert == 0 || !sink.canTransmit() || userPaused) return; // nothing queued: the next block has it
            long unheard = sentMs - (System.currentTimeMillis() - firstInsert);
            long again = Math.max(0, Math.min(unheard, recentMs));
            if (again < 80) return; // almost nothing queued; the ramp alone is heard at once
            java.util.ArrayList<byte[]> blocks = new java.util.ArrayList<>();
            long got = 0;
            java.util.Iterator<byte[]> it = recent.descendingIterator();
            while (it.hasNext() && got < again) {
                byte[] b = it.next();
                blocks.add(0, b);
                got += blockMsOf(b);
            }
            int id = freshStreamId();
            if (cancelled) return;
            streamId = id;
            Session in = incoming;
            if (in != null) in.streamId = id;
            // The listeners' clock goes on without a break (the new stream starts right where they
            // are), so the pacing stays as it was, minus what's sent again: TeamTalk ends up
            // holding the same amount as before, and nothing runs dry.
            sentMs -= got;
            sentAtEvt -= got;
            // the re-sent blocks stay in recent once (insertPaced remembers nothing), so x or a drop
            // later still has them
            pf.log("Volume: " + got + " ms that listeners hadn't heard yet are sent again at the new level");
            for (byte[] b : blocks) {
                if (cancelled || volumeChanged) break; // another v: start again from there
                insertPaced(b, b.length / FRAME_BYTES);
            }
        }
    }

    static int clamp(float v) {
        int x = Math.round(v);
        return x > 32767 ? 32767 : (x < -32768 ? -32768 : x);
    }

    static int readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n;
            try { n = in.read(buf, off, buf.length - off); } catch (IOException e) { if (off > 0) break; return -1; }
            if (n < 0) break;
            off += n;
        }
        return off == 0 ? -1 : off;
    }

    /** ffmpeg's error, short: "Server returned 403 Forbidden..." instead of the long link. */
    static String pickError(List<String> lines) {
        String best = "";
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            int sr = t.indexOf("Server returned");
            if (sr >= 0) return t.substring(sr);
            best = t;
        }
        if (best.startsWith("[") && best.contains("] ")) best = best.substring(best.indexOf("] ") + 2);
        if (best.length() > 200) best = best.substring(0, 200) + "...";
        return best;
    }
}
