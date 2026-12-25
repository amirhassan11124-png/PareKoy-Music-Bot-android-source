package com.parekoy.bot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;

/**
 * 2.11: the check on opening the app only asks GitHub and says whether the phone is behind. It
 * never downloads, and a phone whose version cannot be read is not called out of date.
 */
public class YtDlpCheck211Test {

    private static final File F = new File("/tmp/does-not-matter/yt-dlp");

    private static YtDlpUpdater.VersionReader version(String v) {
        return f -> v;
    }

    private static YtDlpUpdater.Newest newest(String v) {
        return c -> v;
    }

    @Test
    public void aDifferentNewestBuildIsNewer() {
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, version("2026.11.12"), YtDlpUpdater.Channel.STABLE,
                newest("2026.12.23"));
        assertEquals("2026.11.12", c.installed);
        assertEquals("2026.12.23", c.newest);
        assertNull(c.problem);
        assertEquals(YtDlpUpdater.Channel.STABLE, c.channel);
        assertTrue("a newer stable build", c.newer());
    }

    @Test
    public void theSameBuildIsNotNewer() {
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, version("2026.12.23"), YtDlpUpdater.Channel.STABLE,
                newest("2026.12.23"));
        assertFalse(c.newer());
    }

    @Test
    public void goingFromNightlyToStableAsksOnceToo() {
        // Stable's newest is older by date, but it is not the build the phone has.
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, version("2026.12.23.015930"), YtDlpUpdater.Channel.STABLE,
                newest("2026.12.23"));
        assertTrue(c.newer());
        assertEquals(YtDlpUpdater.Channel.STABLE, c.channel);
    }

    @Test
    public void theNightlyChannelIsAsked() {
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, version("2026.12.20.015930"), YtDlpUpdater.Channel.NIGHTLY,
                newest("2026.12.23.015930"));
        assertEquals(YtDlpUpdater.Channel.NIGHTLY, c.channel);
        assertTrue(c.newer());
    }

    @Test
    public void anUnreadableVersionIsNotCalledOutOfDate() {
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, f -> { throw new IOException("no python"); },
                YtDlpUpdater.Channel.STABLE, newest("2026.12.23"));
        assertNull(c.installed);
        assertFalse("nothing is promised when the phone's version is unknown", c.newer());
    }

    @Test
    public void aFailedLookupSaysNothing() {
        YtDlpUpdater.Check c = YtDlpUpdater.check(F, version("2026.11.12"), YtDlpUpdater.Channel.STABLE,
                ch -> { throw new IOException("HTTP 403 from api.github.com"); });
        assertNull(c.newest);
        assertEquals("HTTP 403 from api.github.com", c.problem);
        assertFalse("no prompt when GitHub could not be asked", c.newer());
    }
}
