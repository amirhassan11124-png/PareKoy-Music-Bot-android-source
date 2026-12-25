package com.parekoy.bot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * 2.12: SoundCloud and Dailymotion are found by the yt-dlp the app already ships. This checks the
 * two things the bot adds: which pasted links belong to which site, and what yt-dlp is asked for.
 */
public class StreamSites212Test {

    @Test
    public void soundcloudLinks() {
        assertEquals("https://soundcloud.com/artist/track",
                StreamSites.link(StreamSites.Site.SOUNDCLOUD, "https://soundcloud.com/artist/track"));
        assertEquals("https://on.soundcloud.com/x", StreamSites.link(StreamSites.Site.SOUNDCLOUD,
                "  https://on.soundcloud.com/x "));
        assertEquals("https://m.soundcloud.com/artist/track",
                StreamSites.link(StreamSites.Site.SOUNDCLOUD, "https://m.soundcloud.com/artist/track"));
        assertNull(StreamSites.link(StreamSites.Site.SOUNDCLOUD, "lofi beats"));
        assertNull("a YouTube link is not a SoundCloud link",
                StreamSites.link(StreamSites.Site.SOUNDCLOUD, "https://www.youtube.com/watch?v=abc12345678"));
    }

    @Test
    public void dailymotionLinks() {
        assertEquals("https://www.dailymotion.com/video/x9rofk8",
                StreamSites.link(StreamSites.Site.DAILYMOTION, "https://www.dailymotion.com/video/x9rofk8"));
        assertEquals("https://dai.ly/x9rofk8",
                StreamSites.link(StreamSites.Site.DAILYMOTION, "https://dai.ly/x9rofk8"));
        assertNull(StreamSites.link(StreamSites.Site.DAILYMOTION, "lofi beats"));
        assertNull("a SoundCloud link is not a Dailymotion link",
                StreamSites.link(StreamSites.Site.DAILYMOTION, "https://soundcloud.com/artist/track"));
    }

    @Test
    public void soundcloudSearchesWithItsOwnKey() {
        assertEquals("scsearch10:lofi beats", StreamSites.searchTarget(StreamSites.Site.SOUNDCLOUD, "lofi beats"));
        assertEquals("scsearch10:lofi beats", StreamSites.searchTarget(StreamSites.Site.SOUNDCLOUD, "  lofi beats  "));
    }

    @Test
    public void dailymotionSearchesItsSearchPage() {
        assertEquals("https://www.dailymotion.com/search/lofi%20beats/videos",
                StreamSites.searchTarget(StreamSites.Site.DAILYMOTION, "lofi beats"));
        assertEquals("https://www.dailymotion.com/search/lofi%20music/videos",
                StreamSites.searchTarget(StreamSites.Site.DAILYMOTION, "lofi music"));
    }

    @Test
    public void theCommandsAndTheNamesTheBotSays() {
        assertEquals("sc", StreamSites.Site.SOUNDCLOUD.key);
        assertEquals("SoundCloud", StreamSites.Site.SOUNDCLOUD.label);
        assertEquals("dm", StreamSites.Site.DAILYMOTION.key);
        assertEquals("Dailymotion", StreamSites.Site.DAILYMOTION.label);
    }
}
