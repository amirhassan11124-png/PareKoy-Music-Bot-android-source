package com.parekoy.bot;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.regex.Pattern;

/**
 * 2.12: SoundCloud and Dailymotion as search providers, the same shape as il (Bilibili.tv) and
 * ap (Aparat). Both are found and played by the yt-dlp the app already ships: SoundCloud has its
 * own search key (scsearch) and Dailymotion has a search page yt-dlp reads as a playlist, so the
 * search and the lookup are the calls that were already there, with no new network code.
 *
 * Twitch is not here on purpose: yt-dlp has clips, collections, streams, videos and VODs for it
 * but no search, so there is no query to run. Apple Music is not here because yt-dlp has no
 * extractor for it at all and its catalogue streams are DRM protected.
 */
public final class StreamSites {
    private StreamSites() { }

    public enum Site {
        SOUNDCLOUD("SoundCloud", "sc"),
        DAILYMOTION("Dailymotion", "dm");

        /** What the bot says and logs: "SoundCloud". */
        public final String label;
        /** The command, and the name nn and bb remember: "sc". */
        public final String key;

        Site(String label, String key) { this.label = label; this.key = key; }
    }

    private static final Pattern SC_LINK = Pattern.compile(
            "(?i)^https?://(?:www\\.|m\\.|on\\.)?(?:soundcloud\\.com|snd\\.sc)/\\S+$");
    private static final Pattern DM_LINK = Pattern.compile(
            "(?i)^https?://(?:www\\.)?(?:dai\\.ly|dailymotion\\.com)/\\S+$");

    /** A link the user pasted for this site, or null when the words are a search. */
    public static String link(Site site, String q) {
        String s = q == null ? "" : q.trim();
        if (site == Site.SOUNDCLOUD && SC_LINK.matcher(s).matches()) return s;
        if (site == Site.DAILYMOTION && DM_LINK.matcher(s).matches()) return s;
        return null;
    }

    /** 2.13: the site a link belongs to, for the log and the track's source: "Bandcamp". */
    public static String siteNameFor(String url) {
        String host = hostOf(url);
        if (host == null) return "Link";
        if (host.endsWith("bandcamp.com")) return "Bandcamp";
        if (host.endsWith("mixcloud.com")) return "Mixcloud";
        if (host.endsWith("audiomack.com")) return "Audiomack";
        if (host.endsWith("soundcloud.com") || host.endsWith("snd.sc")) return "SoundCloud";
        if (host.endsWith("dailymotion.com") || host.endsWith("dai.ly")) return "Dailymotion";
        if (host.endsWith("twitch.tv")) return "Twitch";
        if (host.endsWith("archive.org")) return "Internet Archive";
        if (host.endsWith("hearthis.at")) return "HearThis.at";
        if (host.endsWith("jamendo.com")) return "Jamendo";
        if (host.endsWith("vimeo.com")) return "Vimeo";
        if (host.equals("drive.google.com") || host.equals("docs.google.com")) return "Google Drive";
        if (host.endsWith("tiktok.com")) return "TikTok";
        return "Link";
    }

    /**
     * 2.13: true when a link is a whole album or playlist rather than one track, so it queues every
     * track in order instead of playing the first and dropping the rest:
     * Bandcamp /album/, Audiomack /album/ or /playlist/, Mixcloud /playlists/. A single track link
     * (Bandcamp /track/, Audiomack /song/, a Mixcloud show) stays a single song.
     */
    public static boolean isAlbumLink(String url) {
        String host = hostOf(url);
        if (host == null) return false;
        String path = pathOf(url);
        if (host.endsWith("bandcamp.com")) return path.contains("/album/");
        if (host.endsWith("audiomack.com")) return path.contains("/album/") || path.contains("/playlist/");
        if (host.endsWith("mixcloud.com")) return path.contains("/playlists/");
        // 2.14: an Internet Archive item page is the whole recording (a concert, an album, a
        // session), so it queues every file it holds; Jamendo albums and Vimeo showcases do too.
        if (host.endsWith("archive.org")) return path.startsWith("/details/") || path.startsWith("/embed/");
        if (host.endsWith("jamendo.com")) return path.contains("/album/");
        if (host.endsWith("vimeo.com")) return path.contains("/album/") || path.contains("/showcase/");
        // 2.14: a public Google Drive folder is a list of files, so it queues like an album. A
        // single Drive file (/file/d/<id>) is one track and plays on its own.
        if (host.equals("drive.google.com") || host.equals("docs.google.com"))
            return path.contains("/drive/folders/");
        return false;
    }

    private static String hostOf(String url) {
        try {
            java.net.URI u = new java.net.URI(url == null ? "" : url.trim());
            String host = u.getHost();
            if (host == null) return null;
            host = host.toLowerCase(java.util.Locale.ROOT);
            if (host.startsWith("www.")) host = host.substring(4);
            if (host.startsWith("m.")) host = host.substring(2);
            return host;
        } catch (Exception e) {
            return null;
        }
    }

    private static String pathOf(String url) {
        try {
            String p = new java.net.URI(url.trim()).getPath();
            return p == null ? "" : p.toLowerCase(java.util.Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** What yt-dlp is asked for: SoundCloud's own search key, or Dailymotion's search page. */
    public static String searchTarget(Site site, String query) {
        String q = query == null ? "" : query.trim();
        if (site == Site.SOUNDCLOUD) return "scsearch10:" + q;
        try {
            return "https://www.dailymotion.com/search/" + URLEncoder.encode(q, "UTF-8").replace("+", "%20") + "/videos";
        } catch (UnsupportedEncodingException e) {
            return "https://www.dailymotion.com/search/" + q + "/videos";
        }
    }
}
