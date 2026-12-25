package com.parekoy.bot;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 2.14: a YouTube link from the share menu carries where to start (t=90, t=1m30s). The bot reads
 * it and starts there; a link with no timestamp, a site that has no such parameter, and a value
 * that makes no sense all start at the beginning instead of failing.
 */
public class StartTime214Test {

    private static void at(double want, String url) {
        assertEquals(url, want, YouTube.startSeconds(url), 0.001);
    }

    @Test
    public void theShareMenuForms() {
        at(90, "https://youtu.be/abc12345678?t=90");
        at(90, "https://youtu.be/abc12345678?t=90s");
        at(90, "https://www.youtube.com/watch?v=abc12345678&t=90");
        at(90, "https://www.youtube.com/watch?v=abc12345678&t=1m30s");
        at(90, "https://www.youtube.com/watch?v=abc12345678&t=1m30");
        at(3723, "https://www.youtube.com/watch?v=abc12345678&t=1h2m3s");
        at(3600, "https://www.youtube.com/watch?v=abc12345678&t=1h");
        at(120, "https://m.youtube.com/watch?v=abc12345678&t=2m");
        at(75, "https://music.youtube.com/watch?v=abc12345678&start=75");
    }

    @Test
    public void noTimestampMeansTheBeginning() {
        at(0, "https://youtu.be/abc12345678");
        at(0, "https://www.youtube.com/watch?v=abc12345678");
        at(0, "https://www.youtube.com/watch?v=abc12345678&list=PL123");
        at(0, "");
        at(0, null);
    }

    @Test
    public void anotherSiteIgnoresItsOwnT() {
        at(0, "https://vimeo.com/119195465?t=90");
        at(0, "https://soundcloud.com/artist/track?t=90");
        at(0, "https://archive.org/details/x?t=90");
        // a Drive link never carries a start point, file or folder
        at(0, "https://drive.google.com/file/d/0ByeS4oOUV-49Zzh4R1J6R09zazQ/view?t=90");
        at(0, "https://drive.google.com/drive/folders/1dQ4sx0-__Nvg65rxTSgQrl7VyW_FZ9QI?t=90");
    }

    @Test
    public void nonsensePlaysFromTheStart() {
        at(0, "https://youtu.be/abc12345678?t=abc");
        at(0, "https://youtu.be/abc12345678?t=-5");
        at(0, "https://youtu.be/abc12345678?t=0");
        at(0, "https://youtu.be/abc12345678?t=");
        at(0, "https://youtu.be/abc12345678?t=1x2y");
        at(0, "https://youtu.be/abc12345678?t=999999999");
        at(0, "https://youtu.be/abc12345678?t=13h");
    }
}
