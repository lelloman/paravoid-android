package com.lelloman.paravoidandroid.runtime;

import android.os.Handler;
import android.os.Looper;

/**
 * Ends the {@code :paravoid_updates} process once nothing uses it, when push is disabled.
 *
 * <p>Without push no connection needs to outlive a command, so the process is started on demand:
 * by a bound client ({@link UpdateService}, which the app binds only while it needs it), a running
 * {@link UpdateJobService} job, a {@link UpdateTriggerService} hint or an {@link UpdateReceiver}
 * broadcast. Each holds the process from start to finish. {@link #IDLE_MILLIS} after the last of
 * them ends, and once the update engine has no queued command and no check, download or staging
 * in progress, the process exits; the next component start creates it again. Persisted jobs keep
 * periodic checks and retries scheduled. With push enabled the process is left alone, as before:
 * it may hold the push connection.
 *
 * <p>The delay stays short: once nothing uses it the process is cached, and Android 13+ freezes
 * cached processes after about ten seconds, after which this timer would not run until the next
 * component start thawed it.
 */
final class UpdateProcessIdle {
    static final long IDLE_MILLIS = 5_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable CHECK = UpdateProcessIdle::check;
    private static int users;
    private UpdateProcessIdle() {}

    static synchronized void acquire() { users++; MAIN.removeCallbacks(CHECK); }
    static synchronized void release() {
        if (users > 0) users--;
        if (users == 0) { MAIN.removeCallbacks(CHECK); MAIN.postDelayed(CHECK, IDLE_MILLIS); }
    }
    private static synchronized boolean unused() { return users == 0; }

    private static void check() {
        if (!unused()) return;
        UpdateRuntime.whenIdle(idle -> {
            if (!unused()) return;
            if (!idle) { synchronized (UpdateProcessIdle.class) { MAIN.removeCallbacks(CHECK); MAIN.postDelayed(CHECK, IDLE_MILLIS); } return; }
            // Known once the engine has started; an engine that failed to start keeps the old behaviour.
            if (!UpdateRuntime.onDemand()) return;
            // Main thread: no component can start in this process before the exit.
            android.util.Log.i("ParavoidAndroid", "Update process idle; exiting");
            System.exit(0);
        });
    }
}
