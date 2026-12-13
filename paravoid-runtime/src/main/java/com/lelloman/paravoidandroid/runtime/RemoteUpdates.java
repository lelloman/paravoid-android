package com.lelloman.paravoidandroid.runtime;

import android.content.*;
import android.os.*;
import com.lelloman.paravoidandroid.contract.Protocol.ExpectedArchive;
import com.lelloman.paravoidandroid.delivery.*;
import com.lelloman.paravoidandroid.updates.UpdateSchedule;
import java.util.*;

/**
 * A process-local facade for the shell's single update owner.
 *
 * <p>Resident mode (push enabled) binds on first use and keeps the connection until
 * {@link #suspend()} or binder death, reporting visibility for the push connection. On-demand mode
 * (push disabled) binds only while something needs the update process: a command and its replies,
 * a {@link #listen} or {@link #hold} from visible UI, or an operation the snapshot shows in
 * progress. The connection is released {@link #IDLE_MILLIS} after the last of them, so the update
 * process can end. Listeners added with {@link #observe} receive snapshots while connected but never
 * keep the connection.
 */
final class RemoteUpdates implements UpdateControl {
    /** How long an on-demand connection outlives its last command, reply or hold. */
    static final long IDLE_MILLIS = 15_000;
    private final Context context;
    private final boolean onDemand;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Set<DeliveryController.Listener> listeners=new LinkedHashSet<>();
    private final Set<DeliveryController.Listener> holding=new HashSet<>();
    private final ArrayDeque<Message> pending=new ArrayDeque<>();
    private final Runnable idle=this::releaseIfIdle;
    private DeliveryController.Snapshot snapshot;
    private Messenger service;
    private boolean bound, visible, suspended;
    private int holds;
    private long lastUse;
    private final Messenger inbox=new Messenger(new Handler(Looper.getMainLooper(),message -> {
        if(message.what==UpdateWire.SNAPSHOT) {
            snapshot=UpdateWire.snapshot(message.getData());
            for(DeliveryController.Listener listener:new ArrayList<>(listeners)) listener.changed(snapshot);
            used();
        }
        return true;
    }));
    RemoteUpdates(Context context) { this(context,false); }
    RemoteUpdates(Context context,boolean onDemand) {
        Context app=context.getApplicationContext(); this.context=app!=null ? app : context; this.onDemand=onDemand;
    }
    boolean onDemand() { return onDemand; }
    private final ServiceConnection connection=new ServiceConnection() {
        public void onServiceConnected(ComponentName name,IBinder binder) {
            if(suspended) return;
            service=new Messenger(binder); send(UpdateWire.WATCH,new Bundle()); if(!onDemand) visible(visible);
            while(!pending.isEmpty() && service!=null) deliver(pending.removeFirst());
        }
        public void onServiceDisconnected(ComponentName name) { service=null; }
        public void onBindingDied(ComponentName name) {
            service=null; if(bound) context.unbindService(this); bound=false;
            if(!onDemand || demanded()) connect();
        }
        public void onNullBinding(ComponentName name) { service=null; if(bound) context.unbindService(this); bound=false; }
    };
    private void connect() {
        if(!suspended && !bound) bound=context.bindService(new Intent(context,UpdateService.class),connection,Context.BIND_AUTO_CREATE);
    }
    private void send(int command,Bundle data) {
        main.post(()-> {
            if(suspended) return;
            Message message=Message.obtain(null,command); message.setData(data); message.replyTo=inbox;
            if(service==null) { if(pending.size()<64) pending.add(message); connect(); }
            else deliver(message);
            used();
        });
    }
    private void deliver(Message message) {
        try { service.send(message); } catch(RemoteException gone) { service=null; if(pending.size()<64) pending.addFirst(message); }
    }
    /** Main thread. Restarts the idle countdown of an on-demand connection. */
    private void used() {
        if(!onDemand) return;
        lastUse=SystemClock.elapsedRealtime();
        main.removeCallbacks(idle); main.postDelayed(idle,IDLE_MILLIS);
    }
    private boolean demanded() {
        return holds>0 || !pending.isEmpty() || snapshot!=null && busy(snapshot.activity);
    }
    private static boolean busy(DeliveryController.Activity activity) {
        return activity==DeliveryController.Activity.CHECKING || activity==DeliveryController.Activity.DOWNLOADING
            || activity==DeliveryController.Activity.STAGING;
    }
    /** Main thread. Releases an on-demand connection nothing has needed for {@link #IDLE_MILLIS}. */
    private void releaseIfIdle() {
        if(!onDemand || !bound) return;
        long quiet=SystemClock.elapsedRealtime()-lastUse;
        if(quiet<IDLE_MILLIS) { main.removeCallbacks(idle); main.postDelayed(idle,IDLE_MILLIS-quiet); return; }
        // Releasing a hold restarts the countdown.
        if(holds>0) return;
        if(demanded()) { used(); return; }
        if(service!=null) {
            Message message=Message.obtain(null,UpdateWire.UNWATCH); message.replyTo=inbox;
            try { service.send(message); } catch(RemoteException gone) { /* Its observers end with it. */ }
        }
        service=null; bound=false;
        context.unbindService(connection);
        android.util.Log.i("ParavoidAndroid","Update connection released while idle");
    }
    /**
     * A listener that holds an on-demand connection until {@link #unlisten}; for visible UI.
     * In resident mode the same as {@link #observe}.
     */
    public void listen(DeliveryController.Listener listener) {
        main.post(()-> {
            if(onDemand && holding.add(listener)) holds++;
            listeners.add(listener); if(snapshot!=null) listener.changed(snapshot); send(UpdateWire.WATCH,new Bundle());
        });
    }
    /** A listener that receives snapshots whenever connected, without keeping a connection. */
    void observe(DeliveryController.Listener listener) {
        main.post(()-> {
            listeners.add(listener); if(snapshot!=null) listener.changed(snapshot);
            if(!onDemand) send(UpdateWire.WATCH,new Bundle());
        });
    }
    public void unlisten(DeliveryController.Listener listener) {
        main.post(()-> {
            listeners.remove(listener);
            if(holding.remove(listener)) { holds--; used(); }
        });
    }
    /**
     * Keeps an on-demand connection, and live snapshots, while {@code held}; every true needs a
     * later false. For visible UI showing update state. No effect in resident mode.
     */
    void hold(boolean held) {
        main.post(()-> {
            if(!onDemand) return;
            if(held) { holds++; send(UpdateWire.WATCH,new Bundle()); }
            else if(holds>0) { holds--; used(); }
        });
    }
    /** Called on the main thread before the recovery coordinator stops other processes. */
    void suspend() {
        suspended=true; pending.clear(); service=null; main.removeCallbacks(idle);
        if(bound) { context.unbindService(connection); bound=false; }
    }
    void resume() {
        if(!suspended) return;
        suspended=false;
        if(!onDemand || holds>0) send(UpdateWire.WATCH,new Bundle());
    }
    public void refreshSnapshot() { send(UpdateWire.REFRESH,new Bundle()); }
    public void foreground() { refreshSnapshot(); }
    public void checkNow() { send(UpdateWire.CHECK,new Bundle()); }
    public void updateNow() { send(UpdateWire.UPDATE,new Bundle()); }
    public void updateNow(ExpectedArchive offer) { Bundle b=new Bundle(); b.putBundle("offer",UpdateWire.offer(offer)); send(UpdateWire.UPDATE,b); }
    public void dismiss(ExpectedArchive offer) { Bundle b=new Bundle(); b.putBundle("offer",UpdateWire.offer(offer)); send(UpdateWire.DISMISS,b); }
    /** Visibility only drives the push connection; on-demand connections never report it. */
    void visible(boolean visible) {
        this.visible=visible;
        if(onDemand) return;
        Bundle b=new Bundle(); b.putBoolean("visible",visible); send(UpdateWire.VISIBLE,b);
    }
    public void retry() { send(UpdateWire.RETRY,new Bundle()); }
    public void cancelDownload() { send(UpdateWire.CANCEL,new Bundle()); }
    public void preferences(DeliveryPreferences value) {
        Bundle b=new Bundle(); b.putBoolean("checks",value.automaticChecks); b.putBoolean("downloads",value.automaticDownloads); b.putBoolean("unmetered",value.unmeteredOnly);
        b.putBoolean("preferencesOnly",true); send(UpdateWire.SCHEDULE,b);
    }
    public void schedule(UpdateSchedule value) { send(UpdateWire.SCHEDULE,UpdateWire.schedule(value)); }
    public void retainedPrevious(int count) { Bundle b=new Bundle(); b.putInt("count",count); send(UpdateWire.RETAIN,b); }
    public void retryQuarantinedAfterConfirmation(ExpectedArchive offer) { Bundle b=new Bundle(); b.putBundle("offer",UpdateWire.offer(offer)); send(UpdateWire.QUARANTINE,b); }
    public void relaunchRetainedAfterConfirmation(ExpectedArchive release) { Bundle b=new Bundle(); b.putBundle("offer",UpdateWire.offer(release)); send(UpdateWire.RELAUNCH,b); }
    public void clearRollbackHold() { send(UpdateWire.CLEAR_HOLD,new Bundle()); }
}
