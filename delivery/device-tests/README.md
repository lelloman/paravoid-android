# Production delivery device tests

## Retry/cancellation persistence

The current runner targets `UpdateEngine` in `:paravoid_updates` and the unified
`no_backup/paravoid-updates-v1/operations.properties` record. Run:

```sh
python3 delivery/device-tests/public_bootstrap.py --serial emulator-SERIAL --restart-controls
bash delivery/device-tests/persistence-matrix.sh emulator-SERIAL
```

Build the ordinary empty/public A/p1 fixture first. The matrix tests retry and
cancellation replacements at five write/sync/rename boundaries, then scheduled
retry replacements. It verifies recovery of committed intent, one bounded temporary
slot, unchanged active archive/security/selection and a surviving payload process.
Cancellation replaces the record with `kind=NONE`; there is no separate retry-file
unlink transaction. `--persistence-delete` remains a compatibility selector for
cancellation before/after rename. `--persistence-first-cancel` selects a cancellation
boundary; unified records already exist after startup, so it is not a first-file
publication test.

The September results in [the persistence report](../PERSISTENCE-TESTS.md) exercised
the previous `DeliveryController` and recovery-process owner. They remain historical
evidence and do not establish installed coverage of the current engine. Current
runs must record their revision, platform, command and results. Process death does
not establish physical power-loss durability.

## Relaunching a retained previous version

Build the ordinary empty/public A/p1 fixture (with `packageParavoidAndroidDebugParavoidVpk`;
add `-PprobeAbis=x86,x86_64,arm64-v8a` for a 32-bit-only image such as API 30 TV) and run:

```sh
python3 delivery/device-tests/public_bootstrap.py --serial emulator-SERIAL --relaunch
```

After p1 runs, the harness reissues the real components as signed p2, downloads and activates it
through the shell controls, then relaunches the retained p1 from **Previous versions** (a
cancelled warning first), checks the coordinated restart into p1, checks that the rollback hold
keeps the still-offered p2 from downloading, and returns to p2, which ends the hold.

## Release HTTPS and large valid payloads

See [release HTTPS acceptance](HTTPS-RELEASE.md) for signed, non-debuggable APKs,
real personalization, trusted/untrusted TLS, resume and credential replacement.
See [near-limit payload acceptance](LARGE-PAYLOAD.md) for actual download,
verification, offline activation and full AssetManager reads of a 1,000 MiB asset.

## Distinct-release publication failures and late cancellation

Build the ordinary empty/public A/p1 fixture. Run each of:

```sh
python3 delivery/device-tests/public_bootstrap.py --serial emulator-5586 --publication-fault io
python3 delivery/device-tests/public_bootstrap.py --serial emulator-5586 --publication-fault death
python3 delivery/device-tests/public_bootstrap.py --serial emulator-5586 --publication-fault cancel
# Repeat on emulator-5584 with --server-port 18766.
```

The harness reissues the real Android components as signed p2, advances the signed
head and lets production delivery/verifier/admission prepare it. A debugger pauses
only the publishing thread immediately before the selection record write. A live
p1 main and worker remain usable, while a real worker reservation is refused.

- `io`: remove write permission on the exact fixture store directory, resume and
  observe a real permission-denied IOException. Restore permissions in `finally`.
- `death`: terminate the publication owner through JDWP without writer cleanup;
  reopen controls through the real launcher shortcut in a fresh recovery process.
- `cancel` (legacy selector name): verify the actual Cancel download control is
  absent while publication is paused. Current staging is non-cancellable: p2
  commits as pending while p1 remains active.

IO/death leave selection unchanged; all three preserve the active archive hash,
main/worker PIDs and the already-admitted security record. After ownership is
released, the worker can reserve space again. IO/death then explicitly retry p2.
All cases finish with confirmed offline restart and p2 startup health, never
rollback to an earlier security floor. This is a distinct signed release with the
same application components, not a source-code A-to-B workflow test or two
simultaneous HTTP transfers.

Passed all six cases on API 30/36.1 x86_64, 2026-09-23. Logs:
`/tmp/paravoid-publication-{io,death,cancel}{30,36}.log`. Production code at
`d7f7072`; no production fault switch or replacement locking implementation.
These September runs exercised the previous controller; the refreshed current-engine
IO/death/staging harness needs a new installed run before these gates can be closed.
This does not exhaust all possible scheduling orders, kernel-write interruption
or physical power-loss behavior. Earlier host publication and installed ENOSPC
cases below remain complementary evidence.

## Mid-write disk exhaustion

### Competing installed writer

Add `--competing-writer` to `--write-exhaustion` (also works with
`--write-phase components`). The complete fixture's worker provider invokes the
installed runtime's real `reserveEmbedded(size)` through fixture-only reflection;
no production API, fake capacity or replacement lock implementation is introduced.
It returns its PID so the harness verifies that recovery, main and worker are
distinct processes. An uncontended reservation must first succeed and close.

With recovery paused inside an actual staging write, the worker must receive
`UNAVAILABLE`, both before and after filling the disk. After recovery fails with
real ENOSPC and releases its claim, the worker must receive
`INSUFFICIENT_STORAGE` while the filler remains. After freeing space it must be
admitted and close its claim successfully. Existing assertions check unchanged
selection/security, active archive bytes and main PID, no retry schedule,
successful explicit retry and offline payload launch; the worker PID also survives.

This tests overlapping installed admission attempts (HTTP staging versus embedded
reservation), including cleanup by the new owner, not two simultaneous HTTP
downloads or staging two different releases. Exclusive admission intentionally
prevents a second writer from starting. It does not establish physical power-loss
safety or all cancellation interleavings. The reflective provider is test-fixture
code only, not a supported downstream integration surface.

Commands for this gate (after the padded fixture build):

```sh
python3 delivery/device-tests/public_bootstrap.py --serial emulator-5586 --write-exhaustion --competing-writer
python3 delivery/device-tests/public_bootstrap.py --serial emulator-5584 --server-port 18766 --write-exhaustion --competing-writer
# Repeat each with --write-phase components for the materialization boundary.
```

Passed all four runs on 2026-09-23, Restart30/API 30 and Restart36/API 36.1,
x86_64, with runtime `892b727` and this fixture/harness change. Logs:
`/tmp/paravoid-competing{30,36}.log` and
`/tmp/paravoid-competing-components{30,36}.log`. Normal/shell/VPK builds and
`bash lifecycle-tests/run.sh` / `bash delivery/test.sh` also passed
(`/tmp/paravoid-competing-{build,host,delivery}.log`). No production fix was needed.

### Setup and existing single-writer evidence

On a **disposable emulator only**, prepare the fixture with
`python3 compatibility/complete-v1/prepare.py --pressure-mib 32`, then build the
normal APK, public empty shell and generation A/version 1 VPK using the commands
below. Run `public_bootstrap.py --write-exhaustion --serial SERIAL`; a second
independent emulator can use `--server-port 18766` with the same immutable outputs.
This deliberately fills the emulator's data filesystem, so reserve at least its
full data-partition capacity on the host. It requires a JDK with `jdk.jdi` and the
debuggable fixture, not root or production fault hooks.

After downloading and activating the signed payload, the test opens the real
launcher shortcut's recovery controls. `WriteFailureGate.java` pauses the delivery
thread on its second archive-copy iteration. The test checks that a partial archive
exists, saves selection/security bytes and the active archive hash, and allocates
an app-private filler until `dd` fails with no space. Resuming must produce a real
IOException with ENOSPC/"No space left on device", not a preflight rejection.
The terminal result must be storage IO, without pending publication or network
retry; active bytes, selection/security records and the main PID must survive.
Freeing space and explicitly retrying must succeed and clean abandoned staging,
and the active payload must cold-start offline. The exact named filler and temporary
JDWP forward are removed in `finally`.

Once tests finish, run `prepare.py --pressure-mib 0` and rebuild to restore the
ordinary fixture. The generated padding and keys remain ignored. This gate covers
archive copying with an active generation, not every component-materialization,
journal-publication, power-loss or concurrent-writer boundary.

Passed on 2026-09-23 on Restart30/API 30 and Restart36/API 36.1, x86_64,
using the production runtime at `1f1447c`. Both emitted the real IOException
message "No space left on device". No runtime changes were needed for this gate.

Add `--write-phase components` to move the fault into materialization, after
archive verification and the materialization capacity check. The debugger first
waits for the component-copy loop, then pauses on its second write iteration.
The test additionally requires an exact complete staging-archive hash and a
partially written first inventory component. It applies the same real disk-full,
active-state preservation, retry/cleanup and offline-launch assertions. This does
not exercise publication or journal writes, which happen later.

The component variant passed on 2026-09-23 on Restart30/API 30 and
Restart36/API 36.1, x86_64, against the unchanged runtime at `7dc7a65`.
The original archive-copy variant also passed again on API 30 with this helper.

## Metering transitions

`public_bootstrap.py --network-transitions --serial SERIAL [--server-port PORT]`
requires the ordinary public, empty-shell fixture and disposable AndroidWifi emulator.
It enables unmetered-only automatic downloads, verifies metered head-only discovery,
starts an automatic archive on unmetered Wi-Fi, then changes Android's actual metering
override and requires HTTP disconnection before staging. An explicit check on the
metered network must still stage and launch the payload. The original override is
restored in `finally`; state readback is mandatory because these images apply the
netpolicy command but return exit status 255. Default override is restored using
the CLI's `undefined` spelling, which reads back as `none`.

Passed on 2026-09-23 on Restart30/API 30 and Restart36/API 36.1, x86_64. Host tests
also cover a transition during discovery and disabling shared automatic-download
preferences during an active transfer. This is not proof of every roaming/VPN/data-
saver configuration, nor an automatic wakeup when Wi-Fi becomes unmetered.

Use **dedicated disposable emulators**, with explicit serials. Scripts install and
clear only the complete fixture app, install the normal control, configure/remove
`adb reverse tcp:18765`, and press real shell UI controls. Do not use another
track's emulator. Run scripts sequentially: the fixture pins port 18765.
Do not rebuild fixtures while a script is serving their VPK files.

The auth script also accepts `--server-port PORT`: it binds a different host port
and reverses the device's pinned 18765 endpoint to that port. This permits separate
auth suites on separate disposable emulators with immutable shared build inputs;
each suite keeps its own catalog, grants and temporary personalized APKs.

Requirements: JDK, Gradle's cached Android dependencies, Python `cryptography`, adb,
Android build-tools 36.0.0/platform 36, running API 30 and 36.1 x86_64 emulators.
The scripts require an `emulator-NNNN` serial and time out individual adb commands.
Prepare keys only in this worktree's ignored fixture build directory.

From the repository root:

```sh
python3 compatibility/complete-v1/prepare.py
ANDROID_HOME=/home/lelloman/Android/Sdk ./gradlew -p compatibility/complete-v1 \
  assembleNormalDebug assembleParavoidAndroidDebug packageParavoidAndroidDebugParavoidVpk \
  -Pbootstrap=empty -Pauthentication=public --console=plain -Dorg.gradle.vfs.watch=false
python3 -u delivery/device-tests/public_bootstrap.py --serial emulator-5582
python3 -u delivery/device-tests/public_bootstrap.py --serial emulator-5580

ANDROID_HOME=/home/lelloman/Android/Sdk ./gradlew -p compatibility/complete-v1 \
  assembleNormalDebug assembleParavoidAndroidDebug packageParavoidAndroidDebugParavoidVpk \
  -Pbootstrap=empty -Pauthentication=apkKey --console=plain -Dorg.gradle.vfs.watch=false
python3 -u delivery/device-tests/apk_key.py --serial emulator-5582
python3 -u delivery/device-tests/apk_key.py --serial emulator-5580
```

The explicit VPK task matters: an empty-shell assembly intentionally does not
need an embedded VPK; a stale VPK from a different authentication/bootstrap policy
cannot be served under its new contract. Both scripts check policy/manifest match.

For the user-facing activation path, pass `--restart-controls` to
`public_bootstrap.py`. After real download/staging and shutting the server down,
it cancels the restart confirmation and checks the original main PID is preserved,
then confirms restart and checks a new main PID executes the downloaded payload
while the recovery PID survives. It does not substitute adb force-stop for this
activation. Preference checks await the asynchronous disk write with a bounded
timeout. This mode passed on dedicated Restart30/API 30 and Restart36/API 36.1
emulators on 2026-09-23. These results cover empty-bootstrap activation, not all
worker, quarantine, timeout or shared-UID cases.

For real free-space admission, add `--storage-pressure --restart-controls`.
The script allocates a named app-private filler with actual writes (not sparse
growth), leaving about 48 MiB free. It requires `INSUFFICIENT_STORAGE` with no
current/pending generation, shrinks the filler to restore about 512 MiB free, and
retries through the UI. The signed download and materialization must succeed below
600 MiB free, followed by the ordinary controls and offline activation checks.
The filler is removed in `finally`; use only a disposable emulator with several
GiB available on its host filesystem. This intentionally pressures its whole data
partition. Individual allocation commands allow up to four minutes.

This gate covers low-space preflight and the tighter budget, not mid-write ENOSPC,
an already-active app under disk exhaustion, physical ARM64 or competing app
processes. Those remain separate acceptance tests; host injection is not a substitute.

Passed on 2026-09-23 using `--storage-pressure --restart-controls`: disposable
Restart30 (`emulator-5586`, API 30) and Restart36 (`emulator-5584`, API 36.1), both
x86_64, with the runtime/storage implementation at `79f5caf`. Both also passed
preference persistence, explicit check/retry, offline cancellation, cancelled
restart confirmation and confirmed offline payload activation. Filler deletion
was verified on each emulator before shutdown. No phone or publication was involved.

`public_bootstrap.py` verifies normal launch, immediate production empty bootstrap,
authenticated head and archive staging through the production verifier/lifecycle,
current versus pending state, actual check/retry/cancel controls, persisted
check/download/unmetered settings, retention selection, and offline cold activation.
Metered-network enforcement itself is host-tested; this script tests the real
setting and explicit download override, not Android network policy transitions.

`apk_key.py` verifies developer signatures on temporary personalized APKs, then
installs missing, invalid-signature, expired and valid-grant variants. Unusable
grants must issue zero HTTP requests, including explicit retry. A server 403 must
persist across process restart. Explicit retry starts a held archive request;
package replacement supplies a new grant while that request is outstanding.
A newly authorized download must stage, and revocation must preserve offline use.
The observer records only whether Authorization was present, never its contents.

The auth suite also checks recovery-to-main suppression with an unexpired grant
and an eligible automatic check. It ages **only the non-security scheduling
timestamp** while the app is stopped; it does not advance device time or change
grant/denial/replay state. Main must update its scheduling timestamp without issuing
HTTP. A launcher-shortcut explicit retry then restores access. Finally, main alone
starts an archive request whose response is held by the server. Recovery opens via
the real shortcut and cancels it: the server must observe socket EOF before serving
the response, no pending payload may appear, and main must survive. These assertions
must not be described as seven hours of real elapsed-time testing or cancellation
after staging handoff.

`lock_probe.py --serial emulator-NNNN --avd ExpectedName` compiles the production
delivery lock primitive plus its probe for ART. For both attempt and transfer
paths, repeated failed same-VM claims must leave another ART process excluded;
normal close and owner death must permit a fresh claim. This is shell-UID primitive
evidence, not app-component or HTTP testing. It uses and deletes only a uniquely
named emulator scratch directory. The installed auth suite supplies separate
app-sandbox/process/HTTP evidence.

Both gates passed on 2026-09-23 with implementation `6f1e8de`: Restart30
(`emulator-5586`, API 30) and Restart36 (`emulator-5584`, API 36.1), x86_64.
The installed auth suite also revalidated unusable grants, persistent 403,
signature-preserving APK credential replacement during outstanding HTTP and
offline execution after revocation. API 36 initially exposed a test-driver HOME
transition race; the shortcut driver now waits and retries drawer opening before
asserting icon presence, and the entire auth suite passed on rerun.
Credential replacement during staging, cancellation at retry
persistence boundaries, metering transitions and real HTTPS remain separate gates.

Add `--retry-replacement` to `apk_key.py` to exercise real APK replacement while
recovery holds a persisted HTTP 429 retry with `Retry-After: 3600`. The test verifies
the future due time, revokes that credential, installs a differently personalized
APK with the same developer signatures, and launches main. It must discard the old
partition's delay immediately, issue head/archive requests only with the currently
installed credential, remove stale retry state and leave the active payload usable.
Neither the retry file nor device clock is edited for this step. This covers
replacement during a scheduled retry, not replacement halfway through staging or
process death at every retry-write boundary.

Passed on 2026-09-23 against final implementation `5a7dcdc` (including `5acf2ab`):
Restart30/API 30 (`emulator-5586`, host port 18765) and Restart36/API 36.1
(`emulator-5584`, host port 18766), both x86_64. Each ran the entire auth suite with
`--retry-replacement`, revalidating cross-process cancellation and suppression,
explicit retry, HTTP-time APK replacement and the new persisted-delay replacement.
The final-build runs passed after the checkpoint/monitor lock-order correction;
both emulators were stopped afterward. No phone or publication was involved.

## Retry process-death and verified-staging replacement gates

`apk_key.py --retry-crash` adds a deterministic process-death test. A real HTTP 429
starts the retry cycle; each subsequent head response is held while the script
checks the persisted consumed-retry counter (2, 3, then 4), backgrounds the UI,
and sends SIGKILL to the fixture's resolved main/recovery PIDs. Each fresh launch
must consume the next retry, never reset the budget. After the third interrupted
retry, a restart must clear exhausted retry state without another HTTP request;
the active payload and an explicit new retry must still work. No retry records or
clocks are edited. This covers death after durable retry consumption, **not** every
instruction around temporary-file rename, power loss, or filesystem corruption.

The API 30 Google APIs image requires `adb -s SERIAL root` **before** this crash
suite: signals from `run-as` to app processes were denied on this image. Its toybox
kill applet also misparses numeric signals under `run-as`, so the driver uses the
shell builtin. API 36.1 uses unprivileged `run-as` signal injection. These are test
harness requirements on disposable emulators, never production app permissions.

`apk_key.py --staging-replacement-only` runs a separate, shorter staging test.
It requires a JDK with `jdk.jdi` and a debuggable fixture APK. The test-only
`StagingGate.java` attaches over a temporary adb JDWP forward and suspends only the
delivery thread at normal return from the production `verifyDownloaded` method.
It checks the private archive's hash and absence of published generations, then
installs an APK carrying a replacement grant. The old VM must disconnect, the
security record must remain byte-identical, and no old generation may be published.
A fresh process must use only the new credential, clean abandoned staging, stage
successfully and launch the payload. No production fault hooks or verifier bypasses
are added, and debugger forwards are removed afterward.

This staging gate starts from an empty shell and uses normal base-APK replacement,
which kills old processes. It is not evidence for a surviving stale process, an
already-active generation under staging interruption, or a non-debuggable release
APK. Host authority/lease tests cover separate logic boundaries.

Both new gates passed on 2026-09-23 on Restart30/API 30 (`emulator-5586`) and
Restart36/API 36.1 (`emulator-5584`), x86_64, with the production implementation
unchanged from `5a7dcdc`. Retry runs included `--retry-crash --retry-replacement`;
the staging gate ran separately with `--staging-replacement-only`. The complete
host delivery suite also passed. API 30 adb root was used only for crash injection
and restored afterward; both emulators were stopped. No phone or publication.

The auth test uses the production carrier insertion primitive to create private
debug-HTTP test APKs, including intentionally invalid inputs. This is **not** proof
of the production HTTPS-only personalization CLI on-device; its strict verified
CLI path has separate host APK-signature/readback tests. The production Android
policy/grant/HTTP/head/VPK/lifecycle code runs without verifier mocks or bypasses.

## Recorded devices, 2026-09-22

- `emulator-5580`, disposable `/tmp/paravoid-b-avds/Delivery36.avd`:
  API 36.1 Google Play x86_64 image revision 4, extension level 20.
- `emulator-5582`, disposable `/tmp/paravoid-b-avds/Delivery30.avd`:
  API 30 Google APIs x86_64 image revision 16.
- Android emulator 36.3.10.0, build 14472402, headless, no snapshots,
  `-gpu swiftshader_indirect`, two virtual CPUs and 2 GiB RAM.
- API 30 archive obtained from Google's SDK repository:
  `https://dl.google.com/android/repository/sys-img/google_apis/x86_64-30_r16.zip`;
  SHA-1 matched repository manifest `6ae21030eaadc041078444d3798e4b399f3e787d`.
  System image and all AVD data were placed under `/tmp`; existing AVDs were not run.

Both auth suites passed. Public suite results and remaining integration limitations
are recorded in [the finish handoff](../FINISH-HANDOFF.md). This evidence covers
empty-to-downloaded production delivery, not the complete V1 acceptance matrix.

## Current-engine validation — 2026-10-03

On disposable `ParavoidReview36` / `emulator-5596`, API 36.1 x86_64, with production
runtime source at `8ac79eb` and the refreshed harness in this change:

- `public_bootstrap.py --serial emulator-5596 --restart-controls` passed signed
  download, durable explicit preferences, manual discovery with background checks
  disabled, cancelled confirmation and confirmed offline activation.
- `public_bootstrap.py --serial emulator-5596 --persistence-crash` passed all five
  retry and five cancellation write/sync/rename deaths. It preserved the active
  payload PID/archive and security/selection records. Owner/caller recovery is
  deliberately cold; live Binder observer reconnection is a separate scenario.
- Thirteen Python helper/safety/routing tests passed. The JDWP gate compiles with
  `javac --add-modules jdk.jdi` and selects the engine's actual phase/attempt using
  the named Properties variable (ART argument slots differ from host JDI).

Logs: `/tmp/paravoid-item2-build.log`, `/tmp/paravoid-item2-public.log`,
`/tmp/paravoid-item2-persistence.log`. Scheduled retry replacement, refreshed
HTTPS/publication/ENOSPC runners, API 30 and physical ARM64 require separate current
runs. The September passing reports do not close those current-engine gates.
