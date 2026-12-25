package com.parekoy.bot;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

/**
 * 1.4 auto-updater: where the app looks for a new version, and reading what it finds.
 *
 * 1.9.1: the only place is the GitHub repository in GITHUB_REPO: its latest release (from
 * api.github.com, no token needed). The release's tag (or name) is the version, "1.9.1" or
 * "v1.9.1"; it's compared with the app's version number by number (1.10 is newer than 1.9.1); the
 * release's notes are the changelog; its attached .apk is the download.
 * fetch() still reads a version.json or a GitHub repo address, for the tests.
 */
public final class AppUpdate {

    /** 1.9.1: the GitHub repository with Parekoy's releases, as "owner/repo" (a full
     *  https://github.com/owner/repo link works too). Change only this. Empty: no update checks. */
    public static final String GITHUB_REPO = "Walter0506/PareKoy-Music-Bot.apk";

    /** The newest release in GITHUB_REPO. Errors (no internet, GitHub's limit of 60 checks an hour,
     *  no release yet, no APK in it) are thrown as one short reason; the app logs it and says nothing. */
    public static Info fetchLatest() throws Exception {
        return fetchLatest(GITHUB_REPO, null);
    }

    /** 2.8: abis is Build.SUPPORTED_ABIS, or null when the caller cannot know (the tests). */
    public static Info fetchLatest(String[] abis) throws Exception {
        return fetchLatest(GITHUB_REPO, abis);
    }

    static Info fetchLatest(String repo) throws Exception {
        return fetchLatest(repo, null);
    }

    static Info fetchLatest(String repo, String[] abis) throws Exception {
        String r = repo == null ? "" : repo.trim().replaceFirst("^https?://(www\\.)?github\\.com/", "")
                .replaceFirst("(?i)\\.git$", "").replaceAll("/+$", "").replaceFirst("/releases.*$", "");
        if (!r.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) throw new Exception("no update repository is set");
        int k = r.indexOf('/');
        return fromGitHub(r.substring(0, k), r.substring(k + 1), abis);
    }

    public static final class Info {
        public String version = "", apkUrl = "", sha256 = "", changelog = "", from = "";
        /** 2.16.1: the same asset through the API, which streams the bytes instead of redirecting. */
        public String assetApiUrl = "";
        public int versionCode;
        public long size;
        /** Why a source wasn't used (for the log), or "". */
        public String note = "";
    }

    private AppUpdate() { }

    /** Reads the update info at this address. Throws with a plain reason when it can't. */
    public static Info fetch(String address) throws Exception {
        String a = address.trim();
        java.util.regex.Matcher gh = java.util.regex.Pattern
                .compile("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/#?]+?)(?:\\.git)?/?(?:releases.*)?$").matcher(a);
        if (gh.matches()) return fromGitHub(gh.group(1), gh.group(2), null);
        String low = a.toLowerCase(java.util.Locale.ROOT);
        if (low.endsWith(".apk") || low.contains("gofile.io/"))
            throw new Exception("an APK or Gofile link can't say which version it is; host a version.json next to the APK");
        String jsonUrl = a.endsWith("/") ? a + "version.json" : a;
        String body = get(jsonUrl);
        Object o;
        try { o = Json.parse(body); } catch (Exception e) { throw new Exception("version.json isn't valid JSON"); }
        if (!(o instanceof Map)) throw new Exception("version.json isn't a JSON object");
        Map<?, ?> m = (Map<?, ?>) o;
        Info i = new Info();
        i.from = jsonUrl;
        i.version = str(m.get("version"));
        i.versionCode = m.get("versionCode") instanceof Number ? ((Number) m.get("versionCode")).intValue() : 0;
        String apk = str(m.get("apk"));
        if (apk.isEmpty()) apk = str(m.get("url"));
        if (i.version.isEmpty() && i.versionCode == 0) throw new Exception("version.json has no version");
        if (apk.isEmpty()) throw new Exception("version.json has no apk");
        i.apkUrl = new URL(new URL(jsonUrl), apk).toString();
        i.sha256 = str(m.get("sha256")).trim().toLowerCase(java.util.Locale.ROOT);
        i.size = m.get("size") instanceof Number ? ((Number) m.get("size")).longValue() : 0;
        Object cl = m.get("changelog");
        if (cl instanceof List) {
            StringBuilder b = new StringBuilder();
            for (Object x : (List<?>) cl) b.append("- ").append(str(x)).append('\n');
            i.changelog = b.toString().trim();
        } else {
            i.changelog = str(cl).trim();
        }
        return i;
    }

    private static Info fromGitHub(String owner, String repo, String[] abis) throws Exception {
        String api = "https://api.github.com/repos/" + owner + "/" + repo + "/releases/latest";
        String body;
        try {
            body = get(api);
        } catch (Exception e) {
            // 1.9.1: a repository with no release yet answers 404: no update, said quietly
            if (String.valueOf(e.getMessage()).contains("(404)")) throw new NoRelease();
            throw e;
        }
        Object o = Json.parse(body);
        if (!(o instanceof Map)) throw new Exception("GitHub gave no release");
        Map<?, ?> m = (Map<?, ?>) o;
        Info i = new Info();
        i.from = api;
        // 1.9.1: the version is the tag ("1.9.1", "v1.9.1"), else the release's name ("Parekoy 1.9.1")
        i.version = versionIn(str(m.get("tag_name")));
        if (i.version.isEmpty()) i.version = versionIn(str(m.get("name")));
        if (i.version.isEmpty()) throw new Exception("the latest GitHub release has no version in its tag or name");
        i.changelog = str(m.get("body")).trim();
        Object assets = m.get("assets");
        Map<?, ?> chosen = pickApk(assets, abis);
        if (chosen == null) throw new Exception("the latest GitHub release has no .apk file for this phone");
        i.apkUrl = str(chosen.get("browser_download_url"));
        // 2.16.1: the same file through GitHub's own asset address, which streams it instead of
        // redirecting. Used as a second route when the redirect route comes back empty.
        Object aid = chosen.get("id");
        if (aid instanceof Number)
            i.assetApiUrl = "https://api.github.com/repos/" + owner + "/" + repo + "/releases/assets/" + aid;
        i.size = chosen.get("size") instanceof Number ? ((Number) chosen.get("size")).longValue() : 0;
        String dg = str(chosen.get("digest"));
        if (dg.startsWith("sha256:")) i.sha256 = dg.substring(7).toLowerCase(java.util.Locale.ROOT);
        if (i.apkUrl.isEmpty()) throw new Exception("the latest GitHub release has no .apk file");
        return i;
    }

    /** 2.8: which .apk to download when a release carries one per ABI plus a universal one.
     *  The convention is Parekoy-&lt;version&gt;-arm64-v8a.apk, Parekoy-&lt;version&gt;-armeabi-v7a.apk and
     *  Parekoy-&lt;version&gt;-universal.apk. An older release with one APK that has no ABI in its
     *  name counts as universal, so the first split-aware release still updates a 2.7 phone.
     *  Order: this phone's ABI, then universal, then a name with no ABI in it. The other ABI's
     *  APK is never picked - no update is better than an APK the phone cannot run. */
    static Map<?, ?> pickApk(Object assets, String[] abis) {
        if (!(assets instanceof List)) return null;
        java.util.List<Map<?, ?>> apks = new java.util.ArrayList<>();
        for (Object x : (List<?>) assets) {
            if (!(x instanceof Map)) continue;
            Map<?, ?> as = (Map<?, ?>) x;
            if (str(as.get("name")).toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) apks.add(as);
        }
        if (apks.isEmpty()) return null;
        String want = abiFor(abis);
        Map<?, ?> universal = null, nameless = null;
        for (Map<?, ?> as : apks) {
            String n = str(as.get("name")).toLowerCase(java.util.Locale.ROOT);
            if (!want.isEmpty() && n.contains(want)) return as;
            if (n.contains("universal")) { if (universal == null) universal = as; continue; }
            if (!n.contains("arm64-v8a") && !n.contains("armeabi-v7a") && nameless == null) nameless = as;
        }
        if (universal != null) return universal;
        return nameless;
    }

    /** The ABI to look for, in Build.SUPPORTED_ABIS order: a 64-bit phone takes arm64. */
    static String abiFor(String[] abis) {
        if (abis != null) for (String a : abis) {
            if ("arm64-v8a".equals(a)) return "arm64-v8a";
            if ("armeabi-v7a".equals(a) || "armeabi".equals(a)) return "armeabi-v7a";
        }
        return "";
    }

    /** 1.9.1: the repository has no release yet (no update). */
    public static final class NoRelease extends Exception {
        public NoRelease() { super("no release in the update repository yet"); }
    }

    /** "v1.9.1" / "Parekoy 1.9.1" / "1.10" -> "1.9.1" / "1.10"; "" when there's no version. */
    static String versionIn(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)+|\\d+)").matcher(s == null ? "" : s);
        return m.find() ? m.group(1) : "";
    }

    /** True when the info is newer than the app (versionCode when both have one, else the version). */
    public static boolean newer(Info i, String haveVersion, int haveCode) {
        if (i.versionCode > 0 && haveCode > 0) return i.versionCode > haveCode;
        return compareVersions(i.version, haveVersion) > 0;
    }

    /** "1.10" is newer than "1.9"; "1.4.1" is newer than "1.4". */
    public static int compareVersions(String a, String b) {
        String[] x = a.replaceAll("[^0-9.]", "").split("\\."), y = b.replaceAll("[^0-9.]", "").split("\\.");
        for (int k = 0; k < Math.max(x.length, y.length); k++) {
            int p = k < x.length && !x[k].isEmpty() ? Integer.parseInt(x[k]) : 0;
            int q = k < y.length && !y[k].isEmpty() ? Integer.parseInt(y[k]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    static String get(String url) throws Exception {
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "Parekoy-Android/" + ParekoyBot.VERSION);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Accept", "application/json");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code == 404) throw new Exception("no update info at " + url + " (404)");
            if ((code == 403 || code == 429) && url.contains("api.github.com"))
                throw new Exception("GitHub's limit of checks per hour was reached (" + code + "); trying again later");
            if (code != 200) throw new Exception("the update site answered " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && b.size() < 1_000_000) b.write(buf, 0, n);
                return b.toString("UTF-8");
            }
        }
        throw new Exception("too many redirects");
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
}
