package com.lelloman.paravoidandroid.runtime;

import android.app.*;
import android.content.Context;
import android.net.ConnectivityManager;
import android.os.*;
import android.view.View;
import android.view.ViewTreeObserver;
import com.lelloman.paravoidandroid.contract.*;
import com.lelloman.paravoidandroid.contract.Protocol.*;
import com.lelloman.paravoidandroid.delivery.*;
import com.lelloman.paravoidandroid.runtime.lifecycle.RuntimeLifecycle;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.Executors;
import java.util.zip.*;

/** Complete-profile Android bootstrap. The recovery process never acquires a payload lease. */
final class CompleteRuntime {
    static final String RECOVERY_SUFFIX = ":paravoid_recovery";
    private final Application app;
    private final AndroidLifecycleEnvironment environment;
    final ShellPolicy policy;
    final RuntimeLifecycle lifecycle;
    final boolean shellOnly;
    private final boolean mainProcess;
    private final UpdateControl controller;
    private GenerationLease lease;
    private boolean uiHealthy;
    private boolean applicationReady;
    private int visibleActivities;
    private Activity resumedActivity;
    private ExpectedArchive promptedOffer;
    private ExpectedArchive handledRestart;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RestartHold restartHold = new RestartHold();
    private final Runnable recheckRestart = () -> offer();
    private DeliveryController.Snapshot latest;
    /** Selection state the restart decision uses: from update snapshots or, on demand, read locally. */
    private LifecycleSnapshot selection;
    /**
     * Push disabled: the update process runs only on demand (see {@link RemoteUpdates} and
     * {@link UpdateProcessIdle}). The main process learns about a staged update from the selection
     * journal instead of a resident update connection.
     */
    private final boolean onDemand;
    private FileObserver journal;
    private java.util.concurrent.ExecutorService selectionReader;
    private boolean readingSelection, rereadSelection, foregroundRequested;
    /** Delay of the one update-process query an on-demand main process makes, after its first resume. */
    static final long FIRST_FOREGROUND_DELAY_MILLIS = 30_000;

    void suspendUpdates() { ((RemoteUpdates)controller).suspend(); }
    void resumeUpdates() { ((RemoteUpdates)controller).resume(); }

    CompleteRuntime(Application app) throws Exception {
        this.app = app;
        environment = new AndroidLifecycleEnvironment(app);
        ApkInstalledStateSource source = new ApkInstalledStateSource(environment, new SignedMetadataVerifier());
        policy = source.read().policy;
        if (!policy.applicationId.equals(app.getPackageName())) throw new IOException("Installed policy identity mismatch");
        shellOnly = Application.getProcessName().equals(app.getPackageName() + RECOVERY_SUFFIX);
        mainProcess = environment.mainProcess();
        RequestScope scope = environment.scope(policy);
        lifecycle = new RuntimeLifecycle(new File(app.getNoBackupFilesDir(), "paravoid-v1"), policy, scope,
            new CompleteVpkVerifier(), environment, mainProcess, source, new AndroidStartupExits(app));
        lifecycle.openOrInitialize();
        try { LegacyDeliveryCleanup.reclaim(app.getNoBackupFilesDir(), app.getPackageName()); }
        catch (IOException ignored) { /* Old partials are disposable; retry cleanup on next start. */ }
        onDemand = policy.updatesEnabled && !Boolean.parseBoolean(policy.updates.get("pushEnabled"));
        RemoteUpdates remote = new RemoteUpdates(app, onDemand);
        controller = remote;
        if(mainProcess && !shellOnly) {
            if(policy.updatesEnabled) ParavoidUpdates.listenBusy(busy-> { if(!busy) main.post(recheckRestart); });
            StoreBusyReports.install(app);
        }
        if(policy.updatesEnabled && (mainProcess || shellOnly)) remote.observe(snapshot-> {
            latest=snapshot;
            if(snapshot.lifecycle!=null) selection=snapshot.lifecycle;
            offer();
        });
        if (policy.updatesEnabled && (mainProcess || shellOnly)) ParavoidUpdates.install(remote);
        if (shellOnly) {
            ShellUpdatesActivity.installController(controller);
            if (CrashRecovery.instance != null) {
                CrashRecovery.instance.coordinator = new RecoveryCoordinator(app, controller, CrashRecovery.instance.records);
            }
            ShellUpdatesActivity.installRestartAction(result -> ShellRestart.restart(app, result));
            ShellUpdatesActivity.installAutoRestartDefault("automatic".equals(policy.updates.get("restartBehavior")));
        }
        if (mainProcess || shellOnly) ShellControlShortcut.install(app);
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            public void onActivityCreated(Activity activity, Bundle state) { if(onDemandMain() && journal==null) watchSelection(); }
            public void onActivityStarted(Activity activity) { if(policy.updatesEnabled && (mainProcess || shellOnly)) if(++visibleActivities==1) ((RemoteUpdates)controller).visible(true); }
            public void onActivityResumed(Activity activity) {
                resumedActivity=activity;
                if(policy.updatesEnabled && (mainProcess || shellOnly) && !ShellRestart.inProgress()) PushForegroundService.startConfigured(activity);
                if(!ShellRestart.inProgress()) resumeUpdates();
                if (onDemandMain()) {
                    // No update-process start per resume (a launcher resumes often): read the journal
                    // here, and ask the update process once, off the cold-start path, so that it
                    // reconciles its jobs (a fresh install gets no boot or package broadcast).
                    readSelection();
                    if (!foregroundRequested) { foregroundRequested = true; main.postDelayed(controller::foreground, FIRST_FOREGROUND_DELAY_MILLIS); }
                } else {
                    if (policy.updatesEnabled && (mainProcess || shellOnly)) controller.foreground();
                    if (mainProcess && !shellOnly) controller.refreshSnapshot();
                }
                if (!mainProcess || shellOnly || lease == null || uiHealthy || activity instanceof LauncherActivity) return;
                View view = activity.getWindow().getDecorView();
                ViewTreeObserver.OnDrawListener listener = new ViewTreeObserver.OnDrawListener() {
                    boolean posted;
                    public void onDraw() {
                        if (posted) return; posted = true;
                        view.post(() -> {
                            if (view.getViewTreeObserver().isAlive()) view.getViewTreeObserver().removeOnDrawListener(this);
                            if (activity.isFinishing() || activity.isDestroyed() || uiHealthy) return;
                            try {
                                lease.firstFrameRendered(); uiHealthy = true;
                                if (CrashRecovery.instance != null) CrashRecovery.instance.healthy();
                            }
                            catch (ContractException error) { safeLog(error.code); }
                        });
                    }
                };
                view.getViewTreeObserver().addOnDrawListener(listener);
                view.invalidate();
            }
            public void onActivityPaused(Activity activity) { if(resumedActivity==activity) resumedActivity=null; }
            public void onActivityStopped(Activity activity) { if(policy.updatesEnabled && (mainProcess || shellOnly)) if(--visibleActivities==0) ((RemoteUpdates)controller).visible(false); }
            public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            public void onActivityDestroyed(Activity activity) {}
        });
    }
    private boolean onDemandMain() { return onDemand && mainProcess && !shellOnly; }
    /**
     * Watches the store for selection journal replacements (atomic renames), such as the update
     * process publishing a staged generation. inotify needs no IPC and no exported component.
     */
    private void watchSelection() {
        File store = new File(app.getNoBackupFilesDir(), "paravoid-v1");
        journal = new FileObserver(store, FileObserver.MOVED_TO) {
            @Override public void onEvent(int event, String path) {
                if ("selection".equals(path)) main.post(CompleteRuntime.this::readSelection);
            }
        };
        journal.startWatching();
    }
    /** Main thread. Reads the selection state off the main thread, then offers a restart if due. */
    private void readSelection() {
        // Nothing to offer without a resumed Activity; the next resume reads it again.
        if (resumedActivity == null) return;
        if (readingSelection) { rereadSelection = true; return; }
        readingSelection = true;
        if (selectionReader == null) selectionReader = Executors.newSingleThreadExecutor(work -> {
            Thread thread = new Thread(work, "paravoid-selection"); thread.setDaemon(true); return thread;
        });
        selectionReader.execute(() -> {
            LifecycleSnapshot state = null;
            try { state = lifecycle.snapshot(); }
            catch (ContractException unavailable) { safeLog(unavailable.code); }
            LifecycleSnapshot read = state;
            main.post(() -> {
                readingSelection = false;
                if (read != null) { selection = read; offer(); }
                if (rereadSelection) { rereadSelection = false; readSelection(); }
            });
        });
    }
    /** Shows what the latest state calls for: a restart, or a prompt to download. Main thread. */
    private void offer() {
        if(offerRestart()) return;
        DeliveryController.Snapshot snapshot=latest;
        if(snapshot==null) return;
        // A busy app is not interrupted by a question either; the notification stays available.
        if(resumedActivity!=null && snapshot.promptRequired && !snapshot.available.equals(promptedOffer)
                && !ParavoidUpdates.get().isBusy()) {
            promptedOffer=snapshot.available;
            resumedActivity.startActivity(new android.content.Intent(resumedActivity,UpdatePromptActivity.class)
                .putExtra("offer",UpdateWire.offer(snapshot.available)));
        }
    }

    /** Starts a policy-driven restart or restart prompt, unless the app is busy. Main thread. */
    private boolean offerRestart() {
        LifecycleSnapshot state=selection;
        if(!mainProcess || shellOnly || resumedActivity==null || resumedActivity instanceof LauncherActivity
            || state==null) return false;
        ExpectedArchive pending=state.pending;
        String configured=policy.updates.getOrDefault("restartBehavior","manual");
        String behavior=RestartPolicy.effectiveBehavior(configured,
            AutoRestartPreference.read(app,configured.equals("automatic")));
        String previous=app.getSharedPreferences(RestartActivity.PREFERENCES,0).getString("handled","");
        if(!RestartPolicy.shouldOffer(behavior,pending,handledRestart,previous)) return false;
        boolean busy=ParavoidUpdates.get().isBusy();
        long remaining=restartHold.remaining(pending,busy,SystemClock.elapsedRealtime());
        main.removeCallbacks(recheckRestart);
        if(remaining>0) {
            // Checked again when the app reports idle, when an Activity resumes, and when the wait runs out.
            main.postDelayed(recheckRestart,remaining);
            android.util.Log.i("ParavoidAndroid","Restart held: the app is busy");
            return false;
        }
        if(busy) android.util.Log.w("ParavoidAndroid","Restart no longer held: the app was busy for too long");
        handledRestart=pending;
        resumedActivity.startActivity(new android.content.Intent(resumedActivity,RestartActivity.class)
            .putExtra("offer",UpdateWire.offer(pending)).putExtra("confirmation",behavior.equals("prompt"))
            .putExtra("policy",true));
        return true;
    }

    ClassLoader load(ClassLoader parent) throws Exception {
        if (shellOnly) throw new IllegalStateException("Recovery process cannot load payload code");
        LifecycleSnapshot state = lifecycle.snapshot();
        if (CrashRecovery.instance != null) {
            // A user-confirmed relaunch of another retained version (for example back to the newer
            // one after the relaunched version crashed) starts that version: a crash recorded for
            // the current one must not hold it in recovery.
            CrashRecovery.instance.identity(policy.shellContractId, state.relaunchPending ? state.pending : state.active);
            if (CrashRecovery.instance.blocked()) throw new CrashRecovery.Required();
        }
        if (policy.bootstrap == Bootstrap.EMBEDDED && state.active == null && state.pending == null) {
            // The update process may be staging right now (it starts on MY_PACKAGE_REPLACED and on
            // boot). Let it finish, and stage the embedded payload only if nothing usable appeared.
            lifecycle.awaitIdleWriters(STARTUP_WRITER_WAIT_MILLIS);
            LifecycleSnapshot settled = lifecycle.snapshot();
            if (settled.active == null && settled.pending == null) stageEmbeddedOrExplain(false, null);
        }
        long checking = SystemClock.elapsedRealtime();
        try { lease = lifecycle.acquireForProcess(); }
        catch (ContractException error) {
            // A repair APK can carry a higher release under the same contract too.
            // Admission still enforces lineage floors and immutable identities;
            // staging an intact quarantined release never clears its quarantine.
            if (!embeddedRepairable(error)) throw error;
            // After a contract-changing APK update, the update process can hold the space while it
            // stages a compatible release. Wait for it and retry before staging our own copy.
            GenerationLease settled = null;
            if (lifecycle.awaitIdleWriters(STARTUP_WRITER_WAIT_MILLIS)) {
                try { settled = lifecycle.acquireForProcess(); }
                catch (ContractException again) { if (!embeddedRepairable(again)) throw again; }
            }
            if (settled == null) settled = embeddedRepair();
            lease = settled;
        }
        android.util.Log.i("ParavoidAndroid", "Payload " + lease.release().identity.payloadVersion + " checked in "
            + (SystemClock.elapsedRealtime() - checking) + " ms by "
            + (RuntimeLifecycle.checkedByStamp(lease) ? "verification stamp" : "complete verification"));
        installStartupObserver();
        if (CrashRecovery.instance != null) {
            CrashRecovery.instance.identity(policy.shellContractId, lease.release().identity);
            CrashRecovery.instance.install();
        }
        return CompleteGenerationLoader.load(app, lease, parent);
    }
    /**
     * Bounded wait for another update writer during startup. It runs on the main thread before any
     * window exists, so it must stay far below Android's ANR limits (about 5 seconds for input, 10 for
     * a missing focused window). Long writers are kept away instead: update downloads and staging
     * wait until this process has bootstrapped the installed contract (see RuntimeLifecycle).
     */
    static final long STARTUP_WRITER_WAIT_MILLIS = 2_000;
    private boolean embeddedRepairable(ContractException error) {
        return policy.bootstrap == Bootstrap.EMBEDDED &&
            (error.code == ContractException.Code.INCOMPATIBLE ||
             error.code == ContractException.Code.UNAVAILABLE ||
             error.code == ContractException.Code.INTEGRITY);
    }
    /**
     * Stages the embedded payload and loads it. With the selected generation quarantined and nothing
     * newer pending, the embedded payload helps only as a forward repair (a higher version, e.g. from a
     * repair APK) or a byte repair of the same release. Every other candidate, the retained last
     * healthy generation included, is older than the selected one and so below the replay floor: it
     * must never run. Any failure then reports the quarantine's own reason, which becomes the
     * recovery record (never the resulting REPLAY).
     */
    private GenerationLease embeddedRepair() throws Exception {
        LifecycleSnapshot state = lifecycle.snapshot();
        boolean paused = state.availability == Availability.RECOVERY && state.pending == null;
        String report = paused ? lifecycle.quarantineReport() : null;
        try { stageEmbeddedOrExplain(paused, report); return lifecycle.acquireForProcess(); }
        catch (ContractException | IOException failure) {
            if (!paused || failure instanceof PayloadUnavailable) throw failure;
            throw unavailable(report, failure);
        }
    }
    /**
     * Stages the embedded payload. If it is below the payload floor (REPLAY: a newer release was
     * admitted or observed before, for example by an update check that ran before this shell's first
     * launch, or under a previous shell contract), no runnable payload exists until a release for this
     * contract is downloaded: fail with that explanation instead of the bare replay refusal. The
     * lifecycle then lets update checks and downloads run before bootstrap.
     */
    private void stageEmbeddedOrExplain(boolean paused, String report) throws Exception {
        try { stageEmbedded(); }
        catch (ContractException | IOException failure) {
            boolean superseded = failure instanceof ContractException
                && ((ContractException) failure).code == ContractException.Code.REPLAY;
            if (!paused && !superseded) throw failure;
            throw unavailable(report, failure);
        }
    }
    private PayloadUnavailable unavailable(String report, Exception refused) {
        ContractException.Code code = refused instanceof ContractException ? ((ContractException) refused).code : null;
        PayloadUnavailable failure = new PayloadUnavailable(report, code, lifecycle.embeddedSupersededReport());
        android.util.Log.w("ParavoidAndroid", failure.getMessage());
        return failure;
    }
    /** No runnable payload: nothing admissible is selected or pending, and the embedded payload cannot start. */
    static final class PayloadUnavailable extends IOException {
        PayloadUnavailable(String quarantine, ContractException.Code embedded, String superseded) {
            super(message(quarantine, embedded, superseded));
        }
        /**
         * {@code quarantine}: why the selected payload is paused (null when none is paused);
         * {@code embedded}: why the embedded payload was not used; {@code superseded}: the
         * lifecycle's explanation of a floor refusal, if recorded.
         */
        static String message(String quarantine, ContractException.Code embedded, String superseded) {
            String older = superseded != null ? superseded
                : "The app's built-in payload is older than one this device already accepted, so it cannot run.";
            if (quarantine == null && embedded == ContractException.Code.REPLAY)
                return older + " Check for updates and install the current version.";
            String reason = quarantine != null ? quarantine : "The selected payload is paused.";
            String replacement = embedded == ContractException.Code.REPLAY ? older
                : embedded == ContractException.Code.UNAVAILABLE ? "The app's built-in payload does not replace it."
                : "The app's built-in payload cannot replace it (" + (embedded == null ? "IO" : embedded.name()) + ").";
            return reason + " " + replacement + " Retry the app or install an update.";
        }
    }
    private void stageEmbedded() throws Exception {
        try (ZipFile apk = new ZipFile(environment.currentBaseApk())) {
            ZipEntry entry = apk.getEntry("assets/paravoid/payload.vpk");
            if (entry == null || entry.getSize() < 1 || entry.getSize() > Protocol.MAX_ARCHIVE_BYTES)
                throw new IOException("Embedded VPK missing or too large");
            try (RuntimeLifecycle.EmbeddedReservation reservation = lifecycle.reserveEmbedded(entry.getSize(), STARTUP_WRITER_WAIT_MILLIS)) {
                try (InputStream in = apk.getInputStream(entry); OutputStream out = new FileOutputStream(reservation.sourceFile())) {
                    byte[] buffer = new byte[8192]; int n; long total = 0;
                    while ((n = in.read(buffer)) != -1) {
                        total += n; if (total > entry.getSize()) throw new IOException("Embedded VPK size mismatch");
                        out.write(buffer, 0, n);
                    }
                    if (total != entry.getSize()) throw new IOException("Truncated embedded VPK");
                }
                reservation.stage();
            }
        }
    }
    void applicationCreated() throws ContractException {
        if (lease != null) lease.applicationCreated();
        applicationReady = true;
        installStartupObserver(); // Preserve/wrap a handler installed by user Application.onCreate.
    }
    private void installStartupObserver() {
        Thread mainThread = Looper.getMainLooper().getThread();
        if (Thread.currentThread() != mainThread) throw new IllegalStateException("Payload bootstrap must run on the main thread");
        if (!(mainThread.getUncaughtExceptionHandler() instanceof StartupFailureObserver))
            mainThread.setUncaughtExceptionHandler(new StartupFailureObserver(mainThread,
                mainThread.getUncaughtExceptionHandler(), this::startupObservationEligible, failure -> failed()));
    }
    private boolean startupObservationEligible() {
        if (shellOnly || lease == null || uiHealthy) return false;
        if (!applicationReady || mainProcess) return true;
        // A background process has no first-frame milestone. Observe component
        // creation only while the selected generation is still on its initial trial.
        try { return lifecycle.snapshot().availability == Availability.TRIAL; }
        catch (ContractException unavailable) { return false; }
    }
    void failed() {
        if (lease != null) try { lease.startupFailed(ContractException.Code.UNAVAILABLE); }
        catch (ContractException error) { safeLog(error.code); }
    }
    private static void safeLog(ContractException.Code code) { android.util.Log.e("ParavoidAndroid", "Lifecycle: " + code.name()); }
}
