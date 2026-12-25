package com.parekoy.bot;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates the yt-dlp file the bot runs to the newest stable release on GitHub.
 * The new file is downloaded next to the old one, checked against the release's
 * SHA2-256SUMS, run once with --version, and only then put in place, so a failed or
 * half-finished download never leaves the bot without a working yt-dlp.
 * Used by the "Update yt-dlp" button and by the check when the app's first bot starts.
 */
public final class YtDlpUpdater {

    /** Asks a yt-dlp file for its version (runs it with --version). */
    public interface VersionReader {
        String version(File ytDlp) throws Exception;
    }

    public enum Kind { UP_TO_DATE, UPDATED, NO_INTERNET, FAILED }

    public static final class Outcome {
        public final Kind kind;
        /** Version before (may be null when it couldn't be read). */
        public final String from;
        /** Version after an update, or the newest release for UP_TO_DATE. */
        public final String to;
        /** What went wrong, for NO_INTERNET and FAILED. */
        public final String detail;
        /** 1.9.1: the channel this update used. */
        public Channel channel = Channel.STABLE;

        Outcome(Kind kind, String from, String to, String detail) {
            this.kind = kind;
            this.from = from;
            this.to = to;
            this.detail = detail;
        }

        /** One line for the screen and the log. */
        public String message() { return message(YtDlpUpdater::english, channel.label()); }

        /** 1.9.2: the same line in the app's language: f gives a template's translation (the
         *  templates are the language file's msg.* lines), ch the channel's name. */
        public String message(Fmt f, String ch) {
            switch (kind) {
                case UP_TO_DATE:
                    return f.fmt("yt-dlp is already up to date (version {0}, {1} channel).", to, ch);
                case UPDATED:
                    return f.fmt("Updated yt-dlp from {0} to {1} ({2} channel).",
                            from == null ? f.fmt("an unknown version") : from, to, ch);
                case NO_INTERNET:
                    return (from == null ? f.fmt("No internet connection, so yt-dlp wasn't updated.")
                            : f.fmt("No internet connection, so yt-dlp wasn't updated (still version {0}).", from))
                            + " " + f.fmt("Connect to the internet and try again.");
                default:
                    return f.fmt("Couldn't update yt-dlp: {0}", detail)
                            + (from == null ? "" : " " + f.fmt("It's still version {0}.", from));
            }
        }
    }

    /** 1.9.2: gives an English template with {0} placeholders in some language. */
    public interface Fmt { String fmt(String template, Object... args); }

    static String english(String template, Object... args) { return I18n.fmt("en", template, args); }

    public static final String DOWNLOAD = "https://github.com/yt-dlp/yt-dlp/releases/download/";

    /** 1.9.1: where updates come from. Both publish the same zipimport file "yt-dlp" (run by the
     *  app's Python) and a SHA2-256SUMS file per release; a release's tag is the version yt-dlp
     *  --version prints (stable 2025.11.12, nightly 2025.11.12.232901). */
    public enum Channel {
        /** yt-dlp/yt-dlp: the tested releases, every few weeks. */
        STABLE("yt-dlp/yt-dlp"),
        /** yt-dlp/yt-dlp-nightly-builds: built every day from the newest code, so fixes for
         *  YouTube (403 errors and the like) arrive days or weeks before a stable release. */
        NIGHTLY("yt-dlp/yt-dlp-nightly-builds");

        public final String repo;
        Channel(String repo) { this.repo = repo; }
        /** 2.1: the newest release in the list, NOT /releases/latest. On yt-dlp-nightly-builds that
         *  pointer is maintained by hand and still said 2026.08.30 while 2026.12.10 was published,
         *  so choosing Nightly installed an August build and then reported itself up to date. */
        public String apiNewest() { return "https://api.github.com/repos/" + repo + "/releases?per_page=1"; }
        public String webNewest() { return "https://github.com/" + repo + "/releases"; }
        public String download() { return "https://github.com/" + repo + "/releases/download/"; }
        /** The saved name ("stable"/"nightly"); anything else is Stable. */
        public String key() { return this == NIGHTLY ? "nightly" : "stable"; }
        public String label() { return this == NIGHTLY ? "Nightly" : "Stable"; }
        public static Channel of(String key) { return "nightly".equalsIgnoreCase(key) ? NIGHTLY : STABLE; }
    }

    /** 1.9.1: the channel a version came from, by its look: nightly versions end in a time
     *  (2025.11.12.232901), stable ones don't (2025.11.12). null for no version. */
    public static Channel channelOf(String version) {
        if (version == null || version.isEmpty()) return null;
        return version.trim().matches("\\d{4}\\.\\d{1,2}\\.\\d{1,2}\\.\\d{6}") ? Channel.NIGHTLY : Channel.STABLE;
    }

    private YtDlpUpdater() { }

    /** A failure that happened before the update could even start. */
    public static Outcome failure(String why) { return new Outcome(Kind.FAILED, null, null, why); }

    /** One update at a time, whoever asks (the button or a bot starting). */
    private static final Object LOCK = new Object();

    /**
     * Updates target (the yt-dlp file) when GitHub has a newer stable release.
     * Never throws: problems come back as NO_INTERNET or FAILED, and the old file stays.
     */
    public static Outcome update(File target, VersionReader reader) {
        return update(target, reader, Channel.STABLE);
    }

    /** 1.9.1: updates from the chosen channel. Going back from Nightly to Stable installs the
     *  newest stable release even though its date is older (any version that isn't the channel's
     *  newest is replaced). */
    public static Outcome update(File target, VersionReader reader, Channel channel) {
        if (channel == null) channel = Channel.STABLE;
        Outcome o = updateFrom(target, reader, channel);
        o.channel = channel;
        return o;
    }

    /**
     * 2.11: what the check on opening the app found. It asks GitHub only: nothing is downloaded
     * until the user picks "Update now", so a phone left alone is never changed behind its back.
     * problem is set when GitHub couldn't be asked; the app then says nothing and asks again next
     * time rather than telling the user something it doesn't know.
     */
    public static final class Check {
        /** The version the app has now, or null when it couldn't be read. */
        public final String installed;
        /** The newest release on the channel, or null when GitHub couldn't be asked. */
        public final String newest;
        public final Channel channel;
        /** Why the check couldn't be done, or null. */
        public final String problem;

        Check(String installed, String newest, Channel channel, String problem) {
            this.installed = installed;
            this.newest = newest;
            this.channel = channel;
            this.problem = problem;
        }

        /** True when the channel has a build the app does not have. The same rule update() uses:
         *  any version that isn't the channel's newest is replaced, which also covers going from
         *  Nightly back to Stable. Nothing is called newer when the version couldn't be read. */
        public boolean newer() {
            return problem == null && newest != null && installed != null && !newest.equals(installed);
        }
    }

    /** 2.11: where a check asks for the newest release. Its own type so a test can answer it. */
    public interface Newest { String tag(Channel channel) throws IOException; }

    /** 2.11: asks the channel for its newest release and says whether the app is behind. Never
     *  throws: a failure comes back in Check.problem. */
    public static Check check(File target, VersionReader reader, Channel channel) {
        return check(target, reader, channel, YtDlpUpdater::latestTag);
    }

    static Check check(File target, VersionReader reader, Channel channel, Newest newest) {
        if (channel == null) channel = Channel.STABLE;
        String installed = null;
        try { installed = clean(reader.version(target)); } catch (Exception ignored) { }
        try {
            String tag = newest.tag(channel);
            return new Check(installed, tag == null ? null : tag.trim(), channel, null);
        } catch (IOException e) {
            return new Check(installed, null, channel, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static Outcome updateFrom(File target, VersionReader reader, Channel channel) {
        synchronized (LOCK) {
            String from = null;
            try { from = clean(reader.version(target)); } catch (Exception ignored) { }
            String latest;
            try {
                latest = latestTag(channel);
            } catch (IOException e) {
                return offline(e) ? new Outcome(Kind.NO_INTERNET, from, null, e.toString())
                        : new Outcome(Kind.FAILED, from, null, "GitHub didn't say which version is newest for the " + channel.label() + " channel (" + e.getMessage() + ").");
            }
            if (from != null && from.equals(latest)) return new Outcome(Kind.UP_TO_DATE, from, latest, null);

            File dir = target.getParentFile();
            File tmp = new File(dir, "yt-dlp.download");
            try {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                String sums = new String(get(channel.download() + latest + "/SHA2-256SUMS", 1 << 20), StandardCharsets.UTF_8);
                String want = null;
                for (String line : sums.split("\n")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length == 2 && parts[1].replace("*", "").equals("yt-dlp")) want = parts[0].toLowerCase();
                }
                if (want == null) return new Outcome(Kind.FAILED, from, null, "the release " + latest + " has no checksum for yt-dlp.");
                download(channel.download() + latest + "/yt-dlp", tmp);
                String got = sha256(tmp);
                if (!got.equals(want)) {
                    return new Outcome(Kind.FAILED, from, null, "the download was damaged (checksum didn't match).");
                }
                String newVersion;
                try { newVersion = clean(reader.version(tmp)); } catch (Exception e) { newVersion = null; }
                if (newVersion == null || newVersion.isEmpty()) {
                    return new Outcome(Kind.FAILED, from, null, "the new yt-dlp " + latest + " didn't run on this device.");
                }
                if (!tmp.renameTo(target)) {
                    // Some file systems won't rename over a file: move the old one away first.
                    File old = new File(dir, "yt-dlp.old");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    if (!target.renameTo(old) || !tmp.renameTo(target)) {
                        if (!target.exists()) //noinspection ResultOfMethodCallIgnored
                            old.renameTo(target);
                        return new Outcome(Kind.FAILED, from, null, "couldn't replace the old yt-dlp file.");
                    }
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                //noinspection ResultOfMethodCallIgnored
                target.setReadable(true, false);
                return new Outcome(Kind.UPDATED, from, newVersion, null);
            } catch (IOException e) {
                return offline(e) ? new Outcome(Kind.NO_INTERNET, from, null, e.toString())
                        : new Outcome(Kind.FAILED, from, null, "the download failed (" + e.getMessage() + ").");
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** The newest stable release's tag, e.g. 2026.10.26. */
    static String latestTag() throws IOException { return latestTag(Channel.STABLE); }

    /** The newest release's tag on this channel, e.g. 2026.10.26. Asks for the newest entry in the
     *  release list rather than the "latest" pointer, which is only as fresh as whoever last set it. */
    static String latestTag(Channel channel) throws IOException {
        IOException first;
        try {
            String json = new String(get(channel.apiNewest(), 1 << 22), StandardCharsets.UTF_8);
            // A JSON array, newest first: the first tag_name is the newest release.
            Matcher m = Pattern.compile("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
            if (m.find()) return m.group(1).trim();
            first = new IOException("no tag_name in GitHub's answer for the " + channel.label() + " channel");
        } catch (IOException e) {
            if (offline(e)) throw e;
            first = e; // GitHub's API limits how often one address may ask; the web page doesn't.
        }
        try {
            String html = new String(get(channel.webNewest(), 1 << 22), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("/releases/tag/([^/?#\"']+)").matcher(html);
            if (m.find()) return m.group(1).trim();
            first = new IOException("no release link on the " + channel.label() + " releases page");
        } catch (IOException e) {
            if (offline(e)) throw e;
            // keep the API's complaint: it is usually the more informative one
        }
        throw first;
    }

    /** yt-dlp prints e.g. "2026.10.26" (nightly builds add more after a dot). */
    static String clean(String v) {
        if (v == null) return null;
        v = v.trim();
        int nl = v.lastIndexOf('\n');
        if (nl >= 0) v = v.substring(nl + 1).trim();
        return v.isEmpty() ? null : v;
    }

    static boolean offline(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException || t instanceof ConnectException
                    || t instanceof NoRouteToHostException || t instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "ParekoyAndroid/" + ParekoyBot.VERSION);
        c.setRequestProperty("Accept", "application/vnd.github+json, */*");
        return c;
    }

    private static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    out.write(b, 0, n);
                    if (out.size() > max) throw new IOException("answer too big");
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to) throws IOException {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + " from " + c.getURL().getHost());
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                byte[] b = new byte[65536];
                int n;
                long total = 0;
                while ((n = in.read(b)) > 0) {
                    out.write(b, 0, n);
                    total += n;
                    if (total > 100L << 20) throw new IOException("file too big");
                }
            }
        } finally {
            c.disconnect();
        }
    }

    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
            StringBuilder s = new StringBuilder();
            for (byte x : md.digest()) s.append(String.format("%02x", x));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}
