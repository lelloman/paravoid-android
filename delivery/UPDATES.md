# Shell updates and push

Complete shells own discovery, verified download/staging, retries, persisted preferences,
and Android JobScheduler work in the private `:paravoid_updates` process. The payload
application is not started to perform background work. Activation remains a cold-start
operation. Restart behavior defaults to manual and can be configured independently of installation.

## Downstream configuration

```groovy
paravoid {
    packaging = 'complete'
    updates {
        enabled = true
        baseUrl = 'https://updates.example/updates/'
        channel = 'stable'
        restartBehavior = 'manual' // manual, prompt, or automatic
        authentication = 'public' // or apkKey, with an installed signed grant
        trustPolicyFile = layout.projectDirectory.file('trust-policy.json')
        schedule {
            intervalSeconds = 21600
            flexSeconds = 3600
            checks = true
            downloads = true
            checkUnmetered = false
            downloadUnmetered = true
            charging = false
            batteryNotLow = false
            deviceIdle = false
        }
        push {
            enabled = true // defaults to false
            webSocketUrl = 'wss://updates.example/updates/v1/events'
            behavior = 'prompt' // default when push enabled; alternative: automatic
        }
    }
}
```

By default the WebSocket stays connected while an app Activity is visible, reconnects
with capped backoff, and closes when the app leaves the foreground. Opt-in background
connections use the foreground service described below. Background notification delivery
can also use a downstream adapter. Android controls
when scheduled jobs run; intervals and push hints are not exact execution deadlines.

## Update process lifetime

The `push.enabled` setting also decides how long `:paravoid_updates` lives.

With push enabled, the app connects to the update process when it first needs it and
stays connected until the app process ends: the connection carries the visibility that
opens and closes the WebSocket, and update state streams to the app. The update process
therefore lives as long as the app.

With push disabled (the default), the update process runs only on demand, which matters
for an app that never leaves the foreground, such as a TV launcher:

- The app connects for a command (`checkNow()`, `updateNow()`, the update controls) and
  for its replies, and releases the connection 15 seconds after the last command or reply,
  unless a check, download or staging is still in progress. An open
  `ParavoidUpdates.observe` subscription, the shell's update controls and the crash
  recovery screen keep the connection, and live state, while they are open.
- Periodic checks and retries are persisted JobScheduler jobs, and distributor hints go
  through `UpdateTriggerService`; both start the update process when they run.
- The update process exits 5 seconds after its last bound client, job, trigger or
  broadcast has finished, once its engine has no queued command and nothing in progress
  (soon enough to run before Android 13+ freezes the then cached process).
- The app process learns that an update was staged from the selection journal: it watches
  the journal file (inotify, no IPC or exported component) and reads it again whenever an
  Activity resumes, then applies `restartBehavior` as before. A restart held while the app
  is busy is unchanged.
- The app process asks the update process for state once, 30 seconds after its first
  Activity resumes, so that a freshly installed shell schedules its jobs without a reboot
  or package update. `ParavoidUpdates.current()` can otherwise be stale or `UNAVAILABLE`
  until something connects; subscribe with `observe` for live state.

No configuration is needed: a shell built with push disabled gets this behavior.

## Background connection for development

For a phone receiving pushed development builds, enable a shell-owned foreground service:

```groovy
updates {
    // ... enabled, baseUrl and trust configuration ...
    restartBehavior = 'automatic'
    schedule {
        checks = true
        downloads = true
        downloadUnmetered = false // allow development updates over mobile data too
    }
    push {
        enabled = true
        webSocketUrl = 'wss://updates.example/updates/v1/events'
        backgroundConnection = true // default false; requires a WebSocket URL
        behavior = 'automatic'
    }
}
```

`backgroundConnection = true` makes the feature available in the shell. The **App
updates** screen includes **Keep update connection in background**, which defaults to
**off** even in a shell configured with this capability. Turning it on starts the
service in `:paravoid_updates`; later app launches resume it while the preference is on.
The same authenticated
WebSocket remains connected when Activities stop, with reconnect backoff and normal
signed discovery/download verification. No payload Application is loaded in this process.
The ongoing **App update connection active** notification opens the app and includes
**Stop background connection**. Turning the screen toggle off or using the notification
Stop action disables the same persisted preference across app launches and payload updates.
Turn the screen toggle on to resume, or use `ParavoidPush.startBackground(activity)`
from a visible Activity.
`ParavoidPush.stopBackground(context)` provides the same pause control to app-owned UI.
The start method returns whether a service start was requested, not connection success.
Ordinary visible-app push and scheduled polling remain available while background push
is paused. The app owns notification permission requests.

Background updates can download and stage; automatic restart still waits for a resumed
app Activity. Keep the app visible to get the full push/download/restart development loop.
Push checks retain their one-minute rate limit and network/user preferences still apply.
The server/store must send the event hints documented below after publishing.

The generated service declares Android's `specialUse` foreground service type and its
subtype explanation. A continuous event subscription has no finite data-sync task;
`dataSync` services on Android 15 with target SDK 35+ have a six-hour daily timeout.
Google Play reviews `specialUse` declarations; downstream distributors must evaluate
this use case before enabling it in production. See
[Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types).
This is opt-in configuration, so enable it only in your development shell configuration
if production does not need it. Android/user termination, force-stop and device power
management can still interrupt connections. The service does not acquire a wake lock,
start at boot, or automatically respawn after process death; reopening the app starts it
again unless paused. This also lets coordinated app restart stop the update owner safely.

Push and polling share the same scheduler and verification path. Automatic work respects
check/download preferences, network constraints and custom policy. Push hints coalesce
and duplicate event IDs are persisted (latest 128); push checks are limited to one per
minute. A hint never authorizes an archive or supplies an executable URL.

`prompt` applies to automatically discovered offers, including scheduled checks. The
shell asks before download, through a foreground dialog or a notification. The app owns
requesting Android notification permission; an unavailable permission leaves the offer
available through foreground UI and `ParavoidUpdates`. “Not now” suppresses the same
release until a different offer is discovered. `automatic` stages without prompting.
Explicit `updateNow` is an app/user command and may override automatic preferences.

## Restart policy

`updates.restartBehavior` is independent of `push.behavior` and also applies to polling
and explicit downloads:

- `manual` (default): stage the update and let the app/user choose when to restart.
- `prompt`: once an update is staged and an app Activity is visible, show the shell's
  restart confirmation. “Not now” suppresses that offer's automatic prompt.
- `automatic`: once staged and an app Activity is visible, restart without confirmation.
  This stops ongoing app work and can discard unsaved changes.

The shell's **App updates** controls include an **Auto restart app** toggle. It defaults
to on when `restartBehavior` is `automatic` and off otherwise. Turning it on selects
automatic restart for this installation; turning it off restores `manual` or `prompt`
behavior, except that an installed `automatic` default becomes `manual`. The choice is
stored in shell-owned app data and survives app restarts and payload updates.

Background completion waits for a visible app Activity; the shell does not attempt a
background Activity launch. A normal cold start can activate the pending update directly.
Policy-driven prompts/attempts are remembered per archive to avoid repeated prompts or
restart loops if activation fails. Explicit restart remains available to retry.

### Restart screen

The confirmation, the "restarting" progress and a restart failure are one full-screen
shell page: the app icon, a title, a message, and the action buttons, following the
system light/dark mode. It runs in the payload-free recovery process, so it uses only
framework widgets and resources pinned in the shell through its manifest theme. The
plugin generates that theme, `Theme.Paravoid.Restart`, and its strings for complete
shells with updates enabled only.

To restyle it, define a theme inheriting `Base.Theme.Paravoid.Restart` in the app's own
resources (`src/main/res` works: setting `restartTheme` generates the base theme for every variant,
whatever the packaging)
and select it:

```xml
<style name="Theme.App.Restart" parent="Base.Theme.Paravoid.Restart">
    <item name="android:colorBackground">@color/brand_surface</item>
    <item name="android:colorAccent">@color/brand_primary</item>
    <item name="paravoidRestartIcon">@drawable/brand_logo</item>
    <item name="paravoidRestartConfirmTitle">@string/restart_title</item>
</style>
```

```groovy
paravoid { updates { restartTheme = '@style/Theme.App.Restart' } }
```

Text attributes are `paravoidRestartConfirmTitle`, `…ConfirmMessage`, `…ConfirmButton`,
`…DismissButton`, `…ProgressTitle`, `…ProgressMessage`, `…FailedTitle`,
`…FailedMessage` and `…CloseButton`; `%1$s` is replaced with the app label. The generated
strings are in English and Italian; point the attributes at your own string resources to
change or translate them further. Add a `values-night` variant of your
theme for dark-mode colors. Every resource the theme references becomes pinned, so
changing it requires a new shell.

`restartTheme` may also name the app's existing theme. Missing `paravoidRestart*`
attributes then fall back to built-in texts (English, or Italian on Italian devices) and
the launcher icon. Prefer a
small dedicated theme: the whole referenced theme, including its AppCompat or Material
parents, is pinned, so later edits to it or upgrades of those libraries need a new shell.

### Holding restarts while the app is busy

A `prompt` or `automatic` restart stops whatever the app is doing. An app can hold
both while a restart would interrupt something, such as a film playing:

```java
ParavoidUpdates.get().setBusy(true);  // playback started
ParavoidUpdates.get().setBusy(false); // playback paused or ended
```

While the app is busy, a staged update waits, and the shell neither restarts nor shows
its restart confirmation. With `prompt`, it also does not show the dialog asking to
download a newly found release; the notification still appears, and the dialog shows
the next time the app is idle with an Activity visible. Reporting idle lets a held restart go ahead at once, if an app
Activity is still visible; otherwise it happens the next time one is. A held restart
goes ahead anyway after 24 hours of being held, so a forgotten paused player cannot keep
an update from activating forever.

The state lives in the main app process. It starts as idle, and resets when that process
dies; a later cold start activates the update anyway. Report it from the main app
process only. Explicit `ParavoidUpdates.get().restart(...)` calls and the shell's
restart controls are never held: the person asked for them. `manual` has nothing to
hold. An app that never calls `setBusy` restarts as before.

Replacing the shell APK stops the app too. A store that installs shell updates can hold
them while the app is busy if it implements the update-consent provider
(`content://<store package>.update-consent`, as LelloStore does). List it in the build:

```groovy
paravoid {
    packaging = 'complete'
    busyReportStores = ['com.lelloman.store']
}
```

Each change of `setBusy` is then also reported to those stores, off the main thread,
with a token that lets the store forget the report when the app process dies. A store
that is not installed, or does not take reports, is skipped. The build adds the
`<queries>` entry Android needs for the shell to reach the store.

For entirely app-owned behavior, use `manual`, observe pending updates, and call:

```java
ParavoidUpdates.get().restart(activity);       // app owns confirmation/timing
ParavoidUpdates.get().restart(activity, true); // shell asks for confirmation
```

The return value means the restart screen was opened, not that restart completed. The
shell coordinator runs separately from payload processes, stops them, and relaunches the
app. If it cannot establish safe process ownership or stop them, it reports failure.

## Previous versions

The shell keeps zero to three previous versions ("Number of previous versions to keep" in
the advanced details, one by default). The update screen lists them under **Previous
versions** with payload version, release ID and archive hash prefix, and when each last
started successfully. The crash recovery screen links to it when versions are kept.

**Relaunch this version…** is an explicit user choice, never automatic recovery:

- A version is relaunchable only if it was verified for the installed shell contract
  and is not below the installed minimum payload version. Versions built for another
  contract (usual right after a contract-changing shell update) are listed disabled
  with the reason. While a downloaded update waits for its restart, it applies first.
- The confirmation warns that data saved by a newer version may not work with an older
  one, and that the app restarts. Paravoid never migrates, deletes or restores app data.
- The lifecycle verifies the stored archive again (signature, archive and component
  hashes, contract, device scope), makes it pending, and the shell performs the normal
  coordinated restart. The version then runs a normal trial: if it fails to start it is
  quarantined and recovery offers to return to the newer version the same way.
- Replay protection is unchanged: the authenticated payload-version high-water mark is
  not lowered and lower offered heads are still refused.

Going back to an older version sets a **rollback hold** on the newest version left.
While it exists, updates at or below that version are not offered, downloaded or
staged, including explicit downloads, and the left version is kept regardless of the
retention count. A strictly higher version installs normally and ends the hold;
returning to the left version (**Return to this version…**) also ends it. **Resume
automatic updates…** clears it, after which the left version may be downloaded again.
A refused relaunch is reported to observers as error `RELAUNCH_<code>` (for example
`RELAUNCH_INTEGRITY`) without changing scheduled update work.

## Commands and custom providers

- `ParavoidUpdates.get().checkNow()` discovers only.
- `updateNow()` freshly checks and downloads; `updateNow(state.available)` targets that
  exact verified offer. A changed offer is reported as `OFFER_CHANGED` and requires a
  new command/approval.
- `observe(...)` exposes phase, progress, available/pending release, `promptRequired`,
  schedule and errors. `dismiss(release)` declines that offer.
- `schedule(UpdateSchedule)` persists a complete runtime schedule and replaces earlier
  preferences; `preferences(checks, downloads, unmeteredOnly)` persists only those
  three user choices.

Only these explicit choices are durable. The installed shell policy's schedule is the
default on every start, so a shell update that changes its schedule (for example
enabling checks or lengthening the interval) reaches existing installs, except for
fields the app or user chose at runtime. Preferences apply on top of a runtime
schedule, which applies on top of the policy. Update state written before this layering
stored only the effective schedule; it adopts the current policy once.

Optional `checkerClass`, `updaterClass`, and `policyClass` implement `UpdateChecker`,
`UpdateUpdater`, and `UpdatePolicy` from `paravoid-update-api`. Supply their public
no-argument implementations in code-only JARs through `paravoidUpdateImplementation`.
They must work without payload initialization or resources. Checker/updater replacement
only changes transport: shell signatures, identity, expiry and lifecycle admission still
apply. The checker returns signed metadata bytes; the updater writes the complete archive
to the provided bounded output stream and cooperates with cancellation. Default HTTP
supports resumable partials. Custom providers may manage their own private resume cache.

## Static hosting and metadata renewal

Set `mode = 'feed'`, `metadataUrl = 'https://.../feed.json'`, and
`payloadUrlTemplate = 'https://.../{releaseId}.vpk'` to use ordinary static files.
The signed portable feed lists releases with `minSdk`, `maxSdk` (0 means unbounded),
and `abis` (empty means any). The shell picks the highest compatible payload version.
Its signature domain is `paravoid/v1/feed\n`; API heads retain `paravoid/v1/head\n`.
Feeds use the installed head trust keys and the existing 24-hour maximum validity.

The reference server's `publishers` catalog entries specify `applicationId`,
`shellContractId`, `channel`, `keyId`, `privateKeyFile` (PKCS#8 DER RSA-3072), and
`releases` containing the signed release identity, compatibility and `file`.
`stateDirectory` stores durable revisions. The server renews signed announcements when
less than six hours remain, before evaluating conditional HTTP requests. VPK bytes and
payload version stay unchanged. Python `cryptography` is needed for signing.
`python3 delivery/reference/server.py --catalog catalog.json --export output/` exports
feeds for static hosting; rerun and publish them before expiry. Expired cached metadata
requires a fresh check, including when the chosen VPK has not changed.

## Provider-independent notification delivery

A downstream app may configure both channels or only one:

```groovy
updates {
    // ... enabled, trust and delivery configuration ...
    push {
        enabled = true
        behavior = 'automatic'
        transportClass = 'example.push.Registration' // optional PushTransport
        authenticationClass = 'example.push.Authentication' // optional PushAuthentication
        componentClasses = ['example.push.NotificationService']
    }
}
dependencies {
    paravoidUpdateImplementation project(':shell-push-adapter')
}
```

Declare the adapter service/receiver in the ordinary app manifest. `componentClasses`
routes these shell-packaged classes to the update process; the build checks they are
present in `paravoidUpdateImplementation`. Keep vendor permissions/export rules in that
manifest. The adapter owns provider registration, authentication and extracting payloads.
It calls `ParavoidPush.receive(context, eventBytes)` from any app process; the method
validates scope and durably schedules a hint job. A true return means queued, not installed.
No Firebase, UnifiedPush, store SDK or mandatory notification provider is included.

`PushTransport.run(request, listener, cancellation)` runs off the UI thread. It can
register a provider and wait for events; use `request.privateDirectory` for idempotent
registration state and honor cancellation. OS-created delivery components should call
`ParavoidPush.receive` directly, so they work after process death. These adapters must
be code-only shell dependencies; compile against runtime/API types without bundling a
second runtime. SDKs requiring AAR resources or payload initialization need a suitable
shell adapter rather than being added blindly to this configuration.

`PushAuthentication.headers(request)` optionally supplies connection headers. By default,
the built-in WebSocket sends the installed bearer only to the configured delivery audience
(same HTTPS/WSS host and path prefix). Redirects are not followed. Credentials never go
in event bodies, query strings or logs.

The built-in WebSocket ignores response headers it does not validate, so proxies may repeat
`Server`, `Alt-Svc` or `Via`; the validated WebSocket headers must appear once. Failed
connections retry after 1, 2, 4 … up to 60 seconds; a connection that stays up 30 seconds
resets the delay. Each distinct failure reason is logged once (tag `ParavoidAndroid`) until
a connection stays up again: the exception type, plus for the built-in transport its I/O
reason (a fixed text, the HTTP status code or a socket error such as an unknown host name).
Adapter and authentication exception messages are not logged.

## Store-neutral wire protocol

WebSocket subprotocol: `paravoid.updates.v1`. The shell sends one UTF-8 JSON subscription:

```json
{"version":1,"type":"subscribe","applicationId":"example.app","shellContractId":"<64 lowercase hex>","channel":"stable"}
```

The server validates credentials and scope, then sends UTF-8 JSON hints, at most 4096 bytes:

```json
{"version":1,"type":"updates_changed","applicationId":"example.app","shellContractId":"<64 lowercase hex>","channel":"stable","eventId":"unique-event-id"}
```

Use the identical hint bytes in notification payloads. Event IDs use the protocol's
identifier syntax. Send a hint after successful subscription/reconnection as well as
publication/withdrawal; this repairs missed events through a normal signed check.
Implement ping/pong, bounded messages and permission revocation. No archive, URL,
credential, release version or signature is accepted from the hint itself.

A store adapter implements this protocol independently of Paravoid. A notification bridge
may subscribe to the same authenticated stream and forward hints using its chosen provider;
registration/addressing/retry guarantees of that provider belong to the integration.

## Distributor-triggered local checks

An installed distributor can share one server connection across many apps by calling each
shell's authenticated Binder endpoint. No app-owned WebSocket or background service is
required. Complete shells opt in separately from `updates.push`:

```groovy
updates {
    enabled = true
    // Existing server and trust-policy configuration still applies.
    localTriggers {
        trustedCallers = [
            'com.lelloman.store': ['<64 hex characters: release certificate SHA-256>']
        ]
    }
    schedule { checks = true; downloads = true }
}
```

Multiple distributor packages and multiple certificate fingerprints per package are allowed.
The plugin normalizes fingerprints and emits deterministic `localTriggerCallers` policy JSON.
Omitting the map leaves the endpoint absent. This APK-pinned trust cannot be changed by a VPK.
For signing rotation, Android's verified certificate history is accepted. Shared-UID callers
are unsupported, including cases where package visibility hides their siblings.

The exported `UpdateTriggerService` runs in `:paravoid_updates`, bypassing payload startup.
Its v1 AIDL contract is published in the `paravoid-update-ipc` Android library (minimum API 24
for distributor clients; complete shells still require API 30). Discover the action
`com.lelloman.paravoidandroid.action.UPDATE_TRIGGER_V1`, then bind to an explicit component.
Declare that action in the distributor's package visibility queries. Call
`IUpdateTriggerV1.notifyUpdatesChanged(callback)`; both the method and callback are one-way.
The callback reports QUEUED=1, COALESCED=2, REJECTED=3 or UNAVAILABLE=4. Successful acceptance
means an ingress job was persisted, not that a release exists or was installed.

The endpoint reads the real Binder caller UID and verifies its package and certificate
before initializing update providers. It accepts no credentials, URLs or install commands.
It uses `jobIdBase + 4`; the existing 0..3 job slots retain their purposes. JobScheduler's
namespace is used on API 34+, with numeric IDs on earlier supported versions.

Automatic-check and download preferences, policy hooks, network restrictions and restart
preferences remain authoritative. Hints coalesce, persist across process death, and permit
at most one new hint-triggered check per minute. Hints received during work retain a follow-up
without replacing explicit intent or retry backoff. An interrupted custom provider still
requires an explicit retry. Android controls actual background execution timing. Diagnostics
use the `ParavoidTrigger` tag plus the existing shell update status and operation record.

Distributor/client integration and real signed VPK acceptance are covered by the fixture in
`compatibility/local-triggers`; see its README for reproducible commands and test limits.
