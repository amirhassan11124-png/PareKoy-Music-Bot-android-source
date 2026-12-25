package com.parekoy.bot;

import java.io.File;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Finds a song with yt-dlp, the same way the Parekoy NVGT build does (youtube.nvgt). */
public final class YouTube {
    private YouTube() {}

    public static String targetFor(String text) {
        String s = text.trim();
        if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("www.")) return s;
        return "ytsearch1:" + s;
    }

    /** yt-dlp options for the fast lookup: the visionOS client needs no JavaScript
     *  player (nothing to solve, no 403 on fresh links). */
    static final String FAST_CLIENT = "youtube:player_client=visionos;player_skip=configs,js";

    public static List<String> resolveArgs(String target, boolean fast) {
        List<String> a = new ArrayList<>(Arrays.asList(
                "--no-playlist", "--no-warnings", "--quiet", "--encoding", "utf-8",
                "-f", "bestaudio/best"));
        if (fast) { a.add("--extractor-args"); a.add(FAST_CLIENT); }
        a.addAll(Arrays.asList(
                "-O", "%(id)s", "-O", "%(title)s", "-O", "%(duration)s", "-O", "%(webpage_url)s",
                "-O", "%(uploader)s", "-O", "%(http_headers.User-Agent)s", "-O", "%(url)s",
                "-O", "%(is_live)s", "-O", "%(http_headers)j",
                target));
        return a;
    }

    static List<String> resolveArgs(String target) { return resolveArgs(target, false); }

    static List<String> resolveArgs(String target, boolean fast, String format) {
        List<String> a = resolveArgs(target, fast);
        int at = a.indexOf("-f");
        if (at >= 0 && at + 1 < a.size()) a.set(at + 1, format);
        return a;
    }

    /** Resolve adult-site pages with their video-with-audio formats instead of requiring audio-only. */
    static Track resolveSite(Platform pf, String query, AdultVideo.Site site) throws Exception {
        long t0 = System.currentTimeMillis();
        YtWorker w = YtWorker.get(pf);
        if (w != null) {
            Map<String, String> req = new LinkedHashMap<>();
            req.put("op", "resolve_site");
            req.put("q", query);
            req.put("site", site == AdultVideo.Site.PORNHUB ? "pornhub" : "xnxx");
            Map<String, String> r = w.call(req, 90000);
            if (r != null) {
                if ("1".equals(r.get("ok"))) {
                    Track track = fromWorker(r);
                    if (track != null) {
                        track.lookupMs = System.currentTimeMillis() - t0;
                        return track;
                    }
                }
                String error = r.get("err");
                throw new Exception(error == null || error.isEmpty() ? "no playable format" : shortError("ERROR: " + error));
            }
        }
        List<String> args = resolveArgs(query, false, "best");
        Platform.Result run = pf.runYtDlp(args);
        Track track = parse(run.out);
        if (track == null) {
            java.io.File cookies = pf.cookiesFile();
            if (cookies != null && cookies.isFile() && cookies.length() > 0) {
                args.add(0, cookies.getAbsolutePath()); args.add(0, "--cookies");
                run = pf.runYtDlp(args);
                track = parse(run.out);
            }
        }
        if (track == null) {
            String error = shortError(run.err);
            throw new Exception(error.isEmpty() ? "no playable format" : error);
        }
        track.lookupMs = System.currentTimeMillis() - t0;
        return track;
    }

    /** Looks the song up. Throws with a short reason when nothing plays. */
    public static Track resolve(Platform pf, String query) throws Exception { return resolve(pf, query, false); }

    /** 1.3: allowCache lets the worker hand back a stream link it looked up in the last while
     *  (b, n, replays); retries, the watchdog and live restarts always get a fresh one. */
    public static Track resolve(Platform pf, String query, boolean allowCache) throws Exception {
        String target = targetFor(query);
        long t0 = System.currentTimeMillis();
        YtWorker w = YtWorker.get(pf);
        if (w != null) {
            Map<String, String> req = new LinkedHashMap<>();
            req.put("op", "resolve");
            req.put("q", target);
            if (!allowCache) req.put("nocache", "1");
            Map<String, String> r = w.call(req, 60000);
            if (r != null) {
                if ("1".equals(r.get("ok"))) {
                    Track t = fromWorker(r);
                    if (t != null) {
                        t.lookupMs = System.currentTimeMillis() - t0;
                        pf.log("Lookup took " + t.lookupMs + " ms (" + r.get("client") + " client)");
                        return t;
                    }
                }
                String e = r.get("err");
                throw new Exception(e == null || e.isEmpty() ? "Nothing found, or YouTube refused the request." : shortError("ERROR: " + e));
            }
        }
        // No worker: one yt-dlp run, the fast client first, then yt-dlp's own choice
        // (0.26: with the imported cookies.txt first, then without it, like Python).
        Platform.Result r = pf.runYtDlp(resolveArgs(target, true));
        Track t = parse(r.out);
        java.io.File ck = pf.cookiesFile();
        if (t == null && ck != null && ck.length() > 0) {
            pf.log("Fast lookup failed (" + shortError(r.err) + "); trying yt-dlp's default clients with cookies.txt");
            List<String> a = resolveArgs(target, false);
            a.add(0, ck.getAbsolutePath());
            a.add(0, "--cookies");
            r = pf.runYtDlp(a);
            t = parse(r.out);
        }
        if (t == null) {
            pf.log("Fast lookup failed (" + shortError(r.err) + "); trying yt-dlp's default clients");
            r = pf.runYtDlp(resolveArgs(target, false));
            t = parse(r.out);
        }
        if (t == null) {
            String e = shortError(r.err);
            if (e.isEmpty()) e = r.exitCode != 0 ? "yt-dlp failed (code " + r.exitCode + ")"
                    : "Nothing found, or YouTube refused the request.";
            throw new Exception(e);
        }
        t.lookupMs = System.currentTimeMillis() - t0;
        pf.log("Lookup took " + t.lookupMs + " ms (one-off yt-dlp)");
        return t;
    }

    static Track fromWorker(Map<String, String> r) {
        Track t = new Track();
        t.id = nz(r.get("vid"));
        t.title = nz(r.get("title"));
        try { t.duration = Double.parseDouble(nz(r.get("duration"))); } catch (Exception e) { t.duration = 0; }
        t.webpageUrl = nz(r.get("webpage_url"));
        t.uploader = nz(r.get("uploader"));
        t.userAgent = nz(r.get("ua"));
        t.streamUrl = nz(r.get("url"));
        t.live = "1".equals(r.get("live"));
        if (t.live) t.title = liveTitle(t.title);
        t.headers = cleanHeaders(nz(r.get("headers")));
        t.cookies = nz(r.get("cookies"));
        return t.streamUrl.startsWith("http") ? t : null;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String cleanHeaders(String h) {
        StringBuilder sb = new StringBuilder();
        for (String l : h.split("\r\n")) {
            if (l.isEmpty() || l.indexOf('\n') >= 0 || l.indexOf('\r') >= 0 || l.endsWith(": ")) continue;
            sb.append(l).append("\r\n");
        }
        return sb.toString();
    }

    /** One song from YouTube's Mix for a video: id, title, length. */
    public static final class MixEntry {
        public final String id, title;
        public final int duration;
        /** 0.9: the uploader's channel, which stands in for the artist when matching songs by name. */
        public final String channel;
        /** 2.12: the page yt-dlp gave for the entry (SoundCloud's permalink), when it gave one. */
        public final String url;
        MixEntry(String id, String title, int duration) { this(id, title, duration, "", null); }
        MixEntry(String id, String title, int duration, String channel) { this(id, title, duration, channel, null); }
        MixEntry(String id, String title, int duration, String channel, String url) {
            this.id = id; this.title = title; this.duration = duration;
            this.channel = channel == null ? "" : channel;
            this.url = url == null || "NA".equals(url) || url.trim().isEmpty() ? null : url.trim();
        }
    }

    /** The first page of YouTube's Mix ("radio") for this video, like the NVGT autoplay. */
    public static List<MixEntry> mix(Platform pf, String videoId) throws Exception {
        return list(pf, "https://www.youtube.com/watch?v=" + videoId + "&list=RD" + videoId);
    }

    /** 0.15: the first n songs of the Mix (autoplay looks at 50 for more artists to choose from). */
    public static List<MixEntry> mix(Platform pf, String videoId, int n) throws Exception {
        return list(pf, "https://www.youtube.com/watch?v=" + videoId + "&list=RD" + videoId, n);
    }

    /** Songs from a search, for when a video has no Mix. */
    public static List<MixEntry> searchList(Platform pf, String words) throws Exception {
        return list(pf, "ytsearch15:" + words);
    }

    /** Python do_play's search: the first n results (ytsearchN, flat), for n and b. */
    public static List<MixEntry> searchList(Platform pf, String words, int n) throws Exception {
        return list(pf, "ytsearch" + n + ":" + words, n);
    }

    /** 0.17, Python ytm_song_search: YouTube Music's Songs search, official Topic songs only, as
     *  id, "Artist - Song", length and main artist (in channel). Empty when YouTube Music has none. */
    public static List<MixEntry> ytmSearch(Platform pf, String words, int n) throws Exception {
        Map<String, String> req = new LinkedHashMap<>();
        req.put("op", "ytmsearch");
        req.put("q", words);
        req.put("n", String.valueOf(n));
        return ytmCall(pf, req);
    }

    /** 0.17, Python ytm_autoplay_pick: the next autoplay song with YouTube Music (a Topic song from
     *  YouTube Music's radio for the song, not played yet), or null. */
    public static MixEntry ytmAuto(Platform pf, String videoId, String title, java.util.Collection<String> played,
                                   java.util.Collection<String> avoidArtists) throws Exception {
        Map<String, String> req = new LinkedHashMap<>();
        req.put("op", "ytmauto");
        req.put("v", videoId);
        req.put("title", title == null ? "" : title);
        req.put("played", String.join(",", played));
        req.put("avoid", String.join("|", avoidArtists));
        List<MixEntry> l = ytmCall(pf, req);
        return l.isEmpty() ? null : l.get(0);
    }

    private static List<MixEntry> ytmCall(Platform pf, Map<String, String> req) throws Exception {
        YtWorker w = YtWorker.get(pf);
        if (w == null) throw new Exception("YouTube Music search needs the app's yt-dlp, which isn't running");
        Map<String, String> r = w.call(req, 60000);
        if (r == null) throw new Exception("YouTube Music search timed out");
        if (!"1".equals(r.get("ok"))) throw new Exception(shortError("ERROR: " + nz(r.get("err"))));
        List<MixEntry> out = new ArrayList<>();
        for (String l : nz(r.get("lines")).replace("\r", "").split("\n")) {
            String[] f = l.split("\t", -1);
            if (f.length < 2 || f[0].trim().isEmpty()) continue;
            int d = 0;
            try { d = f.length > 2 && !f[2].isEmpty() ? Integer.parseInt(f[2].trim()) : 0; } catch (NumberFormatException ignored) { }
            String artist = f.length > 3 ? f[3].split("\\|")[0].trim() : "";
            out.add(new MixEntry(f[0].trim(), f[1].trim(), d, artist));
        }
        return out;
    }

    /** The first 25 entries of a YouTube list (a Mix or a search): id, title, length. */
    static List<MixEntry> list(Platform pf, String url) throws Exception { return list(pf, url, 25); }

    static List<MixEntry> list(Platform pf, String url, int n) throws Exception {
        // 1.0 fix: a YouTube search can put a channel or a playlist among the songs ("lofi girl"
        // gave the Lofi Girl channel first), and playing that id failed with "no playable format".
        // Ask for a few more and keep the videos only.
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile("^ytsearch(\\d+):(.*)$", java.util.regex.Pattern.DOTALL).matcher(url);
        if (sm.matches()) {
            int want = Integer.parseInt(sm.group(1));
            List<MixEntry> got = listRaw(pf, "ytsearch" + (want + 5) + ":" + sm.group(2), n + 5);
            List<MixEntry> vids = new ArrayList<>();
            for (MixEntry e : got) if (e.id != null && e.id.matches("[\\w-]{11}") && vids.size() < want) vids.add(e);
            return vids;
        }
        return listRaw(pf, url, n);
    }

    /** 2.12: any yt-dlp target as a list of results: a search key such as scsearch10:words, or a
     *  search page link such as Dailymotion's. The same call the mix and the playlists use. */
    public static List<MixEntry> searchTarget(Platform pf, String target, int n) throws Exception {
        return listRaw(pf, target, n);
    }

    static List<MixEntry> listRaw(Platform pf, String url, int n) throws Exception {
        String raw = null;
        YtWorker w = YtWorker.get(pf);
        if (w != null) {
            Map<String, String> req = new LinkedHashMap<>();
            req.put("op", "list");
            req.put("url", url);
            req.put("n", String.valueOf(n));
            Map<String, String> r = w.call(req, 45000);
            if (r != null) {
                if (!"1".equals(r.get("ok"))) throw new Exception(shortError("ERROR: " + nz(r.get("err"))));
                raw = nz(r.get("lines"));
            }
        }
        if (raw == null) {
            Platform.Result r = pf.runYtDlp(new ArrayList<>(Arrays.asList(
                    "--flat-playlist", "--yes-playlist", "--playlist-end", String.valueOf(n), "--no-warnings", "--quiet",
                    "--encoding", "utf-8", "--print",
                    "%(id)s\t%(title)s\t%(duration)s\t%(channel,uploader)s\t%(webpage_url,url)s", url)));
            if (r.out.trim().isEmpty()) throw new Exception(shortError(r.err).isEmpty() ? "nothing found" : shortError(r.err));
            raw = r.out;
        }
        List<MixEntry> out = new ArrayList<>();
        for (String l : raw.replace("\r", "").split("\n")) {
            String[] f = l.split("\t", -1);
            if (f.length < 2 || f[0].trim().isEmpty()) continue;
            int d = 0;
            try { d = (int) Double.parseDouble(f.length > 2 ? f[2] : "0"); } catch (Exception ignored) { }
            String ch = f.length > 3 && !"NA".equals(f[3]) ? f[3] : "";
            String page = f.length > 4 ? f[4] : null;
            out.add(new MixEntry(f[0].trim(), f[1], d, ch, page));
        }
        return out;
    }

    /**
     * 2.14: where a YouTube link asks to start, in seconds, from the share menu's t= or start=
     * (t=90, t=90s, t=1m30s, t=1h2m3s). 0 for a link with no timestamp, a site that has no such
     * parameter, and a value that makes no sense, so playback starts at the beginning instead of
     * failing.
     */
    public static double startSeconds(String url) {
        if (url == null) return 0;
        String u = url.trim();
        if (!isYouTubeHost(u)) return 0;
        String value = null;
        int q = u.indexOf('?');
        if (q >= 0) {
            String qs = u.substring(q + 1);
            int h = qs.indexOf('#');
            if (h >= 0) qs = qs.substring(0, h);
            for (String kv : qs.split("&")) {
                int e = kv.indexOf('=');
                if (e <= 0) continue;
                String k = kv.substring(0, e);
                if (k.equals("t") || k.equals("start")) { value = kv.substring(e + 1); break; }
            }
        }
        if (value == null) return 0;
        double secs = clock(value);
        // A share menu never produces a start past twelve hours; anything bigger is nonsense.
        if (secs <= 0 || secs > 12 * 3600) return 0;
        return secs;
    }

    /** "90", "90s", "1m30s", "1h2m3s", "1h" -> seconds. 0 for anything else. */
    static double clock(String v) {
        String s = v == null ? "" : v.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty()) return 0;
        try {
            if (s.matches("\\d{1,6}")) return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(?:(\\d{1,3})h)?(?:(\\d{1,3})m)?(?:(\\d{1,4})s)?$").matcher(s);
        if (!m.matches()) {
            // "1m30" as well as "1m30s": a bare number after a unit is the seconds.
            m = java.util.regex.Pattern.compile("^(?:(\\d{1,3})h)?(?:(\\d{1,3})m)(\\d{1,4})$").matcher(s);
            if (!m.matches()) return 0;
        }
        if (m.group(1) == null && m.group(2) == null && m.group(3) == null) return 0;
        double total = 0;
        if (m.group(1) != null) total += 3600.0 * Long.parseLong(m.group(1));
        if (m.group(2) != null) total += 60.0 * Long.parseLong(m.group(2));
        if (m.group(3) != null) total += Long.parseLong(m.group(3));
        return total;
    }

    // ---------------------------------------------------------------- playlist and channel links (u, p)

    /** The 11-character video id of a YouTube link, or null. */
    public static String videoId(String url) {
        if (url == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/v/|/live/)([\\w-]{11})").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    /** The query part of a link as key -> first value (Python's parse_qs, enough for list= and v=). */
    static Map<String, String> query(String url) {
        Map<String, String> m = new LinkedHashMap<>();
        int q = url.indexOf('?');
        if (q < 0) return m;
        String qs = url.substring(q + 1);
        int h = qs.indexOf('#');
        if (h >= 0) qs = qs.substring(0, h);
        for (String kv : qs.split("&")) {
            int e = kv.indexOf('=');
            if (e <= 0 || e == kv.length() - 1) continue; // parse_qs drops empty values
            String k = kv.substring(0, e);
            if (!m.containsKey(k)) {
                try { m.put(k, java.net.URLDecoder.decode(kv.substring(e + 1), "UTF-8")); }
                catch (Exception ex) { m.put(k, kv.substring(e + 1)); }
            }
        }
        return m;
    }

    /** The path of a link, without the host, query and fragment. */
    static String path(String url) {
        String s = url.replaceFirst("(?i)^[a-z]+://", "");
        int cut = s.length();
        for (char c : new char[]{'?', '#'}) { int i = s.indexOf(c); if (i >= 0 && i < cut) cut = i; }
        s = s.substring(0, cut);
        int slash = s.indexOf('/');
        return slash < 0 ? "/" : s.substring(slash);
    }

    static boolean isYouTubeHost(String url) {
        String l = url.toLowerCase(java.util.Locale.ROOT);
        return l.contains("youtube.com") || l.contains("youtu.be");
    }

    /** Python is_youtube_playlist_url: a playlist or album page, a video inside a playlist
     *  (v= and list=), or a YouTube Music album (browse/MPRE, OLAK, RDAM, VL). */
    public static boolean isPlaylistUrl(String url) {
        if (url == null || !isYouTubeHost(url)) return false;
        Map<String, String> qs = query(url);
        String p = path(url).toLowerCase(java.util.Locale.ROOT);
        if (p.contains("playlist") && qs.containsKey("list")) return true;
        if (qs.containsKey("list") && qs.containsKey("v")) return true;
        if (p.contains("browse")) {
            String[] parts = path(url).replaceAll("^/+|/+$", "").split("/");
            if (parts.length >= 2 && parts[0].equalsIgnoreCase("browse")) {
                for (String pre : new String[]{"MPRE", "OLAK", "RDAM", "VL"}) if (parts[1].startsWith(pre)) return true;
            }
        }
        return false;
    }

    /** Python is_youtube_channel_url: @name, channel/, c/ or user/ (and not a single video). */
    public static boolean isChannelUrl(String url) {
        if (url == null || !isYouTubeHost(url)) return false;
        String[] single = {"youtube\\.com/watch\\?v=", "youtu\\.be/[\\w-]+", "youtube\\.com/embed/", "youtube\\.com/v/", "youtube\\.com/shorts/",
                "youtube\\.com/(@[^/?#]+|channel/[^/?#]+|c/[^/?#]+|user/[^/?#]+)/live/?([?#]|$)"}; // 0.20: a channel's live stream
        for (String s : single) if (java.util.regex.Pattern.compile(s, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(url).find()) return false;
        String[] chan = {"youtube\\.com/@[\\w.-]+", "youtube\\.com/channel/[\\w-]+", "youtube\\.com/c/[\\w-]+", "youtube\\.com/user/[\\w-]+"};
        for (String s : chan) if (java.util.regex.Pattern.compile(s, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(url).find()) return true;
        return false;
    }

    /** A playlist or channel: its title, and its entries as {link, title}. */
    public static final class LinkList {
        public String title = "";
        public int total;
        public final List<String[]> items = new ArrayList<>();
    }

    /** Python fetch_playlist_videos: watch?v=..&list=X becomes playlist?list=X. */
    public static String playlistTarget(String url) {
        String list = query(url).get("list");
        if (list != null && !path(url).toLowerCase(java.util.Locale.ROOT).contains("playlist"))
            return "https://www.youtube.com/playlist?list=" + list;
        return url;
    }

    /** Python fetch_channel_videos: the channel's uploads (its /videos tab), newest first. */
    public static String channelTarget(String url) {
        String u = url;
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        u = u.replaceAll("/+$", "");
        return u.endsWith("/videos") ? u : u + "/videos";
    }

    /** 1.1: the most entries a playlist or channel link gives (was 1000; Python has no cap). */
    public static final int PLIST_MAX = 20000;

    /** Every entry of a playlist or channel link (up to {@link #PLIST_MAX}), through the always-loaded yt-dlp. */
    public static LinkList playlist(Platform pf, String target) throws Exception {
        String raw = null, title = "";
        int total = 0;
        YtWorker w = YtWorker.get(pf);
        if (w != null) {
            Map<String, String> req = new LinkedHashMap<>();
            req.put("op", "plist");
            req.put("url", target);
            Map<String, String> r = w.call(req, 600000); // 1.1: a 5,000-song playlist takes longer than 3 minutes on a slow phone
            if (r != null) {
                if (!"1".equals(r.get("ok"))) throw new Exception(shortError("ERROR: " + nz(r.get("err"))));
                raw = nz(r.get("lines"));
                title = nz(r.get("title"));
                try { total = Integer.parseInt(nz(r.get("total"))); } catch (Exception ignored) { }
            }
        }
        if (raw == null) {
            Platform.Result r = pf.runYtDlp(new ArrayList<>(Arrays.asList(
                    "--flat-playlist", "--yes-playlist", "--playlist-end", String.valueOf(PLIST_MAX), "--ignore-errors",
                    "--no-warnings", "--quiet", "--encoding", "utf-8",
                    "--print", "%(id)s\t%(title)s\t%(duration)s\t%(playlist_title)s", target)));
            StringBuilder sb = new StringBuilder();
            for (String l : r.out.replace("\r", "").split("\n")) {
                String[] f = l.split("\t", -1);
                if (f.length < 4 || f[0].trim().isEmpty() || f[0].equals("NA")) continue;
                if (title.isEmpty() && !f[3].equals("NA")) title = f[3];
                sb.append("https://www.youtube.com/watch?v=").append(f[0].trim()).append('\t').append(f[1]).append('\t').append(f[2]).append('\n');
            }
            if (sb.length() == 0 && !shortError(r.err).isEmpty()) throw new Exception(shortError(r.err));
            raw = sb.toString();
        }
        LinkList out = new LinkList();
        out.title = title;
        out.total = total;
        for (String l : raw.replace("\r", "").split("\n")) {
            String[] f = l.split("\t", -1);
            if (f.length < 2 || !f[0].startsWith("http")) continue;
            out.items.add(new String[]{f[0].trim(), f[1].trim().isEmpty() ? "Unknown" : f[1].trim()});
        }
        return out;
    }

    /** dlp video: yt-dlp downloads the song as MP4 itself, with Python's format string and merge
     *  (it knows the headers and chunking YouTube needs). Returns the finished file. */
    public static File downloadVideo(Platform pf, String query, File dir, String base) throws Exception {
        String target = targetFor(query);
        File out = new File(dir, base + ".mp4");
        List<String> a = new ArrayList<>(Arrays.asList(
                "--no-playlist", "--no-warnings", "--quiet", "--no-progress", "--encoding", "utf-8",
                "-f", "bestvideo[ext=mp4][vcodec^=avc1]+bestaudio[ext=m4a]/best[ext=mp4]/bestvideo+bestaudio/best",
                "--merge-output-format", "mp4", "--no-part",
                "-o", new File(dir, base + ".%(ext)s").getAbsolutePath(), target));
        Platform.Result r = pf.runYtDlp(a);
        if (out.isFile() && out.length() > 0) return out;
        File[] any = dir.listFiles((d, n) -> n.startsWith(base + ".") && !n.endsWith(".part") && !n.contains(".f"));
        if (any != null && any.length == 1 && any[0].length() > 0) return any[0];
        String e = shortError(r.err);
        throw new Exception(e.isEmpty() ? "no video" : e);
    }

    /** 0.20: yt-dlp puts the date and time after a live stream's title ("... 2026-11-03 23:56"). */
    static String liveTitle(String title) {
        return title == null ? "" : title.replaceFirst("\\s+\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}$", "");
    }

    /** 0.20: search words that ask for a live stream ("kapamilya online live", "lofi 24/7"). */
    public static boolean wantsLive(String words) {
        if (words == null) return false;
        String w = words.toLowerCase(java.util.Locale.ROOT);
        if (w.matches("(?s)^(https?://|[a-z]+search\\d*:).*")) return false;
        return w.matches("(?s).*(\\blive\\b|\\blivestream|\\blive-stream|\\b24/7\\b|\\b24x7\\b).*");
    }

    private static final java.util.Set<String> LIVE_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "live", "livestream", "livestreaming", "stream", "streaming", "now", "24", "7", "24x7", "the", "of", "ng", "sa"));

    /** Whether a live result fits the search: at least half the other words (and one) are in its
     *  title or channel, so "queen bohemian rhapsody live" doesn't turn into some 24/7 radio. */
    static boolean liveFits(String words, String title, String channel) {
        String hay = ((title == null ? "" : title) + " " + (channel == null ? "" : channel)).toLowerCase(java.util.Locale.ROOT);
        int want = 0, got = 0;
        for (String tok : words.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (tok.isEmpty() || LIVE_WORDS.contains(tok)) continue;
            want++;
            if (hay.contains(tok)) got++;
        }
        return want == 0 || (got >= 1 && got * 2 >= want);
    }

    /** YouTube's search with its Live filter on: only streams that are live right now. */
    static String liveSearchUrl(String words) {
        try {
            return "https://www.youtube.com/results?search_query="
                    + java.net.URLEncoder.encode(words, "UTF-8") + "&sp=EgJAAQ%253D%253D";
        } catch (Exception e) {
            return "https://www.youtube.com/results?search_query=" + words.replace(' ', '+') + "&sp=EgJAAQ%253D%253D";
        }
    }

    /** 0.20: the live stream the words ask for, or null (then the normal search plays). Python
     *  takes the first normal result, which for "kapamilya online live" is a short clip. */
    public static Track liveSearch(Platform pf, String words) throws Exception {
        List<MixEntry> l = list(pf, liveSearchUrl(words), 8);
        int tried = 0;
        for (MixEntry e : l) {
            if (e.id == null || e.id.isEmpty() || !liveFits(words, e.title, e.channel)) continue;
            if (++tried > 2) break;
            Track t = resolve(pf, "https://www.youtube.com/watch?v=" + e.id);
            if (t.live) return t;
        }
        return null;
    }

    /** Parses yt-dlp's 9 printed lines; null when there's no playable link. */
    public static Track parse(String raw) {
        String[] lines = raw.replace("\r", "").split("\n", -1);
        if (lines.length < 7) return null;
        Track t = new Track();
        t.id = lines[0];
        t.title = lines[1];
        try { t.duration = "NA".equals(lines[2]) ? 0 : Double.parseDouble(lines[2]); } catch (Exception e) { t.duration = 0; }
        t.webpageUrl = lines[3];
        t.uploader = "NA".equals(lines[4]) ? "" : lines[4];
        t.userAgent = "NA".equals(lines[5]) ? "" : lines[5];
        t.streamUrl = lines[6];
        if (lines.length > 7) t.live = "True".equals(lines[7]);
        if (t.live) t.title = liveTitle(t.title);
        if (lines.length > 8) t.headers = ffmpegHeaders(lines[8]);
        if (!t.streamUrl.startsWith("http")) return null;
        return t;
    }

    /** The last ERROR line from yt-dlp, without the long prefix. */
    public static String shortError(String err) {
        if (err == null) return "";
        String best = "";
        for (String l : err.replace("\r", "").split("\n")) {
            l = l.trim();
            if (l.isEmpty()) continue;
            if (l.startsWith("ERROR:")) best = l.substring(6).trim();
            else if (best.isEmpty() && !l.startsWith("WARNING")) best = l;
        }
        if (best.startsWith("[youtube] ")) {
            int c = best.indexOf(": ");
            if (c > 0) best = best.substring(c + 2);
        }
        if (best.length() > 200) best = best.substring(0, 200) + "...";
        return best;
    }

    /** yt-dlp's http_headers JSON to ffmpeg's -headers text (User-Agent goes in -user_agent). */
    public static String ffmpegHeaders(String js) {
        if (js == null || !js.trim().startsWith("{")) return "";
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : parseFlatJson(js.trim()).entrySet()) {
                String k = e.getKey(), v = e.getValue();
                if (k.equalsIgnoreCase("user-agent")) continue;
                if (v.isEmpty() || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) continue;
                sb.append(k).append(": ").append(v).append("\r\n");
            }
        } catch (Exception e) {
            return "";
        }
        return sb.toString();
    }

    /** Minimal parser for a flat JSON object of strings (all yt-dlp's http_headers needs). */
    static Map<String, String> parseFlatJson(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        int[] pos = {0};
        skipWs(s, pos);
        expect(s, pos, '{');
        skipWs(s, pos);
        if (peek(s, pos) == '}') return m;
        while (true) {
            skipWs(s, pos);
            String k = readString(s, pos);
            skipWs(s, pos);
            expect(s, pos, ':');
            skipWs(s, pos);
            String v;
            if (peek(s, pos) == '"') v = readString(s, pos);
            else {
                int st = pos[0];
                while (pos[0] < s.length() && ",}".indexOf(s.charAt(pos[0])) < 0) pos[0]++;
                v = s.substring(st, pos[0]).trim();
            }
            m.put(k, v);
            skipWs(s, pos);
            char c = s.charAt(pos[0]++);
            if (c == '}') break;
            if (c != ',') throw new IllegalArgumentException("bad json");
        }
        return m;
    }

    private static char peek(String s, int[] p) { return p[0] < s.length() ? s.charAt(p[0]) : 0; }
    private static void skipWs(String s, int[] p) { while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++; }
    private static void expect(String s, int[] p, char c) {
        if (p[0] >= s.length() || s.charAt(p[0]) != c) throw new IllegalArgumentException("expected " + c);
        p[0]++;
    }
    private static String readString(String s, int[] p) {
        expect(s, p, '"');
        StringBuilder sb = new StringBuilder();
        while (true) {
            char c = s.charAt(p[0]++);
            if (c == '"') break;
            if (c == '\\') {
                char e = s.charAt(p[0]++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u': sb.append((char) Integer.parseInt(s.substring(p[0], p[0] + 4), 16)); p[0] += 4; break;
                    default: sb.append(e);
                }
            } else sb.append(c);
        }
        return sb.toString();
    }
}
