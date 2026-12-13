package com.lelloman.paravoidandroid.runtime.lifecycle;

import com.lelloman.paravoidandroid.contract.*;
import com.lelloman.paravoidandroid.contract.ContractException.Code;
import com.lelloman.paravoidandroid.contract.Protocol.*;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Disk-only v1 lifecycle. Caller supplies installed policy, process identity and mandatory authentication. */
public final class RuntimeLifecycle implements Lifecycle {
    /** Android adapter must use boot-wide elapsed realtime, not per-process uptime or wall time as boot identity. */
    public interface Clock {
        long unixSeconds(); long elapsedSeconds(); String bootId();
    }
    private static final Map<Path, Lease> PROCESS_HANDLES = new HashMap<>();
    private final Path root;
    private final AdmissionStore admission;
    private final GenerationStore generations;
    private final boolean mainProcess;
    private final ShellPolicy policy;
    private final InstalledStateSource installed;
    private final java.util.function.LongSupplier usableSpace;
    private final AtomicRecord.Fault publicationFault;
    private final StartupExits exits;
    private final Clock clock;

    /** Opens established state. Missing/damaged state never triggers initialization. Use Android no-backup storage. */
    public RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess) throws ContractException {
        this(root, policy, device, verifier, clock, mainProcess, null);
    }
    public RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess, InstalledStateSource installed) throws ContractException {
        this(root, policy, device, verifier, clock, mainProcess, installed, StartupExits.NONE);
    }
    /** {@code exits} tells starts killed from outside apart from failed ones during a trial. */
    public RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess, InstalledStateSource installed, StartupExits exits) throws ContractException {
        this(root, policy, device, verifier, clock, mainProcess, installed, root::getUsableSpace, boundary -> {}, exits);
    }
    /** Package-private disk-capacity seam for host fault tests, never a shell configuration option. */
    RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess, InstalledStateSource installed,
            java.util.function.LongSupplier usableSpace) throws ContractException {
        this(root, policy, device, verifier, clock, mainProcess, installed, usableSpace, boundary -> {});
    }
    /** Host-only fault seam for pending-journal durability boundaries; public paths always use a no-op. */
    RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess, InstalledStateSource installed,
            java.util.function.LongSupplier usableSpace, AtomicRecord.Fault publicationFault) throws ContractException {
        this(root, policy, device, verifier, clock, mainProcess, installed, usableSpace, publicationFault, StartupExits.NONE);
    }
    private RuntimeLifecycle(File root, ShellPolicy policy, RequestScope device, VpkVerifier verifier,
            Clock clock, boolean mainProcess, InstalledStateSource installed,
            java.util.function.LongSupplier usableSpace, AtomicRecord.Fault publicationFault,
            StartupExits exits) throws ContractException {
        this.exits = Objects.requireNonNull(exits);
        this.clock = Objects.requireNonNull(clock);
        this.root = root.toPath().toAbsolutePath().normalize(); this.mainProcess = mainProcess;
        this.policy = policy; this.installed = installed;
        this.usableSpace = Objects.requireNonNull(usableSpace);
        this.publicationFault = Objects.requireNonNull(publicationFault);
        if (installed == null && policy.contractDescriptor().length != 0) {
            Object descriptor = StrictJson.parse(policy.contractDescriptor(), InstalledPolicyCodec.MAX_BYTES);
            if (descriptor instanceof Map && InstalledPolicyCodec.PROFILE.equals(((Map<?,?>)descriptor).get("profile")))
                throw new ContractException(Code.INCOMPATIBLE, "Complete APK lifecycle requires installed-state authority");
        }
        admission = new AdmissionStore(this.root, policy, new AdmissionStore.Clock() {
            public long unixSeconds() { return clock.unixSeconds(); }
            public long elapsedSeconds() { return clock.elapsedSeconds(); }
            public String bootId() { return clock.bootId(); }
        }, installed);
        generations = new GenerationStore(this.root, policy, device, verifier);
    }

    /** Explicit first-install operation; fails if any store directory already exists, even partially. */
    public void initializeNew() throws ContractException {
        try { StoreBootstrap.open(root, policy.applicationId, true, boundary -> {}); }
        catch (IOException e) { throw fail(Code.IO); }
    }
    /** Serialized first-install recovery; damaged/missing established state never resets replay history. */
    public void openOrInitialize() throws ContractException {
        try { StoreBootstrap.open(root, policy.applicationId, false, boundary -> {}); }
        catch (IOException e) { throw fail(Code.CORRUPT_STATE); }
    }
    @Override public void setCredentialScope(CredentialScope scope) throws ContractException { admission.setCredentialScope(scope); }
    /**
     * Head observation records replay knowledge (it raises the payload floor), so an embedded-bootstrap
     * shell refuses it, like update writes, until the installed contract has bootstrapped: a head seen
     * before the first launch must not lift the floor above the shell's own embedded payload.
     */
    @Override public AdmissionResult observeHead(VerifiedHead head, CredentialScope scope) throws ContractException {
        requireBootstrapped();
        return admission.observeHead(head, scope);
    }
    @Override public ExpectedArchive deltaBaseIdentity() throws ContractException {
        return selection(SelectionJournal::deltaBaseIdentity);
    }
    /**
     * Records that a release compatible with the installed shell contract was acquired, so update writes
     * may start. Only {@link #acquireForProcess} calls it, after loading verified the generation.
     */
    private void markBootstrapped() throws ContractException {
        if (policy.bootstrap != Bootstrap.EMBEDDED || bootstrappedForInstalledContract()) return;
        try {
            writeMarker(BOOTSTRAP_MARKER, policy.shellContractId);
            Files.deleteIfExists(root.resolve(SUPERSEDED_MARKER));
        } catch (IOException failure) { throw fail(Code.IO); }
    }
    private void writeMarker(String name, String text) throws IOException {
        Path temporary = Files.createTempFile(root, "marker-", ".tmp");
        try {
            Files.write(temporary, text.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            Files.move(temporary, root.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
    }
    private String[] readMarker(String name) {
        try {
            Path marker = root.resolve(name);
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 256) return null;
            return new String(Files.readAllBytes(marker), java.nio.charset.StandardCharsets.US_ASCII).split("\n", -1);
        } catch (IOException unreadable) { return null; }
    }
    private boolean bootstrappedForInstalledContract() {
        String[] marker = readMarker(BOOTSTRAP_MARKER);
        return marker != null && marker.length == 1 && policy.shellContractId.equals(marker[0]);
    }
    /**
     * The installed shell's embedded payload was refused because it is below the payload floor (a newer
     * release was admitted or observed earlier, possibly under a previous shell contract). Nothing older
     * than the floor may run, so this shell can only start a release delivered for its contract: update
     * checks and writers are allowed before bootstrap. Returns {embedded version, floor} or null.
     */
    private long[] supersededEmbedded() {
        String[] marker = readMarker(SUPERSEDED_MARKER);
        if (marker == null || marker.length != 3 || !policy.shellContractId.equals(marker[0])) return null;
        try {
            long embedded = Long.parseLong(marker[1]), floor = Long.parseLong(marker[2]);
            return embedded >= 0 && floor > embedded ? new long[] {embedded, floor} : null;
        } catch (NumberFormatException damaged) { return null; }
    }
    /**
     * Plain-language reason why this shell's embedded payload cannot run, or null. Shells record it so
     * recovery shows it instead of the replay refusal, and explains that an update is needed.
     */
    public String embeddedSupersededReport() {
        if (policy.bootstrap != Bootstrap.EMBEDDED || bootstrappedForInstalledContract()) return null;
        long[] superseded = supersededEmbedded();
        return superseded == null ? null : "The app's built-in payload (version " + superseded[0]
            + ") is older than version " + superseded[1] + ", which this device already accepted, so it cannot run.";
    }
    /**
     * An embedded-bootstrap shell installs its first release for a contract from its own APK, in the
     * main process at launch. Until that happened, update writers (the update process after
     * MY_PACKAGE_REPLACED or boot) must not hold the update space: a download keeps it for the whole
     * transfer, which would block or fail that launch. Update checks must not observe heads either: an
     * observed head raises the payload floor, possibly above the embedded payload, which then can never
     * start. They get UNAVAILABLE and retry later. Two states are already in recovery and need a
     * delivered release: a quarantined selected generation, and an embedded payload refused by the
     * floor (recorded by {@link #stageEmbedded}); there authenticated checks and repair are allowed.
     */
    private void requireBootstrapped() throws ContractException {
        if (policy.bootstrap != Bootstrap.EMBEDDED || bootstrappedForInstalledContract()) return;
        LifecycleSnapshot state = selection(j -> j.snapshot(0));
        if (state.availability == Availability.RECOVERY && state.active != null) return;
        // The embedded payload was refused by the floor: only a delivered release can start this shell.
        if (supersededEmbedded() != null) return;
        throw fail(Code.UNAVAILABLE);
    }
    static final String BOOTSTRAP_MARKER = "bootstrapped-contract";
    static final String SUPERSEDED_MARKER = "embedded-superseded";
    @Override public StageResult stageDownloaded(File archive, AdmissionId id) throws ContractException {
        requireBootstrapped();
        ExpectedArchive expected = admission.resolve(id);
        // Direct callers already own a source archive: only the private copy and
        // materialization remain. Delivery instead holds its reservation across HTTP.
        try (SpaceAdmission.Claim claim = reserveSpace(expected.archiveSize, 2)) {
            return stageReserved(archive, id, expected);
        }
    }
    @Override public DownloadReservation reserveDownload(AdmissionId id) throws ContractException {
        requireBootstrapped();
        ExpectedArchive expected = admission.resolve(id);
        SpaceAdmission.Claim claim = reserveSpace(expected.archiveSize, 3);
        try {
            if (!expected.equals(admission.resolve(id))) throw fail(Code.STALE_ADMISSION);
            return new DownloadReservation() {
                private boolean staged;
                private DeltaBase base;
                @Override public DeltaBase openDeltaBase(String hash) throws ContractException {
                    claim.check();
                    if (staged || base != null) throw fail(Code.UNAVAILABLE);
                    if (hash == null || !hash.matches("[0-9a-f]{64}")) throw fail(Code.MALFORMED);
                    base = selection(j -> {
                        SelectionJournal.Generation generation = j.deltaBase(hash);
                        if (generation == null) return null;
                        Path path = root.resolve("generations").resolve(generation.directory).resolve("archive.vpk");
                        // Open while cleanup/selection is excluded. On Android/Linux this descriptor
                        // remains valid after unlink; it is not a process execution lease.
                        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(path,
                            StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                        return new DeltaBase() {
                            public ExpectedArchive identity() { return generation.identity; }
                            public int read(long position, byte[] bytes, int offset, int length) throws IOException {
                                if (position < 0) throw new IOException("Invalid base position");
                                return channel.read(java.nio.ByteBuffer.wrap(bytes, offset, length), position);
                            }
                            public void close() throws IOException { channel.close(); }
                        };
                    });
                    return base;
                }
                @Override public StageResult stage(File archive) throws ContractException {
                    claim.check();
                    if (staged) throw fail(Code.UNAVAILABLE);
                    staged = true;
                    if (!expected.equals(admission.resolve(id))) throw fail(Code.STALE_ADMISSION);
                    return stageReserved(archive, id, expected);
                }
                @Override public void close() throws ContractException {
                    try { if (base != null) base.close(); }
                    catch (IOException failure) { throw fail(Code.IO); }
                    finally { claim.close(); }
                }
            };
        } catch (ContractException | RuntimeException failure) {
            try { claim.close(); } catch (ContractException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }
    private SpaceAdmission.Claim reserveSpace(long size, int copies) throws ContractException {
        return reserveSpace(size, copies, 0);
    }
    private SpaceAdmission.Claim reserveSpace(long size, int copies, long waitMillis) throws ContractException {
        long required = SpaceAdmission.required(size, copies);
        SpaceAdmission.Claim claim = waitMillis > 0 ? SpaceAdmission.acquire(root, waitMillis) : SpaceAdmission.acquire(root);
        try {
            // Only a new space owner can reap a prior process's embedded input.
            // Public cleanup() must not touch an input being copied during a reservation.
            try { Files.deleteIfExists(root.resolve("embedded-source.vpk")); }
            catch (IOException failure) { throw fail(Code.IO); }
            cleanup(); // Only abandoned preparation and unprotected/unleased history.
            if (usableSpace.getAsLong() < required) throw fail(Code.INSUFFICIENT_STORAGE);
            return claim;
        } catch (ContractException | RuntimeException failure) {
            try { claim.close(); } catch (ContractException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }
    private StageResult stageReserved(File archive, AdmissionId id, ExpectedArchive expected) throws ContractException {
        cleanup();
        return preparation(() -> {
            cleanAbandonedStaging();
            GenerationStore.Prepared prepared = generations.prepare(archive, expected);
            return admission.authorizePublication(id, current -> {
                if (!expected.equals(current)) throw fail(Code.STALE_ADMISSION);
                SelectionJournal.Generation published = generations.publish(prepared);
                return new SelectionJournal(root, publicationFault).pending(published, prepared.release.shellContractId);
            });
        });
    }
    @Override public StageResult stageEmbedded(File archive) throws ContractException {
        final long size;
        try { size = Files.size(archive.toPath()); }
        catch (IOException failure) { throw fail(Code.IO); }
        try (SpaceAdmission.Claim claim = reserveSpace(size, 2)) {
            return stageEmbeddedReserved(archive);
        }
    }
    /** Shell adapter reserves before copying the embedded APK entry to private temporary storage. */
    public EmbeddedReservation reserveEmbedded(long archiveSize) throws ContractException {
        return new EmbeddedReservation(reserveSpace(archiveSize, 3), archiveSize);
    }
    /**
     * Startup variant: waits up to {@code waitMillis} for another writer (typically the update process
     * reconciling after an APK replacement) instead of failing immediately with UNAVAILABLE.
     */
    public EmbeddedReservation reserveEmbedded(long archiveSize, long waitMillis) throws ContractException {
        return new EmbeddedReservation(reserveSpace(archiveSize, 3, waitMillis), archiveSize);
    }
    /**
     * Waits up to {@code waitMillis} until no writer holds the update space, then releases it at once.
     * Returns false on timeout. Startup uses it so a release staged by another process is seen before
     * deciding to stage the embedded payload. It performs no cleanup and never touches staged state.
     */
    public boolean awaitIdleWriters(long waitMillis) throws ContractException {
        SpaceAdmission.Claim claim;
        try { claim = SpaceAdmission.acquire(root, waitMillis); }
        catch (ContractException busy) { if (busy.code == Code.UNAVAILABLE) return false; throw busy; }
        claim.close();
        return true;
    }
    public final class EmbeddedReservation implements AutoCloseable {
        private final SpaceAdmission.Claim claim;
        private final long size;
        private final Path source = root.resolve("embedded-source.vpk");
        private boolean staged, closed;
        private EmbeddedReservation(SpaceAdmission.Claim claim, long size) { this.claim = claim; this.size = size; }
        public File sourceFile() throws ContractException { claim.check(); return source.toFile(); }
        public StageResult stage() throws ContractException {
            claim.check();
            if (staged) throw fail(Code.UNAVAILABLE);
            staged = true;
            try { if (Files.size(source) != size) throw fail(Code.INTEGRITY); }
            catch (IOException failure) { throw fail(Code.IO); }
            return stageEmbeddedReserved(source.toFile());
        }
        public void close() throws ContractException {
            if (closed) return;
            claim.check();
            try { Files.deleteIfExists(source); }
            catch (IOException failure) { throw fail(Code.IO); }
            finally { closed = true; claim.close(); }
        }
    }
    private StageResult stageEmbeddedReserved(File archive) throws ContractException {
        long[] refused = {-1};
        try {
            return preparation(() -> {
                cleanAbandonedStaging();
                GenerationStore.Prepared prepared = generations.prepare(archive, null);
                // Admission commits first. A publication interruption preserves floors and supports identical retry.
                try {
                    return admission.authorizeEmbedded(prepared.release,
                        identity -> new SelectionJournal(root).pending(generations.publish(prepared), prepared.release.shellContractId));
                } catch (ContractException failure) {
                    if (failure.code == Code.REPLAY) refused[0] = prepared.release.identity.payloadVersion;
                    throw failure;
                }
            });
        } catch (ContractException failure) {
            // Below the floor: never staged, selection and replay state unchanged. Remember it so update
            // checks and writers may fetch a release for this contract before bootstrap.
            if (refused[0] >= 0 && policy.bootstrap == Bootstrap.EMBEDDED && !bootstrappedForInstalledContract()) {
                try {
                    long floor = admission.payloadFloor();
                    if (floor > refused[0]) writeMarker(SUPERSEDED_MARKER, policy.shellContractId + "\n" + refused[0] + "\n" + floor);
                } catch (ContractException | IOException unrecorded) { failure.addSuppressed(unrecorded); }
            }
            throw failure;
        }
    }
    @Override public LifecycleSnapshot snapshot() throws ContractException {
        long bytes = storageBytes();
        return selection(j -> j.snapshot(bytes, policy.shellContractId, policy.trust.minimumPayloadVersion,
            generation -> GenerationStore.unrecordedContract(root, generation)));
    }
    /**
     * Whether this process's generation was admitted by its verification stamp (unchanged files of a
     * generation verified completely before) rather than by complete verification. Diagnostic only.
     */
    public static boolean checkedByStamp(GenerationLease lease) {
        return lease instanceof Lease && ((Lease) lease).loaded.stamped;
    }
    @Override public GenerationLease acquireForProcess() throws ContractException {
        InstalledStateSource.Snapshot current = currentInstalled();
        synchronized (PROCESS_HANDLES) {
            Lease existing = PROCESS_HANDLES.get(root);
            if (existing != null) {
                if (!policy.shellContractId.equals(existing.release().shellContractId)) throw fail(Code.INCOMPATIBLE);
                existing.beforeUserCode(); return existing;
            }
            SelectionJournal.Attempt attempt = startAttempt();
            // Staging may supersede a candidate while its bytes are verified. Bound local retries, never load stale paths.
            for (int retry = 0; retry < 3; retry++) {
                SelectionJournal.Generation candidate = selection(SelectionJournal::candidate);
                GenerationStore.Loaded loaded;
                try { loaded = generations.load(candidate); }
                catch (ContractException rejected) {
                    selection(j -> {
                        j.rejectedBytes(candidate, rejected.code);
                        return null;
                    });
                    throw rejected;
                }
                try {
                    SelectionJournal.Generation acquired = selection(j -> {
                        if (current != null && !installed.isCurrent(current)) throw fail(Code.CREDENTIAL_CHANGED);
                        return j.acquire(candidate, attempt);
                    });
                    Lease handle = new Lease(acquired, loaded); PROCESS_HANDLES.put(root, handle);
                    markBootstrapped(); return handle;
                } catch (ContractException changed) {
                    if (changed.code != Code.UNAVAILABLE) throw changed;
                }
            }
            throw fail(Code.UNAVAILABLE);
        }
    }
    /** Platform queries stay outside the selection lock; the journal applies the evidence only to that exact attempt. */
    private SelectionJournal.Attempt startAttempt() throws ContractException {
        long[] previous = selection(SelectionJournal::previousAttempt);
        StartupExits.Exit exit = null;
        if (previous != null) {
            try { exit = exits.exit((int) previous[0], previous[1]); }
            catch (RuntimeException unavailable) { exit = StartupExits.Exit.UNKNOWN; }
        }
        return new SelectionJournal.Attempt(exits.currentPid(), exits.currentMillis(),
            previous == null ? 0 : (int) previous[0], previous == null ? 0 : previous[1], exit);
    }
    /**
     * Why the selected generation is quarantined, in plain language (null when it is not). Shells
     * record it so recovery shows the original reason rather than a later consequence.
     */
    public String quarantineReport() throws ContractException {
        return selection(SelectionJournal::quarantineReport);
    }
    @Override public void retryQuarantined(ExpectedArchive release) throws ContractException {
        InstalledStateSource.Snapshot current = currentInstalled();
        SelectionJournal.Generation candidate = selection(j -> j.selectedForRetry(release));
        // An intact retry is explicit and verified completely; corruption must be repaired with verified bytes.
        generations.load(candidate, false);
        selection(j -> {
            if (current != null && !installed.isCurrent(current)) throw fail(Code.CREDENTIAL_CHANGED);
            j.retry(candidate); return null;
        });
    }
    /**
     * Explicit, user-confirmed relaunch of a retained previous generation (never automatic recovery).
     * The bytes are verified completely, as when they were staged: signature, archive and component
     * digests, installed contract, device scope and installed minimum version; a refusal changes nothing. The
     * generation then becomes pending and is selected only by a coordinated cold start with no
     * process left on the current one, with a normal trial (a failed start quarantines it). Replay
     * floors and admission history are not touched.
     */
    @Override public void relaunchRetained(ExpectedArchive release) throws ContractException {
        Objects.requireNonNull(release);
        InstalledStateSource.Snapshot current = currentInstalled();
        SelectionJournal.Generation candidate = selection(j ->
            j.retainedForRelaunch(release, policy.shellContractId, policy.trust.minimumPayloadVersion));
        generations.load(candidate, false);
        selection(j -> {
            if (current != null && !installed.isCurrent(current)) throw fail(Code.CREDENTIAL_CHANGED);
            j.relaunch(candidate); return null;
        });
    }
    /** Explicit user action. The generation it protected stays only if the retention count keeps it. */
    @Override public void clearRollbackHold() throws ContractException {
        selection(j -> { j.clearHold(); return null; });
        cleanup();
    }
    @Override public void setRetainedPrevious(int count) throws ContractException {
        selection(j -> { j.retain(count); return null; });
        cleanup();
    }

    /** Optional-history cleanup, with atomic removal from the loading namespace before slow deletion. */
    public void cleanup() throws ContractException {
        preparation(() -> {
            cleanAbandonedStaging();
            List<Path> candidates;
            try (java.util.stream.Stream<Path> entries = Files.list(root.resolve("generations"))) {
                candidates = entries.collect(java.util.stream.Collectors.toList());
            }
            for (Path candidate : candidates) selection(j -> {
                String name = candidate.getFileName().toString();
                if (!name.matches("[A-Za-z0-9_-]{1,128}") || j.protectedDirectories().contains(name)) return null;
                ProcessLocks.ifUnleased(root.resolve("lease-" + name), () -> {
                    Files.setPosixFilePermissions(candidate, PosixFilePermissions.fromString("rwx------"));
                    Files.move(candidate, root.resolve("trash").resolve(name), StandardCopyOption.ATOMIC_MOVE);
                    AtomicRecord.syncDirectory(root.resolve("generations")); AtomicRecord.syncDirectory(root.resolve("trash"));
                    return null;
                });
                return null;
            });
            deleteChildren(root.resolve("trash"));
            generations.forgetRemoved(); return null;
        });
    }
    private void cleanAbandonedStaging() throws IOException { deleteChildren(root.resolve("staging")); }
    private static void deleteChildren(Path directory) throws IOException {
        // Preparation OS lock proves no writer remains. No PID, age or timeout inference.
        try (java.util.stream.Stream<Path> children = Files.list(directory)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                try (java.util.stream.Stream<Path> tree = Files.walk(child)) {
                    List<Path> entries = tree.collect(java.util.stream.Collectors.toList());
                    for (Path path : entries) if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
                    Collections.reverse(entries);
                    for (Path path : entries) Files.delete(path);
                }
            }
        }
        AtomicRecord.syncDirectory(directory);
    }
    private long storageBytes() throws ContractException {
        try (java.util.stream.Stream<Path> tree = Files.walk(root)) {
            long total = 0;
            for (Path path : (Iterable<Path>) tree::iterator) {
                try { if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) total += Files.size(path); }
                catch (NoSuchFileException concurrentCleanup) { /* Snapshot only, never an admission decision. */ }
            }
            return total;
        } catch (IOException | UncheckedIOException e) { throw fail(Code.IO); }
    }
    private interface Work<T> { T run() throws ContractException, IOException; }
    private interface JournalWork<T> { T run(SelectionJournal journal) throws ContractException, IOException; }
    private <T> T selection(JournalWork<T> work) throws ContractException {
        return lock(false, () -> work.run(new SelectionJournal(root)));
    }
    private <T> T preparation(Work<T> work) throws ContractException { return lock(true, work); }
    private <T> T lock(boolean preparation, Work<T> work) throws ContractException {
        ContractException[] problem = new ContractException[1];
        ProcessLocks.Operation<T> operation = () -> {
            try { return work.run(); } catch (ContractException e) { problem[0] = e; return null; }
        };
        try {
            T value = preparation ? ProcessLocks.preparation(root.resolve("prepare.lock"), operation)
                : ProcessLocks.selection(root.resolve("selection.lock"), operation);
            if (problem[0] != null) throw problem[0];
            return value;
        } catch (IOException e) { throw fail(Code.IO); }
    }
    private final class Lease implements GenerationLease {
        private final SelectionJournal.Generation generation;
        private final GenerationStore.Loaded loaded;
        private boolean applicationCreated;
        Lease(SelectionJournal.Generation generation, GenerationStore.Loaded loaded) { this.generation = generation; this.loaded = loaded; }
        public VerifiedRelease release() { return loaded.release; }
        public GenerationFiles files() { return loaded.files; }
        public void beforeUserCode() throws ContractException {
            InstalledStateSource.Snapshot current = currentInstalled();
            selection(j -> {
                if (current != null && !installed.isCurrent(current)) throw fail(Code.CREDENTIAL_CHANGED);
                j.checkEntry(generation); return null;
            }); // Trial already durable before paths were returned.
        }
        public synchronized void applicationCreated() throws ContractException {
            selection(j -> { j.applicationCreated(generation); return null; }); applicationCreated = true;
        }
        public synchronized void firstFrameRendered() throws ContractException {
            if (!mainProcess || !applicationCreated) throw fail(Code.UNAVAILABLE);
            long seconds = Math.max(0, clock.unixSeconds());
            selection(j -> { j.healthy(generation, seconds); return null; });
        }
        public void startupFailed(Code safeReason) throws ContractException {
            selection(j -> { j.failed(generation, Objects.requireNonNull(safeReason)); return null; });
        }
    }
    private InstalledStateSource.Snapshot currentInstalled() throws ContractException {
        if (installed == null) return null;
        InstalledStateSource.Snapshot current = installed.read();
        if (current == null || !policy.applicationId.equals(current.policy.applicationId)
                || !policy.shellContractId.equals(current.policy.shellContractId)) throw fail(Code.INCOMPATIBLE);
        return current;
    }
    private static ContractException fail(Code code) { return new ContractException(code, "Runtime lifecycle: " + code.name()); }
}
