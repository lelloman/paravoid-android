# Changelog

This file records changes that downstream Android apps may need to act on when
updating their Paravoid plugin and runtime. Released versions are listed newest
first. The published modules share one version. Entries under **Unreleased**
are development changes and are not an available Maven release.
Add a concise Unreleased entry for every downstream-visible change. Before a
version tag, move those entries into a dated `## [VERSION] - YYYY-MM-DD` section;
each release must include a `### Migration` section with concrete app action or
"No app changes required." Do not rewrite notes for an already tagged version.
No public Paravoid version has been released yet. The first release will move
these entries into a dated version section and document its exact upgrade path.

## [Unreleased]

### Added

- The shell update screen lists the retained previous versions and can relaunch one
  after a confirmation that warns about data written by the newer version. Only versions
  verified for the installed shell contract can be relaunched; the bytes are verified
  again and the app goes through the normal coordinated restart and startup trial, so a
  failing version is quarantined and the newer one can be chosen again from recovery.
  Replay floors are not lowered. A rollback hold keeps automatic updates from installing
  the version left (or anything older) until a strictly higher version arrives or the
  user resumes updates, and keeps that version on disk meanwhile. The crash recovery
  screen links to the list. `Lifecycle` gains `relaunchRetained`/`clearRollbackHold`,
  `LifecycleSnapshot` gains `retained`, `rollbackHold` and `relaunchPending`, and
  `UpdateControl` gains matching commands (default no-ops for other implementations).
  The selection journal moves to version 4; version 2 and 3 journals still open, but a
  shell downgraded to an older runtime cannot read a journal this runtime rewrote. Takes
  effect with the next shell APK. See [previous versions](delivery/UPDATES.md#previous-versions).

- Shell UI is available in Italian: crash recovery, update controls, update prompts and
  notifications, the controls shortcut and the restart page follow the device language,
  falling back to English. The generated restart strings gain a `values-it` translation,
  which changes the shell's pinned resources, so it ships with the next shell APK.
- `paravoid { crashRecovery { actionsClass = '...' } }` adds app buttons, such as "Report
  bug", to the crash recovery screen. The class implements the new
  `RecoveryActionProvider` from `paravoid-recovery-api`, is packaged through
  `paravoidRecoveryImplementation` like a custom recovery provider, and can show a
  message, open a URI (`mailto:` or a web form) or share text. It works with the default
  updater and requires a new shell APK. See [crash recovery](docs/crash-recovery.md).
- The shell restart screen is now a full-screen page with the app icon, progress and
  inline buttons that follows light/dark mode, replacing the blank page with a dialog.
  `paravoid { updates { restartTheme = '@style/...' } }` selects an app theme inheriting
  `Base.Theme.Paravoid.Restart` to change its colors, icon and texts; setting it makes the
  base theme available to every variant. Complete shells
  with updates enabled gain the generated `Theme.Paravoid.Restart` theme, its
  `paravoidRestart*` attributes and `paravoid_restart_*` strings; that requires a new shell.
  The progress page stays up at least one second before processes stop, and on Android 13+
  the relaunch asks for the icon splash screen instead of a blank solid-colour one.
- `ParavoidUpdates.get().setBusy(boolean)` lets an app hold automatic restarts and
  restart prompts while restarting would interrupt something, such as playback. A
  held restart goes ahead as soon as the app reports idle, or after 24 hours.
  Explicit `restart(...)` calls are never held. With `prompt`, the dialog asking to
  download a new release also waits. Apps that never call it are unaffected.
- `paravoid { busyReportStores = [...] }` forwards `setBusy` to stores that implement
  the update-consent provider, such as LelloStore, so they hold shell APK installs while
  the app is busy. Empty by default.
- Optional DVPK delivery in the built-in HTTP v1 updater, with bounded streaming
  reconstruction, authenticated base/patch/target hashes and full-VPK fallback.
  A new shell APK is required to enable it. Distributors negotiate discovery
  support and generate deltas from archived signed VPKs extracted from uploaded
  embedded-payload shell APKs. App publishers continue to upload APKs only.
  See [wire format and distributor responsibilities](DVPK.md).

- Opt-in authenticated local update triggers let a distributor such as LelloStore
  share one server connection across installed complete shells. The new
  `paravoid-update-ipc` module provides the Binder contract; shells verify the
  caller's package and signing certificate before scheduling a signed update
  check. Each app's check, download and restart preferences still apply, and no
  per-app WebSocket is required. See [configuration and protocol](delivery/UPDATES.md#distributor-triggered-local-checks).

- Opt-in complete-profile crash recovery in a separate shell process, durable
  next-launch routing, crash details and explicit repair download/restart. Choose
  the default updater or a shell-packaged code-only provider through the new
  `paravoid-recovery-api` module. See [integration guidance](docs/crash-recovery.md).

- Normal APK/AAB packaging and complete shell APK plus signed VPK packaging for
  one downstream Android app project. Complete shells verify updates, stage them
  for a coordinated cold start and provide shell-owned recovery controls.
- Optional Hilt and WorkManager integration modules for supported app setups.
- Complete shells expose `ParavoidUpdates.get()` so apps can observe verified
  update offers and staged releases, render their own UI, and trigger update
  controls.
- Experimental `minifyPayload` support shrinks and obfuscates payload DEX and
  writes a mapping file. Apps can supply `payloadProguardFiles` for code reached
  through reflection or serialization.

### Changed

- Payload R8 now automatically consumes transitive AAR/JAR consumer ProGuard
  rules, selects version-targeted rules for its actual SDK R8, and records them
  in `payload-consumer-rules.pro`. Manifest metadata referring to payload classes
  is retained, including Startup initializers. App-specific reflection and
  serialization still require app rules. Rebuild minified payloads and validate
  upgrades with existing user data; archive the consumer rules with the mapping.

- The extra **App updates** launcher icon defaults to off. Set
  `paravoid { controlsLauncher = true }` to keep that separate entry.

- Process starts no longer verify the retained generation completely. A generation is
  verified completely once, when staged; later starts re-authenticate its signed release
  envelope and compare a stamp of its files' metadata (size, inode, mode, modification and
  status-change times) recorded right after that verification, which takes about a
  millisecond instead of hashing the whole archive and every component on the main thread
  (about 145 ms on a desktop JVM for an 11 MB payload, far more on a slow TV box). Any
  mismatch, a missing stamp (generations stored by older runtimes), or a changed installed
  policy or device scope falls back to complete verification for that start, which then
  records a new stamp; integrity failures, quarantine and recovery are unchanged. Explicit
  retry and relaunch from the update controls still verify completely. Stamps are
  `stamp-<generation>` files beside the selection journal; generation directories stay
  read-only. `VpkVerifier` gains `verifyRetainedEnvelope` (default: null, meaning complete
  verification). The rule and its threat model are in V1.md section 7. Takes effect with
  the next shell APK.

- With push disabled, the `:paravoid_updates` process no longer lives as long as the app.
  The app connects to it only for commands and while update UI (an `observe`
  subscription, the update controls, the crash recovery screen) is open, and releases the
  connection when idle; the update process exits once no client, job, trigger or broadcast
  uses it and nothing is in progress. Periodic jobs and distributor triggers still start it
  on demand. The app learns about a staged update by watching the selection journal and
  re-reading it when an Activity resumes, so `restartBehavior` keeps working without a
  resident connection. Shells with push enabled are unchanged. `ParavoidUpdates.current()`
  is only as fresh as the last connection in this mode; subscribe for live state. See
  [update process lifetime](delivery/UPDATES.md#update-process-lifetime). Takes effect
  with the next shell APK.

### Fixed

- Payload classes now load through ART's native class lookup. The payload's Java
  resources were served by a custom `ClassLoader` between the in-memory DEX loader and
  the shell, and ART resolves classes natively only while every loader up the chain is
  a framework DEX loader, so every payload class load went through Java
  `ClassLoader.loadClass` and created and stack-walked three `ClassNotFoundException`s
  (boot, shell, resource loader). On slow devices that was seconds of main-thread
  startup (cold-start ANRs during Hilt component creation). `java-resources.jar` is now
  served by a plain `PathClassLoader` in the same place; resource lookup order and
  results are unchanged. The runtime class list a shell records changes, so this needs a
  new shell.

- Built-in WebSocket push now connects through chained reverse proxies. The handshake
  rejected any repeated response header, so a server behind two proxies that each add
  `Server` or `Alt-Svc` never received the subscription. Unvalidated headers may now
  repeat; a repeated `Sec-WebSocket-Accept`, `Upgrade`, `Sec-WebSocket-Protocol` or
  `Sec-WebSocket-Extensions` is still rejected, and repeated `Connection` fields combine
  as one token list. Push reconnect backoff now returns to one second after a connection
  stays up 30 seconds instead of staying at 60 seconds for the process lifetime, and push
  connection failures are logged once per distinct reason under the `ParavoidAndroid` tag
  (exception type and a short reason, never headers, endpoint paths, credentials or server
  data). These are shell runtime changes, so they ship with the next shell APK.
- A downloaded payload on its first-run trial is no longer quarantined because its
  app process was killed during startup (a swipe, a force stop, an OEM task killer,
  low memory). The runtime records each trial start's process and, at the next cold
  start, reads Android's exit reason for it: kills no longer count, while crashes,
  native crashes, ANRs and unknown ends keep the existing two-attempt budget (eight
  consecutive kills still pause the trial, as a backstop). Previously two killed
  starts silently quarantined a healthy payload.
- A quarantined payload with nothing newer to replace it now opens recovery with the
  quarantine's cause (unfinished starts and how they ended, or failed integrity)
  as the crash record. The runtime no longer stages the shell's embedded payload
  below the replay floor for it, which failed with `Lifecycle admission: REPLAY`
  and replaced the real cause in recovery. A higher embedded payload (repair APK)
  or a byte repair of the same release still replaces it.
- Embedded-bootstrap shells no longer get stuck in recovery with
  `Lifecycle admission: REPLAY` when an update check runs before the app's first
  launch. The check (on install, boot, or a distributor trigger) observed a newer
  head, which raised the payload floor above the embedded payload; every launch then
  failed staging it, **Retry app** had no paused payload to retry, and **Update**
  failed with `UNAVAILABLE` because the contract had never bootstrapped. Head
  observation is now gated like update writes until bootstrap. If an embedded payload
  is still below the floor (a floor raised by an older runtime or under a previous
  contract), recovery explains it and asks for an update, and checks and downloads
  for the installed contract are allowed so **Check again**, **Update** and
  **Restart** recover. Shells stuck this way need a new shell APK (an embedded payload
  at or above the floor, or this runtime); no payload can repair them.
- Crash records written before the installed shell APK's last update are marked
  handled when it starts, so installing a repair shell over a stuck one launches
  the app instead of the old recovery screen.
- A selected payload that the installed shell contract cannot load is paused as
  incompatible (shown in recovery) instead of as failed integrity.
- Crash records about another payload are marked handled once a different payload
  starts healthy, so a device repaired by a new shell APK no longer shows a stale
  "App recovery" record in its update controls.
- The selected release, quarantined or not, is no longer reported as an available
  update (`ParavoidUpdates` `available`, recovery's "Update available: N") and is
  not downloaded again, except to repair a selected release with corrupt files.
- The selection journal format is now version 3; version 2 journals are read and
  upgraded on the next write. Shells built with this runtime cannot be replaced by
  an older shell build without clearing app data (Android forbids that downgrade
  anyway). Rebuild and install the shell APK to receive these fixes: the runtime is
  part of the shell, so no payload can deliver them.

- Embedded shells now allow signed recovery downloads when the selected payload is
  quarantined, even if a replaced shell has not bootstrapped and its embedded
  fallback is below the persisted replay floor. Fresh installs still defer update
  writers until bootstrap. Rebuild and install the shell APK to receive this fix.

- Complete shells no longer fail or hang their first launch after an APK update
  that changes the shell contract. The update process, started by
  `MY_PACKAGE_REPLACED`, could reserve the update space for a whole payload
  download while the main process needed it to stage the embedded payload.
  Embedded-bootstrap shells now record when the main process has acquired a
  release for the installed contract; until then, update downloads and staging
  return `UNAVAILABLE` and retry later. Startup also waits up to two seconds
  for any other writer and retries loading before staging its own copy. Shells
  must be rebuilt to pick this up.

- A shell update that changes the installed update schedule now reaches existing
  installs. The runtime used to persist the whole effective schedule on first
  start and prefer it over the shell policy from then on, so changes such as
  enabling background checks (needed for local update hints) or lengthening
  the check interval only applied to fresh installs. Only explicit runtime
  choices (`preferences(...)` and `schedule(...)`) are now durable; everything
  else follows the installed policy on every start. Existing update state adopts
  the current policy once, keeping pending work, retries and offers; runtime
  update preference choices made before this change are not retained. Shells
  must be rebuilt to pick this up.

### Migration

- Local update triggers are disabled by default. To adopt them, upgrade the
  Paravoid plugin/runtime, configure `updates.localTriggers.trustedCallers` with
  the distributor package and certificate SHA-256 fingerprints, and build and
  distribute a new shell APK. A VPK alone cannot enable the endpoint or change
  its trusted callers. The distributor must also implement the relay; LelloStore
  forwards socket/reconnect events and polling/manual checks. Enable automatic
  checks and, if desired, downloads in each app. Android scheduling and hint
  throttling mean a trigger does not guarantee an immediate download or restart.

- Crash recovery is disabled by default. Enabling it or changing a custom provider
  requires a new shell APK; compatible app repairs can then ship as VPKs.

- First-time adopters should follow the complete-profile integration and
  compatibility requirements in the README and V1 contract. Complete packaging
  targets Android API 30+ and uses a standalone shell APK.
- Apps integrating the new update state can subscribe in a screen's `onStart`
  and close the subscription in `onStop`. See the README example.
- Fast retained-generation loading and on-demand update processes need no app changes;
  rebuild and distribute the shell APK. A shell with push disabled that reads
  `ParavoidUpdates.current()` without subscribing should subscribe instead.
- Existing complete shells that relied on the separate launcher icon should set
  `controlsLauncher = true` when upgrading. Payload minification remains opt-in;
  validate an actual minified payload with saved app data before publishing it.
