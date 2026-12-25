# Parekoy yt-dlp worker: keeps yt-dlp loaded so a song lookup doesn't pay
# for starting Python and importing yt-dlp every time.
#
# argv[1] = path to yt-dlp (zipapp or package dir) to put on sys.path, or "-"
# argv[2:] = extra yt-dlp command-line options (cache dir, JS runtime, ...)
#
# One JSON request per line on stdin, one flat JSON reply per line on stdout.
#   {"id":"1","op":"resolve","q":"ytsearch1:..."}  -> track fields
#   {"id":"2","op":"mix","v":"VIDEOID","n":"25"}   -> lines of id\ttitle\tduration
#   {"id":"3","op":"list","url":"ytsearch10:..."}  -> the same, for any list
#   {"id":"4","op":"ytmsearch","q":"...","n":"10"} -> lines of id\ttitle\tduration\tartists (0.17)
#   {"id":"5","op":"ytmauto","v":"ID","title":"...","played":"id,id","avoid":"a|b"} -> one such line
import sys, os, json, time, threading
from concurrent.futures import ThreadPoolExecutor

if len(sys.argv) > 1 and sys.argv[1] != "-":
    sys.path.insert(0, sys.argv[1])
EXTRA = sys.argv[2:]

import yt_dlp  # noqa: E402

out_lock = threading.Lock()
local = threading.local()

# Fast: the visionOS client needs no JavaScript player, so there is no
# challenge to solve and its links play at once (no 403 on fresh links).
FAST = ["--extractor-args", "youtube:player_client=visionos;player_skip=configs,js"]

# 1.3, faster start: the same client with YouTube's watch page skipped too. yt-dlp then asks
# YouTube once (the player API) instead of three times: about 0.25 s instead of 1.2 s. It needs a
# visitor ID, which one small API call hands out; it's fetched at startup and renewed every
# 6 hours. The watch page also carried the channel name, so that comes from the search result
# or from YouTube's oEmbed (asked at the same time as the lookup). When this fails (live
# streams, age checks, no visitor ID), the old lookups run as before.
FAST2 = "youtube:player_client=visionos;player_skip=webpage,configs,js,initial_data;visitor_data=%s"
_VD = {"v": "", "t": 0.0}
_VD_LOCK = threading.Lock()
_AUX = ThreadPoolExecutor(max_workers=2)
_CACHE = {}
_CACHE_LOCK = threading.Lock()


class Quiet:
    def debug(self, m): pass
    def info(self, m): pass
    def warning(self, m): pass
    def error(self, m): pass


class Collect(Quiet):
    """1.9.33: keeps yt-dlp's own complaint, so a failed lookup can say what actually happened
    instead of only "no info". Used only on the adult-site resolve path."""
    def __init__(self):
        self.msgs = []
    def warning(self, m):
        self.msgs.append(str(m))
    def error(self, m):
        self.msgs.append(str(m))
    def why(self):
        return self.msgs[-1].strip() if self.msgs else ""


# 1.4 Proxy setting: the app's local proxy (http://127.0.0.1:port), which sends YouTube on through
# the user's proxy and everything else straight out. "" when the proxy is off. The app sends it
# with every request, so turning it on or off takes effect on the next song.
PROXY = [os.environ.get("PAREKOY_PROXY", "")]


def set_proxy(px):
    if px == PROXY[0]:
        return
    PROXY[0] = px
    with _CACHE_LOCK:
        _CACHE.clear()      # links fetched another way are tied to that address
    with _VD_LOCK:
        _VD.update(v="", t=0.0)
    sys.stderr.write("proxy %s\n" % ("on" if px else "off"))
    sys.stderr.flush()


def make(args, logger=None):
    base = ["--no-playlist", "--no-warnings", "--quiet", "-f", "bestaudio/best",
            "--socket-timeout", "15"]
    opts = yt_dlp.parse_options(base + EXTRA + args).ydl_opts
    opts["logger"] = logger if logger is not None else Quiet()
    if PROXY[0]:
        opts["proxy"] = PROXY[0]
    return yt_dlp.YoutubeDL(opts)


# 0.26: cookies.txt (Netscape format) the user imported in More options, like Python's
# "Import cookies" (cookies.txt next to the bot). The app passes its path in
# PAREKOY_COOKIES; the file is read again whenever it changes, and never logged.
COOKIES = os.environ.get("PAREKOY_COOKIES", "")
_bad_cookies = {}


def cookie_mark():
    """The cookies file's change time, or None when there is no usable file."""
    try:
        if COOKIES and os.path.getsize(COOKIES) > 0:
            m = os.path.getmtime(COOKIES)
            return None if _bad_cookies.get(COOKIES) == m else m
    except OSError:
        pass
    return None


PLIST_MAX = 20000


def _kind_args(kind):
    if kind == "fast":
        return list(FAST)
    if kind == "fast2":
        return ["--extractor-args", FAST2 % _VD["v"]]
    if kind == "flat":
        return ["--flat-playlist"]
    if kind == "plist":
        # u/p with a playlist or channel link: every entry, like Python's
        # fetch_playlist_videos (ignoreerrors, retries). 1.1: the cap was 1000, so big
        # playlists (and the .json playlists saved from them) stopped at 1000 songs. Python has
        # no cap; this one is only there so a channel with tens of thousands of videos ends.
        return ["--flat-playlist", "--yes-playlist", "--playlist-end", str(PLIST_MAX),
                "--ignore-errors", "--extractor-retries", "10", "--retries", "10"]
    if kind == "mix":
        # A Mix never ends; stop after the first page instead of paging on.
        return ["--flat-playlist", "--yes-playlist", "--playlist-end", "25"]
    return []


def ydl(kind, cookies=False):
    """One YoutubeDL per thread and kind. cookies=True: the same, with the user's
    cookies.txt, or None when there is none (or it can't be read)."""
    d = getattr(local, "d", None)
    if d is None:
        d = local.d = {}
    mark = cookie_mark() if cookies else 0
    if cookies and mark is None:
        return None
    if kind == "fast2":
        mark = visitor_data()
        if not mark:
            return None
    key = (kind, cookies, PROXY[0])
    have = d.get(key)
    if have is not None and have[0] == mark:
        return have[1]
    args = _kind_args(kind)
    if cookies:
        args += ["--cookies", COOKIES]
    try:
        y = make(args)
        if cookies:
            y.cookiejar  # loads the file now, so a bad file shows here
            # never write the cookies back into the user's file
            y.cookiejar.save = lambda *a, **k: None
    except Exception:
        if not cookies:
            raise
        _bad_cookies[COOKIES] = mark
        sys.stderr.write("cookies.txt could not be read; going on without it\n")
        sys.stderr.flush()
        return None
    d[key] = (mark, y)
    return y


def with_cookies_first(kind, fn, ok=None):
    """Python _run_ytdlp_with_cookie_fallback: with cookies.txt first when there is
    one, then without it."""
    y = ydl(kind, True)
    if y is not None:
        try:
            r = fn(y)
            if ok is None or ok(r):
                return r
        except Exception:
            pass
    return fn(ydl(kind))


def send(obj):
    line = json.dumps(obj, ensure_ascii=True)
    with out_lock:
        sys.stdout.write(line + "\n")
        sys.stdout.flush()


def headers_text(h):
    return "".join("%s: %s\r\n" % (k, v) for k, v in (h or {}).items()
                   if k.lower() != "user-agent")


def ffmpeg_cookies(y, url):
    # the cookies for the media link itself, in ffmpeg's -cookies form (yt-dlp's FFmpegFD does the same)
    try:
        if y is None or not url.startswith("http"):
            return ""
        return "".join("%s=%s; path=%s; domain=%s;\r\n" % (c.name, c.value, c.path, c.domain)
                       for c in y.cookiejar.get_cookies_for_url(url))
    except Exception:
        return ""


def track(info, client, y=None):
    h = info.get("http_headers") or {}
    return {
        "vid": str(info.get("id") or ""),
        "title": str(info.get("title") or ""),
        "duration": str(int(info.get("duration") or 0)),
        "webpage_url": str(info.get("webpage_url") or ""),
        "uploader": str(info.get("uploader") or info.get("channel") or ""),
        "ua": str(h.get("User-Agent") or ""),
        "url": str(info.get("url") or ""),
        "live": "1" if info.get("is_live") else "0",
        "headers": headers_text(h),
        "client": client,
        "cookies": ffmpeg_cookies(y, str(info.get("url") or "")),
    }


def first(info):
    if info and info.get("_type") == "playlist":
        ents = [e for e in (info.get("entries") or []) if e]
        return ents[0] if ents else None
    return info


_SEARCH_LOCK = threading.Lock()
_SEARCHES = {}


def shared_search(words, n):
    """1.0: one flat YouTube search for p's two parallel lookups (the n/b list with its quick
    "Now Playing" title, and the song itself), so both get the same first video and YouTube is
    asked once. A result is reused for 30 seconds; the second caller waits for the first."""
    n = max(int(n), 10)
    key = words.strip().lower()
    with _SEARCH_LOCK:
        ent = _SEARCHES.get(key)
        if ent and (time.time() - ent["t"] > 30 or (ent["ev"].is_set() and ent["n"] < n)):
            ent = None
        mine = ent is None
        if mine:
            ent = {"ev": threading.Event(), "t": time.time(), "n": n, "info": None, "err": None}
            _SEARCHES[key] = ent
            for k in [k for k, v in _SEARCHES.items() if time.time() - v["t"] > 120]:
                _SEARCHES.pop(k, None)
    if mine:
        try:
            ent["info"] = with_cookies_first(
                "mix", lambda y: y.extract_info("ytsearch%d:%s" % (n, words), download=False),
                ok=lambda r: any((r or {}).get("entries") or [])) or {}
        except Exception as ex:
            ent["err"] = ex
            with _SEARCH_LOCK:
                if _SEARCHES.get(key) is ent:
                    _SEARCHES.pop(key, None)
        finally:
            ent["ev"].set()
    elif not ent["ev"].wait(45):
        raise Exception("search timed out")
    if ent["err"] is not None:
        raise ent["err"]
    return ent["info"] or {}


def visitor_data(force=False):
    """1.3: YouTube's visitor ID for the fast2 lookup, or "" (then fast2 is skipped)."""
    with _VD_LOCK:
        age = time.time() - _VD["t"]
        if not force and _VD["v"] and age < 6 * 3600:
            return _VD["v"]
        if not force and _VD["t"] and not _VD["v"] and age < 300:
            return ""   # failed a moment ago: don't ask on every song
        v = ""
        try:
            from yt_dlp.networking import Request
            body = json.dumps({"context": {"client": {"clientName": "WEB",
                               "clientVersion": "2.20251110.01.00", "hl": "en"}}}).encode()
            req = Request("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false", data=body,
                          headers={"Content-Type": "application/json"})
            with ydl("flat").urlopen(req) as f:
                v = str((json.loads(f.read().decode("utf-8")).get("responseContext") or {})
                        .get("visitorData") or "")
        except Exception as ex:
            sys.stderr.write("visitor id: %s\n" % str(ex)[:200])
            sys.stderr.flush()
        _VD.update(v=v, t=time.time())
        return v


def oembed_author(vid):
    """1.3: the channel name, from YouTube's oEmbed (one small request)."""
    try:
        with ydl("flat").urlopen("https://www.youtube.com/oembed?format=json&url="
                                 "https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D" + vid) as f:
            return str(json.loads(f.read().decode("utf-8")).get("author_name") or "")
    except Exception:
        return ""


_VID_RE = None


def video_id(url):
    global _VID_RE
    if _VID_RE is None:
        _VID_RE = re.compile(r"^https?://(?:(?:www|m|music)\.)?(?:youtube\.com/(?:watch\?(?:.*&)?v=|shorts/|live/)"
                             r"|youtu\.be/)([A-Za-z0-9_-]{11})(?:[?&#/].*)?$")
    m = _VID_RE.match(url.strip())
    return m.group(1) if m else None


def cache_get(vid):
    """1.3: a stream link looked up in the last while (b, n, replays, search steps)."""
    with _CACHE_LOCK:
        ent = _CACHE.get(vid)
        if ent and time.time() < ent[0]:
            return dict(ent[1])
        _CACHE.pop(vid, None)
    return None


def cache_put(vid, t):
    if not vid or t.get("live") == "1" or t.get("cookies"):
        return
    m = re.search(r"[?&/]expire[=/](\d+)", t.get("url") or "")
    until = time.time() + 3 * 3600
    if m:
        until = min(until, int(m.group(1)) - 3600)   # an hour of the link's life left at least
    if until <= time.time():
        return
    with _CACHE_LOCK:
        _CACHE[vid] = (until, dict(t))
        if len(_CACHE) > 300:
            for k in sorted(_CACHE, key=lambda k: _CACHE[k][0])[:100]:
                _CACHE.pop(k, None)


def fast2(target, vid, hint):
    """1.3: the one-request lookup, or None (then the old lookups run)."""
    y = ydl("fast2")
    if y is None:
        return None
    name = str((hint or {}).get("channel") or (hint or {}).get("uploader") or "")
    fut = None if name else _AUX.submit(oembed_author, vid)
    try:
        info = first(y.extract_info(target, download=False))
    except Exception as ex:
        msg = str(ex)
        if "isitor" in msg or "Sign in to confirm" in msg:
            visitor_data(force=True)
        return None
    if not info or not info.get("url") or info.get("is_live") or info.get("live_status") in ("is_live", "is_upcoming"):
        return None
    t = track(info, "fast2")
    if not t["uploader"]:
        if not name and fut is not None:
            try:
                name = fut.result(timeout=3)
            except Exception:
                name = ""
        t["uploader"] = name
    return t


def _search_words(q):
    m = re.match(r"^ytsearch(\d*):(.*)$", q, re.S)
    return (int(m.group(1) or 1), m.group(2)) if m else (None, None)


SITE_ROOT = {"pornhub": "https://www.pornhub.com/", "xnxx": "https://www.xnxx.com/"}


def _site_headers(site):
    """2.0: the headers a browser sends, used for the one retry after a refused page."""
    return ["--add-header", "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "--add-header", "Accept-Language: en-US,en;q=0.9",
            "--add-header", "Referer: " + SITE_ROOT.get(site, "https://www." + (site or "") + ".com/")]


def resolve_site(q, site):
    """Resolve adult-site pages to one muxed format, preserving extractor headers/cookies."""
    attempts = ["best[protocol^=http]/best", "best"]
    errors = []
    ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    # 2.0: with no cookies file the "with cookies" pass was byte-identical to the one without, so
    # half the attempts repeated a request that had just failed. Only try it when there is a file.
    cookie_passes = (True, False) if cookie_mark() is not None else (False,)
    for fmt in attempts:
        for use_cookies in cookie_passes:
            for with_headers in (False, True):
                args = ["--no-playlist", "--no-warnings", "--quiet", "--format", fmt,
                        "--socket-timeout", "25", "--geo-bypass", "--user-agent", ua]
                if site in ("pornhub", "xnxx"):
                    args.append("--no-check-certificates")
                if use_cookies:
                    args += ["--cookies", COOKIES]
                if with_headers:
                    args += _site_headers(site)
                try:
                    coll = Collect()
                    dl = make(args, coll)
                    info = first(dl.extract_info(q, download=False))
                except Exception as ex:
                    msg = str(ex)
                    errors.append(msg)
                    # 2.0: a 403 is the page itself being refused, so the same request is worth one
                    # more try as a browser. Any other failure is not a header problem, so it does
                    # not get the extra attempt.
                    if "403" in msg and not with_headers:
                        continue
                    break
                if not info:
                    # 1.9.33: yt-dlp's own words, not just "no info". "Sign in to confirm your age"
                    # means the cookies gate, "not available in your country" means geo, an
                    # unsupported-URL complaint means the page shape changed, and a 404 means gone.
                    why = coll.why()
                    errors.append("site extractor returned no info" + (": " + why if why else ""))
                    break
                info = dict(info)
                formats = info.get("formats") or []
                muxed = [f for f in formats if f.get("url") and f.get("vcodec") not in (None, "none")
                         and f.get("acodec") not in (None, "none")]
                if muxed:
                    # Prefer direct MP4/HTTP when present, since it is more reliable in ffmpeg;
                    # HLS remains a valid fallback, never confuse separate DASH video/audio URLs.
                    direct = [f for f in muxed if not str(f.get("protocol") or "").startswith("m3u8")
                              and not str(f.get("url") or "").split("?", 1)[0].endswith(".m3u8")]
                    candidates = direct or muxed
                    best = max(candidates, key=lambda f: (int(f.get("height") or 0), float(f.get("tbr") or 0)))
                    info["url"] = best.get("url")
                    info["http_headers"] = {**(info.get("http_headers") or {}), **(best.get("http_headers") or {})}
                if info.get("url"):
                    return track(info, "site:" + site, dl)
                errors.append("no playable muxed media format")
                break
    last = errors[-1] if errors else "no playable format"
    if "403" in last:
        # 2.0: say what it means and what he can do, instead of only the raw code.
        raise Exception("the site refused the page (HTTP 403), even with a browser's headers. That "
                        "looks like the site is blocked from this network. If other sites play fine, "
                        "turn on the proxy in More options and try again. (" + last + ")")
    raise Exception(last)


def resolve(q, nocache=False):
    target = q
    hint = None
    if q.startswith("ytsearch"):
        # Search once, flat (one request), then extract only that video.
        # 1.0 fix: the top search result can be a channel or a playlist ("p lofi girl" got the
        # Lofi Girl channel, played as watch?v=<channel id> and failed): take the first video.
        _, words = _search_words(q)
        info = shared_search(words, 10) if words is not None else (ydl("flat").extract_info(q, download=False) or {})
        ents = [x for x in (info.get("entries") or [info]) if x]
        vids = [x for x in ents if x.get("id") and x.get("ie_key") in (None, "Youtube")
                and len(str(x.get("id"))) == 11]
        e = vids[0] if vids else None
        if not e:
            raise Exception("No results")
        hint = e
        target = "https://www.youtube.com/watch?v=" + e["id"]
    vid = video_id(target)
    if vid and not nocache:
        t = cache_get(vid)
        if t:
            t["client"] = t.get("client", "") + ", cached"
            return t
    live_hint = hint is not None and (hint.get("live_status") in ("is_live", "is_upcoming")
                                      or not hint.get("duration"))
    # 2.3: a retry (nocache) is asked for when the link just refused to play, so it must not go
    # back to the same fast client that produced it: YouTube answers some videos' media URLs with
    # 404 for the visionOS client, and the old code retried with exactly that client, so the retry
    # failed the same way and the bot said "Server returned 404". A retry now uses yt-dlp's own
    # clients only (with cookies first, then without).
    if vid and not live_hint and not nocache:
        t = fast2(target, vid, hint)
        if t:
            cache_put(vid, t)
            return t
    errors = []
    cookie_err = None
    # 0.26: with cookies.txt, after the fast client (which can't use cookies) yt-dlp's own
    # clients run with the cookies first (members-only, age check), then without them.
    kinds = (("full", True), ("full", False)) if nocache else (("fast", False), ("full", True), ("full", False))
    for kind, ck in kinds:
        y = ydl(kind, ck)
        if y is None:
            continue
        try:
            info = first(y.extract_info(target, download=False))
            if info and info.get("url"):
                t = track(info, kind + (" + cookies" if ck else ""), y if ck else None)
                if not ck:
                    cache_put(vid, t)
                return t
            errors.append(kind + ": no playable format")
        except Exception as ex:
            errors.append(str(ex))
            if ck:
                cookie_err = str(ex)
    if cookie_err:
        raise Exception(cookie_err)
    raise Exception(errors[-1] if errors else "lookup failed")


def mix(v, n):
    return listing("https://www.youtube.com/watch?v=%s&list=RD%s" % (v, v), n)


def listing(url, n):
    sn, words = _search_words(url)
    if words is not None:
        info = shared_search(words, sn)   # 1.0: shared with resolve (see shared_search)
    else:
        info = with_cookies_first("mix", lambda y: y.extract_info(url, download=False),
                                  ok=lambda r: any((r or {}).get("entries") or [])) or {}
    lines = []
    for e in (info.get("entries") or [])[:n]:
        if e and e.get("id"):
            # 2.12: the entry's own page as a fifth field (SoundCloud's permalink); the app
            # needs it to play a result, because a SoundCloud id is not a URL.
            lines.append("%s\t%s\t%d\t%s\t%s" % (e["id"], (e.get("title") or "").replace("\t", " "),
                                             int(e.get("duration") or 0),
                                             (e.get("channel") or e.get("uploader") or "").replace("\t", " "),
                                             (e.get("webpage_url") or e.get("url") or "").replace("\t", " ")))
    return {"lines": "\n".join(lines)}


def plist(url):
    # Python fetch_playlist_videos: up to 3 tries while fewer entries came back than the
    # playlist says it has (YouTube pages sometimes come back short).
    best, best_title, best_total, err = [], "", 0, None
    for attempt in range(3):
        try:
            info = with_cookies_first("plist", lambda y: y.extract_info(url, download=False) or {},
                                      ok=lambda r: any(r.get("entries") or [])) or {}
        except Exception as ex:
            err = ex
            time.sleep(1.5)
            continue
        lines = []
        for e in (info.get("entries") or []):
            if not e:
                continue
            vid = str(e.get("id") or "")
            u = str(e.get("url") or e.get("webpage_url") or "")
            ie = str(e.get("ie_key") or "").lower()
            if vid and not vid.startswith("http") and (ie == "youtube" or "youtu" in u
                                                     or not u.startswith("http")):
                # Python builds https://www.youtube.com/watch?v=<id> for every entry
                u = "https://www.youtube.com/watch?v=" + vid
            if not u.startswith("http"):
                continue
            title = str(e.get("title") or vid or "Unknown").replace("\t", " ").replace("\n", " ")
            lines.append("%s\t%s\t%d" % (u, title, int(e.get("duration") or 0)))
        total = int(info.get("playlist_count") or 0)
        if len(lines) > len(best):
            best, best_title, best_total = lines, str(info.get("title") or ""), total
        if best and (not total or len(best) >= min(total, PLIST_MAX)):
            break
        time.sleep(1.5)
    if not best and err is not None:
        raise err
    return {"lines": "\n".join(best), "title": best_title.replace("\n", " "),
            "total": str(best_total)}


# ---------------------------------------------------------------------------
# 0.17: YouTube Music (ytm). Copied from Parekoy 3.3 (yt_streamer.pyw): the
# search-provider section, the Topic helpers it uses and ytm_autoplay_pick.
# ---------------------------------------------------------------------------
import re  # noqa: E402
import random  # noqa: E402
import unicodedata as _dj_ud  # noqa: E402


_DJ_ATV = "MUSIC_VIDEO_TYPE_ATV"

# Artists: "Display name|alias|alias". The aliases are other ways the name
# is written in titles/channels.


_DJ_TOPIC_PAGES = [(1, 40), (41, 100), (101, 180)]


def _dj_fold(s):
    s = _dj_ud.normalize("NFKD", str(s or ""))
    s = "".join(c for c in s if not _dj_ud.combining(c))
    return s.lower().replace("&", " and ")


def _dj_norm(s):
    return re.sub(r"[^a-z0-9]+", " ", _dj_fold(s)).strip()


_DJ_TOPIC_SUFFIX_RE = re.compile(r"\s+-\s+topic\s*$", re.I)
# Albums that are live shows, karaoke or tribute records: their tracks have
# crowd noise, talking or someone else singing.


def dj_is_topic(entry):
    """True only for YouTube's auto-generated Topic tracks. YouTube Music
    labels them MUSIC_VIDEO_TYPE_ATV (official music videos are _OMV, fan
    uploads _UGC). Big artists' Topic channels are merged into their official
    channel, so the uploader often reads 'Linkin Park', not 'Linkin Park -
    Topic'; the ATV label is what counts. An entry without the label counts
    only when its uploader is an 'Artist - Topic' channel."""
    mvt = str(entry.get("music_video_type") or "")
    if mvt:
        return mvt == _DJ_ATV
    for k in ("channel", "uploader"):
        if _DJ_TOPIC_SUFFIX_RE.search(str(entry.get(k) or "")):
            return True
    return False


def _dj_topic_artists(entry):
    """The track's credited artists, main artist first."""
    arts = [str(a).strip() for a in (entry.get("artists") or []) if str(a or "").strip()]
    if not arts:
        for k in ("channel", "uploader"):
            c = str(entry.get(k) or "")
            if _DJ_TOPIC_SUFFIX_RE.search(c):
                arts = [_DJ_TOPIC_SUFFIX_RE.sub("", c).strip()]
                break
    return arts


def _dj_dig(obj, path):
    for p in path:
        try:
            obj = obj[p]
        except (KeyError, IndexError, TypeError):
            return None
    return obj


_DJ_YTM_TYPE_PATHS = (
    ("overlay", "musicItemThumbnailOverlayRenderer", "content", "musicPlayButtonRenderer",
     "playNavigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs",
     "watchEndpointMusicConfig", "musicVideoType"),
    ("flexColumns", 0, "musicResponsiveListItemFlexColumnRenderer", "text", "runs", 0,
     "navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs",
     "watchEndpointMusicConfig", "musicVideoType"),
)


_DJ_DUR_RE = re.compile(r"^\d{1,2}(?::\d{2}){1,2}$")


def _dj_ytm_row_info(r):
    """Read one YouTube Music song row: its type (ATV = Topic track), the
    artists (main first) with their artist-page IDs, the album and length."""
    info = {}
    for p in _DJ_YTM_TYPE_PATHS:
        v = _dj_dig(r, p)
        if isinstance(v, str) and v:
            info["music_video_type"] = v
            break
    runs = _dj_dig(r, ("flexColumns", 1, "musicResponsiveListItemFlexColumnRenderer",
                       "text", "runs")) or []
    artists, ids, album, dur = [], [], "", None
    section = 0     # 0 = artists, then album, then length (split by ' • ')
    for run in runs:
        text = str(run.get("text") or "")
        if text.strip() == "•":
            section += 1
            continue
        be = _dj_dig(run, ("navigationEndpoint", "browseEndpoint")) or {}
        ptype = _dj_dig(be, ("browseEndpointContextSupportedConfigs",
                             "browseEndpointContextMusicConfig", "pageType")) or ""
        t = text.strip()
        if _DJ_DUR_RE.match(t):
            sec = 0
            for x in t.split(":"):
                sec = sec * 60 + int(x)
            dur = sec
        elif ptype == "MUSIC_PAGE_TYPE_ALBUM":
            album = t
        elif ptype in ("MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL") or (
                section == 0 and t and t not in (",", "&", "and", "x", "Song")):
            if section == 0 or ptype:
                artists.append(t)
                ids.append(be.get("browseId") or "")
    if artists:
        info["artists"] = artists
        info["artist_ids"] = ids
        info["channel"] = artists[0] + " - Topic" if info.get("music_video_type") == _DJ_ATV else artists[0]
    if album:
        info["album"] = album
    if dur:
        info["duration"] = dur
    return info


def _dj_verify_topic(ydl, vid):
    """Backup check, used only if YouTube Music rows can't be read: open the
    video's page and look for YouTube's Topic-track markers."""
    i = ydl.extract_info(f"https://www.youtube.com/watch?v={vid}", download=False, process=False) or {}
    desc = str(i.get("description") or "")
    chan = str(i.get("channel") or i.get("uploader") or "")
    topic = bool(_DJ_TOPIC_SUFFIX_RE.search(chan)) or (
        "Auto-generated by YouTube." in desc and desc.lstrip().startswith("Provided to YouTube by"))
    arts = i.get("artists") or ([i["artist"]] if i.get("artist") else [])
    if not arts and _DJ_TOPIC_SUFFIX_RE.search(chan):
        arts = [_DJ_TOPIC_SUFFIX_RE.sub("", chan)]
    return {"id": vid, "title": i.get("track") or i.get("title"),
            "channel": chan, "uploader": i.get("uploader"),
            "duration": i.get("duration"), "live_status": i.get("live_status"),
            "is_live": i.get("is_live"), "artists": [str(a) for a in arts],
            "album": i.get("album") or "",
            "music_video_type": _DJ_ATV if topic else "NOT_TOPIC"}


def _dj_parse_page_query(query):
    """'Linkin Park @41-100' -> ('Linkin Park', 41, 100). Plain text -> page 1."""
    m = re.match(r"^(.*?)\s+@(\d+)-(\d+)$", query)
    if m:
        return m.group(1), int(m.group(2)), int(m.group(3))
    a, b = _DJ_TOPIC_PAGES[0]
    return query, a, b


def _dj_topic_search(query, count=None, verify_limit=12):
    """YouTube Music SONG search — Topic tracks (Art Tracks) only. Returns
    flat entries with id, title, artists, album, duration and
    music_video_type. Nothing is downloaded. There is no fallback to normal
    YouTube search: if this fails, the radio waits and tries again."""
    import yt_dlp as _ydl
    import urllib.parse as _up
    text, first, last = _dj_parse_page_query(query)
    if count:
        last = first + int(count) - 1
    opts = {"quiet": True, "no_warnings": True, "extract_flat": True,
            "skip_download": True, "socket_timeout": 15,
            "playliststart": first, "playlistend": last}
    if PROXY[0]:
        opts["proxy"] = PROXY[0]
    url = "https://music.youtube.com/search?q=" + _up.quote_plus(text) + "#songs"
    rows = {}
    with _ydl.YoutubeDL(opts) as ydl:
        hooked = False
        try:
            ie = ydl.get_info_extractor("YoutubeMusicSearchURL")
            orig = getattr(ie, "_music_reponsive_list_entry", None)
            if callable(orig):
                def _row(r, _orig=orig):
                    res = _orig(r)
                    try:
                        vid = _dj_dig(r, ("playlistItemData", "videoId"))
                        if vid:
                            rows[vid] = _dj_ytm_row_info(r)
                    except Exception:
                        pass
                    return res
                ie._music_reponsive_list_entry = _row
                hooked = True
        except Exception:
            hooked = False
        info = ydl.extract_info(url, download=False) or {}
        out = []
        unverified = []
        for e in info.get("entries") or []:
            if not e or not e.get("id"):
                continue
            d = {"id": e.get("id"), "title": e.get("title"), "channel": e.get("channel"),
                 "uploader": e.get("uploader"), "duration": e.get("duration"),
                 "live_status": e.get("live_status"), "is_live": e.get("is_live")}
            row = rows.get(d["id"])
            if row and row.get("music_video_type"):
                d.update(row)
                out.append(d)
            else:
                unverified.append(d)
        # yt-dlp changed and the rows couldn't be read: check a few songs
        # one by one instead (slower, but still Topic-only).
        if unverified and (not hooked or not out):
            for d in unverified[:verify_limit]:
                try:
                    out.append(_dj_verify_topic(ydl, d["id"]))
                except Exception:
                    continue
    return out


YT_PROVIDER = "youtube"
YTM_PROVIDER = "ytm"
_YTM_META = {}                 # video id -> track dict from a YouTube Music row
_YTM_META_LOCK = threading.Lock()
_YTM_META_MAX = 3000
_YTM_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
_YTM_PAGE_SUFFIX_RE = re.compile(r"\s+@\d+\s*-\s*\d+\s*$")


def ytm_clean_title(song, artists):
    """'Artist - Song' (two credited artists at most) from a YouTube Music row."""
    song = str(song or "").strip()
    arts = [str(a).strip() for a in (artists or []) if str(a or "").strip()]
    if not arts:
        return song
    return f"{' & '.join(arts[:2])} - {song}"


def ytm_entry_ok(entry):
    """True only for a playable Topic track: the ATV label (or an
    'Artist - Topic' uploader), a real video id, a title, and not live."""
    if not entry or not dj_is_topic(entry):
        return False
    if not _YTM_ID_RE.match(str(entry.get("id") or "")):
        return False
    if entry.get("is_live") or str(entry.get("live_status") or "") in ("is_live", "is_upcoming"):
        return False
    return bool(str(entry.get("title") or "").strip())


def ytm_meta(video_id):
    """The YouTube Music track dict seen for this video id, or {}."""
    with _YTM_META_LOCK:
        return dict(_YTM_META.get(str(video_id or "")) or {})


def ytm_song_search(query, count=10, search_fn=None):
    """YouTube Music Songs search, Topic tracks only, best match first.
    Returns dicts: id, url, title ('Artist - Song'), song, artists, album,
    duration. An empty list means no Topic song was found; errors raise."""
    text = _YTM_PAGE_SUFFIX_RE.sub("", str(query or "")).strip()
    if not text:
        return []
    fn = search_fn or _dj_topic_search
    out, seen = [], set()
    for e in fn(text, max(1, int(count or 10))) or []:
        if not ytm_entry_ok(e):
            continue
        vid = str(e.get("id"))
        if vid in seen:
            continue
        seen.add(vid)
        arts = _dj_topic_artists(e)
        song = str(e.get("title") or "").strip()
        d = {"id": vid, "url": f"https://www.youtube.com/watch?v={vid}",
             "title": ytm_clean_title(song, arts), "song": song, "artists": arts,
             "album": str(e.get("album") or ""), "duration": e.get("duration")}
        out.append(d)
    if out:
        with _YTM_META_LOCK:
            if len(_YTM_META) > _YTM_META_MAX:
                for k in list(_YTM_META)[:_YTM_META_MAX // 2]:
                    _YTM_META.pop(k, None)
            for d in out:
                _YTM_META[d["id"]] = d
    return out


# Words in a video title that mark something other than the plain song.
_YTM_TITLE_JUNK_RE = re.compile(
    r"[\(\[][^\)\]]*(?:lyric|official|video|audio|visuali[sz]er|mv|m/v|hd|hq|4k|"
    r"live|karaoke|remaster)[^\)\]]*[\)\]]", re.I)


def _ytm_clean_video_title(title, channel=""):
    """(artist guess, song guess) from a normal YouTube video title."""
    t = _YTM_TITLE_JUNK_RE.sub(" ", str(title or ""))
    t = re.sub(r"\s*\|.*$", "", t)
    t = re.sub(r"\s+", " ", t).strip(" -–—")
    ch = _DJ_TOPIC_SUFFIX_RE.sub("", str(channel or ""))
    ch = re.sub(r"(?i)\s*(vevo|official|music|records)\s*$", "", ch).strip()
    m = re.match(r"^(.+?)\s+[-–—]\s+(.+)$", t)
    if m:
        return m.group(1).strip(), m.group(2).strip()
    return ch, t


def ytm_topic_version(video_id, title, channel="", search_fn=None):
    """The Topic track for a recommended video: the video itself when
    YouTube Music lists it as a Topic song, or the Topic song with the same
    name by the same artist. None when there is no exact Topic match."""
    artist, song = _ytm_clean_video_title(title, channel)
    if not song:
        return None
    res = ytm_song_search(f"{artist} {song}".strip(), 5, search_fn=search_fn)
    for d in res:
        if d["id"] == video_id:
            return d
    want_song = _dj_norm(song)
    want_artist = _dj_norm(artist)
    for d in res:
        if _dj_norm(d["song"]) != want_song:
            continue
        names = [_dj_norm(a) for a in d["artists"]]
        if want_artist and any(n and (n in want_artist or want_artist in n) for n in names):
            return d
    return None




def ytm_autoplay_pick(current_id, current_title, history, related_fn=None,
                      search_fn=None, max_checks=4, rng=None):
    """Next autoplay song when YouTube Music is the provider. Topic tracks
    only — never a normal video, with no fallback to YouTube's own picks.
      1) Songs from YouTube's mix for the current song, each turned into its
         Topic version (exact match only).
      2) Other Topic songs by the current song's artist(s).
    Skips anything in history and the current song. Returns a track dict
    (as from ytm_song_search) or None."""
    rng = rng or random
    played = set(history or ())
    if current_id:
        played.add(current_id)

    def _fresh(d):
        return d and d.get("id") and d["id"] not in played

    # 1) YouTube's mix (related songs), converted to Topic tracks.
    if related_fn and current_id:
        try:
            related = [e for e in (related_fn(current_id) or [])
                       if e and e.get("id") and e.get("id") not in played]
        except Exception:
            related = []
        pool = related[:12]
        rng.shuffle(pool)
        for e in pool[:max_checks]:
            try:
                d = ytm_topic_version(e.get("id"), e.get("title"),
                                      e.get("channel") or e.get("uploader") or "",
                                      search_fn=search_fn)
            except Exception:
                d = None
            if _fresh(d):
                return d

    # 2) More Topic songs by the same artist(s).
    meta = ytm_meta(current_id)
    artists = list(meta.get("artists") or [])
    if not artists:
        a, s = _ytm_clean_video_title(current_title or "")
        if a:
            artists = [a]
    queries = artists[:2] or ([str(current_title).strip()] if str(current_title or "").strip() else [])
    for q in queries:
        try:
            res = ytm_song_search(q, 25, search_fn=search_fn)
        except Exception:
            continue
        fresh = [d for d in res if _fresh(d)]
        if fresh:
            return rng.choice(fresh[:10])
    return None


def _ytm_related_entries(video_id):
    """Python _ytm_related_entries: YouTube Music's radio (mix) for the song,
    as flat entries. Only candidates: ytm_autoplay_pick keeps a song only
    when it finds its Topic version."""
    opts = {'quiet': True, 'no_warnings': True, 'nocheckcertificate': True,
            'extract_flat': True, 'playlistend': 25, 'socket_timeout': 15, 'logger': Quiet()}
    if PROXY[0]:
        opts['proxy'] = PROXY[0]
    with yt_dlp.YoutubeDL(opts) as y:
        data = y.extract_info(
            "https://music.youtube.com/watch?v=%s&list=RDAMVM%s" % (video_id, video_id),
            download=False) or {}
    return [{'id': e.get('id'), 'title': e.get('title'),
             'channel': e.get('channel') or e.get('uploader') or ''}
            for e in (data.get('entries') or []) if e and e.get('id')]


def _ytm_line(d):
    arts = "|".join(str(a).replace("\t", " ").replace("|", " ") for a in (d.get("artists") or []))
    dur = d.get("duration")
    return "%s\t%s\t%s\t%s" % (d.get("id"), str(d.get("title") or "").replace("\t", " ").replace("\n", " "),
                               "" if dur is None else int(dur), arts)


def ytmsearch(q, n):
    """0.17: YouTube Music Songs search, Topic tracks only (Python ytm_song_search)."""
    return {"lines": "\n".join(_ytm_line(d) for d in ytm_song_search(q, n))}


def ytmauto(v, title, played, avoid):
    """0.17: the next autoplay song with YouTube Music (Python ytm_autoplay_pick).
    avoid: the Android rule from 0.15, main artists of the last songs, skipped too."""
    avoid_n = set(_dj_norm(a) for a in avoid if _dj_norm(a))
    hist = set(played)
    for _ in range(3):
        d = ytm_autoplay_pick(v, title, hist, related_fn=_ytm_related_entries)
        if not d:
            break
        arts = d.get("artists") or []
        if not avoid_n or not arts or _dj_norm(arts[0]) not in avoid_n:
            return {"lines": _ytm_line(d)}
        hist.add(d["id"])
    return {"lines": ""}


def handle(req):
    t0 = time.time()
    rid = req.get("id", "")
    try:
        op = req.get("op")
        if "proxy" in req:
            set_proxy(req.get("proxy") or "")
        if (op == "resolve_site"):
            res = resolve_site(req["q"], req.get("site", ""))
        elif op == "resolve":
            res = resolve(req["q"], req.get("nocache") == "1")
        elif op == "mix":
            res = mix(req["v"], int(req.get("n") or 25))
        elif op == "list":
            res = listing(req["url"], int(req.get("n") or 25))
        elif op == "plist":
            res = plist(req["url"])
        elif op == "ytmsearch":
            res = ytmsearch(req["q"], int(req.get("n") or 10))
        elif op == "ytmauto":
            res = ytmauto(req.get("v") or "", req.get("title") or "",
                          [x for x in (req.get("played") or "").split(",") if x],
                          [x for x in (req.get("avoid") or "").split("|") if x])
        elif op == "ping":
            res = {"version": yt_dlp.version.__version__}
        else:
            raise Exception("unknown op")
        res.update({"id": rid, "ok": "1"})
    except BaseException as ex:
        msg = str(ex).replace("\n", " ")
        if msg.startswith("ERROR: "):
            msg = msg[7:]
        res = {"id": rid, "ok": "0", "err": msg[:400]}
    res["ms"] = str(int((time.time() - t0) * 1000))
    send(res)


# 1.9.3: on a low-RAM phone (Android Go, 3 GB or less) the app sets PAREKOY_LEAN=1: two lookup
# threads instead of three, so fewer YouTube pages and JS challenge runs are in memory at once.
# Two, not one, so a long playlist load can't hold up every other bot's next song.
THREADS = 2 if os.environ.get("PAREKOY_LEAN") == "1" else 3


def main():
    pool = ThreadPoolExecutor(max_workers=THREADS)
    # Warm up: load the YouTube extractors now, not on the first song.
    try:
        y = ydl("fast")
        y.get_info_extractor("Youtube")
        y.get_info_extractor("YoutubeSearch")
        ydl("flat").get_info_extractor("YoutubeTab")
    except Exception:
        pass
    # 1.3: the visitor ID for fast2, and its YoutubeDL, now and not on the first song
    try:
        y2 = ydl("fast2")
        if y2 is not None:
            y2.get_info_extractor("Youtube")
    except Exception:
        pass
    # 1.3: each of the 3 lookup threads has its own YoutubeDLs; build them now in every thread
    # (and open a connection to YouTube with them), so the first song doesn't pay for it.
    gate = threading.Barrier(THREADS)

    def warm():
        try:
            gate.wait(10)
        except Exception:
            pass
        for kind in ("mix", "fast2", "fast"):
            try:
                y = ydl(kind)
                if y is None:
                    continue
                y.get_info_extractor("Youtube")
                y.get_info_extractor("YoutubeSearch")
                if kind != "fast":
                    y.urlopen("https://www.youtube.com/generate_204").read()
            except Exception:
                pass
    for _ in range(THREADS):
        pool.submit(warm)
    send({"id": "ready", "ok": "1", "version": yt_dlp.version.__version__,
          "python": sys.version.split()[0], "from": os.path.dirname(yt_dlp.__file__)})
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        pool.submit(handle, req)


if __name__ == "__main__":
    main()
