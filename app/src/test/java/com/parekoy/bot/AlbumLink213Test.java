package com.parekoy.bot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 2.13: an album or playlist link queues every track in order, a single track link plays just
 * that track, and u keeps working because the bare-link rule never sees a message with a command
 * in front of it.
 */
public class AlbumLink213Test {

    @Test
    public void bandcampAlbumsQueueAndTracksDoNot() {
        assertTrue(StreamSites.isAlbumLink("https://artist.bandcamp.com/album/an-album"));
        assertTrue(StreamSites.isAlbumLink("https://bandcamp.com/album/x"));
        assertFalse(StreamSites.isAlbumLink("https://artist.bandcamp.com/track/a-track"));
    }

    @Test
    public void audiomackAlbumsAndPlaylistsQueueAndSongsDoNot() {
        assertTrue(StreamSites.isAlbumLink("https://audiomack.com/artist/album/an-album"));
        assertTrue(StreamSites.isAlbumLink("https://audiomack.com/user/playlist/a-list"));
        assertFalse(StreamSites.isAlbumLink("https://audiomack.com/artist/song/a-song"));
    }

    @Test
    public void mixcloudPlaylistsQueueAndAShowDoesNot() {
        assertTrue(StreamSites.isAlbumLink("https://www.mixcloud.com/dj/playlists/a-list/"));
        assertFalse("a show is one cloudcast, not a list",
                StreamSites.isAlbumLink("https://www.mixcloud.com/djname/a-show/"));
    }

    @Test
    public void theOtherSitesHaveNoAlbums() {
        assertFalse(StreamSites.isAlbumLink("https://soundcloud.com/artist/sets/a-set"));
        assertFalse(StreamSites.isAlbumLink("https://www.dailymotion.com/video/x9rofk8"));
        assertFalse(StreamSites.isAlbumLink("https://www.twitch.tv/videos/123456789"));
    }

    @Test
    public void internetArchiveItemsQueueEveryFile() {
        assertTrue(StreamSites.isAlbumLink("https://archive.org/details/some-concert"));
        assertTrue(StreamSites.isAlbumLink("https://www.archive.org/details/an-album?query=1"));
        assertTrue(StreamSites.isAlbumLink("https://archive.org/embed/some-item"));
        assertFalse("a single file is not an item page",
                StreamSites.isAlbumLink("https://archive.org/download/item/track01.mp3"));
    }

    @Test
    public void jamendoAlbumsAndVimeoShowcasesQueue() {
        assertTrue(StreamSites.isAlbumLink("https://www.jamendo.com/album/121486/duck-on-cover"));
        assertTrue(StreamSites.isAlbumLink("https://vimeo.com/album/3253534"));
        assertTrue(StreamSites.isAlbumLink("https://vimeo.com/showcase/3253534"));
        assertFalse("a Vimeo video is one video", StreamSites.isAlbumLink("https://vimeo.com/119195465"));
        assertFalse("a HearThis.at track is one track",
                StreamSites.isAlbumLink("https://hearthis.at/moofi/dr-kreep"));
    }

    @Test
    public void googleDriveFoldersQueueAndSingleFilesDoNot() {
        assertTrue(StreamSites.isAlbumLink("https://drive.google.com/drive/folders/1dQ4sx0-__Nvg65rxTSgQrl7VyW_FZ9QI"));
        assertTrue(StreamSites.isAlbumLink("https://docs.google.com/drive/folders/abc123"));
        assertFalse("a single Drive file is one track",
                StreamSites.isAlbumLink("https://drive.google.com/file/d/0ByeS4oOUV-49Zzh4R1J6R09zazQ/view"));
        assertFalse(StreamSites.isAlbumLink("https://drive.google.com/uc?export=download&id=0ByeS4oOUV-49Zzh4R1J6R09zazQ"));
    }

    @Test
    public void theFourNewSitesAreNamedForTheLogAndTheTrack() {
        assertEquals("Internet Archive", StreamSites.siteNameFor("https://archive.org/details/x"));
        assertEquals("HearThis.at", StreamSites.siteNameFor("https://hearthis.at/moofi/dr-kreep"));
        assertEquals("Jamendo", StreamSites.siteNameFor("https://www.jamendo.com/album/1/x"));
        assertEquals("Vimeo", StreamSites.siteNameFor("https://vimeo.com/119195465"));
        assertEquals("Google Drive", StreamSites.siteNameFor("https://drive.google.com/file/d/abc123"));
        assertEquals("TikTok", StreamSites.siteNameFor("https://www.tiktok.com/@user/live"));
        assertEquals("TikTok", StreamSites.siteNameFor("https://vm.tiktok.com/abc123"));
    }

    @Test
    public void tiktokIsNeverAnAlbum() {
        // A live stream and a video are each one thing: no queueing rule for TikTok.
        assertFalse(StreamSites.isAlbumLink("https://www.tiktok.com/@user/live"));
        assertFalse(StreamSites.isAlbumLink("https://www.tiktok.com/@user/video/7210809319192726273"));
        assertFalse(StreamSites.isAlbumLink("https://vm.tiktok.com/abc123"));
    }

    @Test
    public void theSiteIsNamedForTheLogAndTheTrack() {
        assertEquals("Bandcamp", StreamSites.siteNameFor("https://artist.bandcamp.com/album/x"));
        assertEquals("Mixcloud", StreamSites.siteNameFor("https://www.mixcloud.com/dj/a-show/"));
        assertEquals("Audiomack", StreamSites.siteNameFor("https://audiomack.com/artist/song/x"));
        assertEquals("SoundCloud", StreamSites.siteNameFor("https://soundcloud.com/a/b"));
        assertEquals("Dailymotion", StreamSites.siteNameFor("https://dai.ly/x9rofk8"));
        assertEquals("Twitch", StreamSites.siteNameFor("https://clips.twitch.tv/abc"));
    }

    @Test
    public void everyLinkGoesThroughTheCommands() {
        // No bare-link playback: a link on its own is an ordinary message that reaches the command
        // switch, and u <link> is how a link from any of these six sites is played.
        assertEquals("command", ParekoyBot.messageKind("https://artist.bandcamp.com/album/x"));
        assertEquals("command", ParekoyBot.messageKind("u https://artist.bandcamp.com/album/x"));
        assertEquals("command", ParekoyBot.messageKind("u https://www.mixcloud.com/djname/a-show/"));
        assertEquals("command", ParekoyBot.messageKind("u https://audiomack.com/artist/song/a-song"));
        assertEquals("command", ParekoyBot.messageKind("u https://soundcloud.com/artist/track"));
        assertEquals("command", ParekoyBot.messageKind("u https://www.dailymotion.com/video/x9rofk8"));
        assertEquals("command", ParekoyBot.messageKind("u https://www.twitch.tv/somechannel"));
        assertEquals("command", ParekoyBot.messageKind("u https://archive.org/details/some-concert"));
        assertEquals("command", ParekoyBot.messageKind("u https://hearthis.at/moofi/dr-kreep"));
        assertEquals("command", ParekoyBot.messageKind("u https://www.jamendo.com/album/1/x"));
        assertEquals("command", ParekoyBot.messageKind("u https://vimeo.com/119195465"));
    }
}
