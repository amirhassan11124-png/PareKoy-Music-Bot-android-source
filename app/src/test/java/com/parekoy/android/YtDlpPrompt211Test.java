package com.parekoy.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.parekoy.bot.YtDlpUpdater;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * 2.11: opening the app with a newer yt-dlp on the user's channel shows one prompt with Update now
 * and Later. Later closes it and the same launch does not ask again; the next launch asks again.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class YtDlpPrompt211Test {

    private Context ctx;

    @Before
    public void setUp() throws Exception {
        ctx = ApplicationProvider.getApplicationContext();
        java.nio.file.Path ext = java.nio.file.Files.createTempDirectory("sdcard");
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(ext);
        ctx.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().putBoolean("asked_storage", true).apply();
        Field f = BotManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
    }

    private MainActivity open() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        return c.get();
    }

    private static List<String> texts(View v) {
        List<String> out = new ArrayList<>();
        if (v instanceof TextView) out.add(((TextView) v).getText().toString());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) out.addAll(texts(g.getChildAt(i)));
        }
        return out;
    }

    @Test
    public void aNewerBuildAsksOnceWithUpdateNowAndLater() {
        MainActivity a = open();
        a.ytDlpUpdateAvailable("2026.11.12", "2026.12.23", YtDlpUpdater.Channel.STABLE);
        ShadowLooper.idleMainLooper();

        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        assertNotNull("the prompt is shown", d);
        assertEquals("yt-dlp update", String.valueOf(Shadows.shadowOf(d).getTitle()));
        String all = texts(d.getWindow().getDecorView()).toString();
        assertTrue(all, all.contains("A new yt-dlp build is available."));
        assertTrue(all, all.contains("2026.11.12"));
        assertTrue(all, all.contains("2026.12.23"));
        assertTrue(all, all.contains("Stable channel"));

        assertEquals("Update now", d.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
        assertEquals("Later", d.getButton(DialogInterface.BUTTON_NEGATIVE).getText().toString());
    }

    @Test
    public void laterClosesItAndTheSameLaunchDoesNotAskAgain() {
        MainActivity a = open();
        a.ytDlpUpdateAvailable("2026.11.12", "2026.12.23", YtDlpUpdater.Channel.STABLE);
        ShadowLooper.idleMainLooper();
        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        d.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertFalse("Later closes it", d.isShowing());

        a.ytDlpUpdateAvailable("2026.11.12", "2026.12.23", YtDlpUpdater.Channel.STABLE);
        ShadowLooper.idleMainLooper();
        assertSame("no second prompt in the same launch", d, ShadowAlertDialog.getLatestDialog());
    }

    @Test
    public void theNightlyChannelIsNamedInThePrompt() {
        MainActivity a = open();
        a.ytDlpUpdateAvailable("2026.12.20.015930", "2026.12.23.015930", YtDlpUpdater.Channel.NIGHTLY);
        ShadowLooper.idleMainLooper();
        AlertDialog d = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        String all = texts(d.getWindow().getDecorView()).toString();
        assertTrue(all, all.contains("Nightly channel"));
    }

    @Test
    public void updateNowOpensTheUpdaterThatIsAlreadyThere() {
        MainActivity a = open();
        a.ytDlpUpdateAvailable("2026.11.12", "2026.12.23", YtDlpUpdater.Channel.STABLE);
        ShadowLooper.idleMainLooper();
        AlertDialog prompt = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        prompt.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        AlertDialog updater = (AlertDialog) ShadowAlertDialog.getLatestDialog();
        assertNotNull(updater);
        assertEquals("Update yt-dlp", String.valueOf(Shadows.shadowOf(updater).getTitle()));
    }
}
