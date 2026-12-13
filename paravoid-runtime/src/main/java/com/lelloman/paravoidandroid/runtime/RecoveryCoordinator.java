package com.lelloman.paravoidandroid.runtime;

import com.lelloman.paravoidandroid.contract.Protocol.*;
import com.lelloman.paravoidandroid.delivery.*;
import java.util.function.Consumer;

/** Recovery UI shares the updater process; it cannot create an independent transfer. */
final class RecoveryCoordinator {
    static final class State {
        final String message;
        final boolean busy, staging, ready;
        final ExpectedArchive offer;
        /** Previous versions are kept: the user may go back to one from the update screen. */
        final boolean versions;
        State(String message,boolean busy,boolean staging,boolean ready,ExpectedArchive offer) {
            this(message,busy,staging,ready,offer,false);
        }
        State(String message,boolean busy,boolean staging,boolean ready,ExpectedArchive offer,boolean versions) {
            this.message=message; this.busy=busy; this.staging=staging; this.ready=ready; this.offer=offer; this.versions=versions;
        }
    }
    private final android.content.Context context;
    private final UpdateControl controls;
    private final CrashRecords records;
    private Consumer<State> observer;
    private State state;
    private boolean started;
    RecoveryCoordinator(android.content.Context context,UpdateControl controls,CrashRecords records) {
        this.context=context; this.controls=controls; this.records=records;
        state=new State(tr("Ready to check for updates."),false,false,false,null);
        DeliveryController.Listener listener = snapshot -> {
            boolean staging=snapshot.activity==DeliveryController.Activity.STAGING;
            boolean busy=staging || snapshot.activity==DeliveryController.Activity.CHECKING || snapshot.activity==DeliveryController.Activity.DOWNLOADING;
            boolean ready=snapshot.lifecycle!=null && snapshot.lifecycle.pending!=null;
            // A refused relaunch is explained on the update screen that asked for it.
            String error=snapshot.errorCode!=null && snapshot.errorCode.startsWith("RELAUNCH_") ? null : snapshot.errorCode;
            String message=ready ? tr("Update ready. Restart to apply it.") : staging ? tr("Verifying and staging update…") :
                snapshot.activity==DeliveryController.Activity.DOWNLOADING ? tr("Downloading update: %1$s / %2$s bytes",snapshot.bytes,snapshot.totalBytes) :
                error!=null ? tr("Update unavailable (%1$s).",error) : snapshot.available!=null ? tr("Update available: %1$s",snapshot.available.payloadVersion) :
                busy ? tr("Checking for updates…") : tr("No compatible update is available.");
            state=new State(message,busy,staging,ready,ready ? null : snapshot.available,
                snapshot.lifecycle!=null && !snapshot.lifecycle.retained.isEmpty());
            if(observer!=null) observer.accept(state);
        };
        // Only a visible recovery screen keeps an on-demand update connection (see observe).
        if(controls instanceof RemoteUpdates) ((RemoteUpdates)controls).observe(listener); else controls.listen(listener);
    }
    private String tr(String english,Object... args) { return ShellText.tr(context,english,args); }
    void observe(Consumer<State> listener) {
        if(observer==null) hold(true);
        observer=listener; listener.accept(state);
    }
    void detach(Consumer<State> listener,boolean cancel) {
        if(observer==listener) { observer=null; hold(false); if(cancel) cancel(); }
    }
    private void hold(boolean held) { if(controls instanceof RemoteUpdates) ((RemoteUpdates)controls).hold(held); }
    void start() { if(!started) { started=true; if(!records.providerInterrupted()) controls.foreground(); } }
    void check(boolean explicit) { controls.checkNow(); }
    void update() { if(state.offer!=null) controls.updateNow(state.offer); }
    void cancel() { if(!state.staging) controls.cancelDownload(); }
}
