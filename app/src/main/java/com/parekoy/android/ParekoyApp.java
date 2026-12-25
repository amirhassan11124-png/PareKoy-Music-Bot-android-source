package com.parekoy.android;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;
import android.content.res.Configuration;

/** 1.1: starts the crash catcher before anything else runs (also when Android restarts the
 *  background service on its own, with no screen open). */
public class ParekoyApp extends Application {
    @Override protected void attachBaseContext(Context base) {
        // 1.9.3: never wrapped. Android casts the app's base context to its own ContextImpl when it
        // delivers a broadcast (the update installer's result after an in-app update), and 1.9.2's
        // wrapper made that crash on Android 15 ("Lang$LangContext cannot be cast to
        // android.app.ContextImpl"). The language now comes from getResources() below; screens and
        // the service still apply it in their own attachBaseContext.
        super.attachBaseContext(base);
    }

    private volatile Lang.LangResources langRes;

    /** 1.9.3: the app's own text (BotManager, notifications, the updater) in the owner's language. */
    @Override public Resources getResources() {
        Resources r = super.getResources();
        if (r == null || r instanceof Lang.LangResources) return r;
        Lang.LangResources l = langRes;
        // made again when Android's own resources change (font size, display size, rotation)
        if (l == null || l.base != r
                || !l.getConfiguration().equals(r.getConfiguration())
                || !l.getDisplayMetrics().equals(r.getDisplayMetrics())) {
            langRes = l = new Lang.LangResources(r);
        }
        return l;
    }

    @Override public void onCreate() {
        super.onCreate();
        BotManager.setAppContext(this);
        // 2.15: the app's real version (what the launcher and the update check see) is what the
        // About screen, the log and the TeamTalk client name show from now on.
        com.parekoy.bot.ParekoyBot.setAppVersion(MainActivity.appVersion(this));
        // 1.9.22: the screen-reader announcements were only wired up when Full Server View was
        // opened, so a server set to announce user activity stayed silent after a restart until
        // that screen was opened again. Installed once here, it works for the whole run.
        try { ServerViewActivity.installAnnouncer(this); } catch (Throwable ignored) { }
        Lang.prepare(this);   // 1.9.3: what Lang.wrap did for the app: the language folder and en.txt
        LowRam.init(this);    // 1.9.3: a low-RAM phone uses less memory (no setting)
        CrashLog.install(this);
        // 1.8: this run's process id and version, kept for a crash found on a later start, and
        // this run's log on disk; the last runs' logs are kept for a crash report
        SessionLog.start(this, CrashLog.noteRun(this));
        // 1.9.2: why and when the phone closed the app last time, and how long it had run
        ExitLog.start(this);
        // 1.4: yt-dlp, ffmpeg and TeamTalk get ready in the background from the moment the app opens
        try { BotManager.get(this); } catch (Throwable ignored) { }
    }

    /** 1.9.3: Android asks for memory back. Only a low-RAM phone acts on it (LowRam). */
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        LowRam.onTrim(level);
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        Lang.refresh();   // 1.9.1: the app no longer follows the phone's language; just re-checks the file
    }
}
