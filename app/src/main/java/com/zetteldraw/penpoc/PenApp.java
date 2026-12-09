package com.zetteldraw.penpoc;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.StrictMode;
import android.util.Log;

import com.zetteldraw.penpoc.sync.SyncScheduler;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Onyx TouchHelper talks to e-ink via hidden platform APIs on Android 11+.
 * The Go 7 Color II is Android 13, so this exemption must run before SDK use.
 */
public final class PenApp extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        LaunchLog.start(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("");
            } catch (Throwable t) {
                // Onyx may soft-fail later; never kill cold start for bypass.
                LaunchLog.mark("hidden-api bypass failed: " + t);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (BuildConfig.DEBUG) {
            // Log only: a flash or crash would be worse than the stall on e-ink.
            StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .detectCustomSlowCalls()
                    .penaltyLog()
                    .build());
            StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectLeakedSqlLiteObjects()
                    .penaltyLog()
                    .build());
            MainThreadWatchdog.start();
        }
        // The Boox gives Elton no logcat: keep the stack that killed us for Settings → Launch log.
        Thread.UncaughtExceptionHandler crash = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            CrashStateReport.record(getFilesDir(), "process crash on " + thread.getName() + "\n" + Log.getStackTraceString(e));
            if (crash != null) {
                crash.uncaughtException(thread, e);
            }
        });
        SyncScheduler.install(this);
        LaunchLog.mark("app created");
    }
}
