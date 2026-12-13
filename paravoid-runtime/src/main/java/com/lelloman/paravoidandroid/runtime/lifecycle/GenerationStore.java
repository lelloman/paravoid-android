package com.lelloman.paravoidandroid.runtime.lifecycle;

import com.lelloman.paravoidandroid.contract.*;
import com.lelloman.paravoidandroid.contract.ContractException.Code;
import com.lelloman.paravoidandroid.contract.Protocol.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.zip.*;

/**
 * Materializes only inventory already authenticated by the mandatory shared VPK verifier. A
 * generation is verified completely when it is staged; later process starts check a
 * {@link GenerationStamp} instead, and verify completely again whenever the stamp does not match.
 */
final class GenerationStore {
    static final class Prepared {
        final Path directory; final VerifiedRelease release;
        Prepared(Path directory, VerifiedRelease release) { this.directory = directory; this.release = release; }
    }
    static final class Loaded {
        final VerifiedRelease release; final GenerationFiles files;
        /** True when a matching stamp stood in for complete verification of the archive and components. */
        final boolean stamped;
        Loaded(VerifiedRelease release, GenerationFiles files, boolean stamped) {
            this.release = release; this.files = files; this.stamped = stamped;
        }
    }
    private final Path root;
    private final ShellPolicy policy;
    private final RequestScope device;
    private final VpkVerifier verifier;
    private final String fingerprint;
    GenerationStore(Path root, ShellPolicy policy, RequestScope device, VpkVerifier verifier) {
        this.root = root; this.policy = policy; this.device = device; this.verifier = Objects.requireNonNull(verifier);
        fingerprint = GenerationStamp.fingerprint(policy, device);
    }
    Prepared prepare(File source, ExpectedArchive expected) throws ContractException {
        ProcessLocks.requireOutsideSelection();
        Path staging = null;
        try {
            // Recheck actual capacity under preparation: the update reservation cannot
            // prevent unrelated apps from consuming disk space. No selection lock is held.
            long sourceSize = expected == null ? Files.size(source.toPath()) : expected.archiveSize;
            long required = Math.addExact(Math.multiplyExact(sourceSize, 2), 64L * 1024 * 1024);
            if (sourceSize < 1 || sourceSize > Protocol.MAX_ARCHIVE_BYTES) throw fail(Code.LIMIT_EXCEEDED);
            if (root.toFile().getUsableSpace() < required) throw fail(Code.INSUFFICIENT_STORAGE);
            staging = Files.createTempDirectory(root.resolve("staging"), "generation-");
            Path archive = staging.resolve("archive.vpk");
            try (InputStream input = Files.newInputStream(source.toPath())) {
                copy(input, archive, sourceSize, expected == null ? null : expected.archiveSha256);
            }
            VerifiedRelease release = expected == null
                ? verifier.verifyEmbedded(archive.toFile(), policy, device)
                : verifier.verifyDownloaded(archive.toFile(), policy, device, expected);
            if (expected != null && !expected.equals(release.identity)) throw fail(Code.INTEGRITY);
            long materialized = 0;
            for (InventoryEntry entry : release.inventory) {
                materialized = Math.addExact(materialized, entry.size);
                // The verified outer VPK is STORED. Nested APK/JAR entries are not
                // extracted here, so materialized outer inventory cannot exceed it.
                if (entry.size < 0 || materialized > sourceSize) throw fail(Code.LIMIT_EXCEEDED);
            }
            if (root.toFile().getUsableSpace() < materialized + 64L * 1024 * 1024)
                throw fail(Code.INSUFFICIENT_STORAGE);
            Path components = Files.createDirectory(staging.resolve("components"));
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                for (InventoryEntry entry : release.inventory) {
                    Path target = component(components, entry.path);
                    Files.createDirectories(target.getParent());
                    ZipEntry zipped = zip.getEntry(entry.path);
                    if (zipped == null) throw fail(Code.INTEGRITY);
                    try (InputStream input = zip.getInputStream(zipped)) { copy(input, target, entry.size, entry.sha256); }
                }
            }
            try (java.util.stream.Stream<Path> paths = Files.walk(staging)) {
                for (Path directory : (Iterable<Path>) paths.filter(Files::isDirectory).sorted(Comparator.reverseOrder())::iterator) {
                    // Renaming across parents needs write permission on the moved directory.
                    if (!directory.equals(staging)) Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
                    AtomicRecord.syncDirectory(directory);
                }
            }
            AtomicRecord.syncDirectory(root.resolve("staging"));
            return new Prepared(staging, release);
        } catch (IOException | ArithmeticException e) { throw fail(Code.IO); }
    }
    SelectionJournal.Generation publish(Prepared prepared) throws IOException {
        ProcessLocks.requireSelection();
        String name = UUID.randomUUID().toString();
        Path destination = root.resolve("generations").resolve(name);
        Files.move(prepared.directory, destination, StandardCopyOption.ATOMIC_MOVE);
        Files.setPosixFilePermissions(destination, PosixFilePermissions.fromString("r-x------"));
        AtomicRecord.syncDirectory(destination);
        AtomicRecord.syncDirectory(destination.getParent()); AtomicRecord.syncDirectory(root.resolve("staging"));
        // Verified completely by prepare(); later starts of this generation check the stamp.
        remember(destination, name, prepared.release);
        return new SelectionJournal.Generation(name, prepared.release.identity);
    }
    /** A process start: a matching stamp replaces complete verification. */
    Loaded load(SelectionJournal.Generation generation) throws ContractException { return load(generation, true); }
    /**
     * Verifies a retained generation before a process loads it. With {@code stamped}, a stamp
     * recorded after complete verification, re-authenticated release envelope and unchanged file
     * metadata stand in for hashing the archive and components; anything else, including a missing
     * stamp (older generations), verifies completely and then records a new stamp. A complete
     * verification failure removes the stamp and keeps its error code.
     */
    Loaded load(SelectionJournal.Generation generation, boolean stamped) throws ContractException {
        ProcessLocks.requireOutsideSelection();
        Path directory = root.resolve("generations").resolve(generation.directory);
        if (stamped) {
            Loaded quick = stamped(generation, directory);
            if (quick != null) return quick;
        }
        Loaded loaded;
        try { loaded = verified(generation, directory); }
        catch (ContractException failure) { forget(generation.directory); throw failure; }
        remember(directory, generation.directory, loaded.release);
        return loaded;
    }
    private Loaded stamped(SelectionJournal.Generation generation, Path directory) {
        try {
            Path record = GenerationStamp.path(root, generation.directory);
            if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) return null;
            GenerationStamp stamp = GenerationStamp.decode(new AtomicRecord(record).read());
            if (!stamp.directory.equals(generation.directory) || !stamp.identity.equals(generation.identity)
                    || !stamp.policy.equals(fingerprint)) return null;
            VerifiedRelease release = verifier.verifyRetainedEnvelope(stamp.envelope(), policy, device, generation.identity);
            if (release == null || !generation.identity.equals(release.identity)) return null;
            GenerationStamp current = GenerationStamp.capture(directory, generation.directory, release, fingerprint);
            if (current == null || !stamp.matches(current, release)) return null;
            return new Loaded(release, files(directory, release), true);
        } catch (IOException | ContractException | RuntimeException mismatch) {
            // Not proof of damage: complete verification decides, with its own error code.
            return null;
        }
    }
    /** Best effort: without a stamp the next start verifies completely again. */
    private void remember(Path directory, String name, VerifiedRelease release) {
        try {
            GenerationStamp stamp = GenerationStamp.capture(directory, name, release, fingerprint);
            if (stamp == null) return;
            byte[] bytes = stamp.encode();
            if (bytes.length <= AtomicRecord.MAX_BYTES) new AtomicRecord(GenerationStamp.path(root, name)).write(bytes);
        } catch (IOException | RuntimeException unavailable) { forget(name); }
    }
    private void forget(String name) {
        try { Files.deleteIfExists(GenerationStamp.path(root, name)); }
        catch (IOException | RuntimeException ignored) { /* A stale stamp never matches changed files. */ }
    }
    /** Removes stamps of generations no longer on disk. Caller holds the preparation lock. */
    void forgetRemoved() throws IOException {
        try (java.util.stream.Stream<Path> entries = Files.list(root)) {
            for (Path path : (Iterable<Path>) entries::iterator) {
                String name = path.getFileName().toString();
                if (!name.startsWith(GenerationStamp.PREFIX)) continue;
                String directory = name.substring(GenerationStamp.PREFIX.length());
                if (!Files.isDirectory(root.resolve("generations").resolve(directory), LinkOption.NOFOLLOW_LINKS))
                    Files.deleteIfExists(path);
            }
        }
    }
    private Loaded verified(SelectionJournal.Generation generation, Path directory) throws ContractException {
        Path archive = directory.resolve("archive.vpk");
        try {
            immutable(archive);
            VerifiedRelease release = verifier.verifyRetained(archive.toFile(), policy, device, generation.identity);
            if (!generation.identity.equals(release.identity)) throw fail(Code.INTEGRITY);
            Path components = directory.resolve("components");
            for (InventoryEntry entry : release.inventory) verify(component(components, entry.path), entry.size, entry.sha256);
            return new Loaded(release, files(directory, release), false);
        } catch (IOException e) { throw fail(Code.INTEGRITY); }
    }
    private GenerationFiles files(Path directory, VerifiedRelease release) throws ContractException {
        Path components = directory.resolve("components");
        Set<String> inventory = new HashSet<>();
        for (InventoryEntry entry : release.inventory) inventory.add(entry.path);
        List<File> dex = new ArrayList<>();
        if (!inventory.contains("code/classes.dex") || !inventory.contains("resources.apk")
                || !inventory.contains("java-resources.jar")) throw fail(Code.INTEGRITY);
        dex.add(components.resolve("code/classes.dex").toFile());
        for (int n = 2; inventory.contains("code/classes" + n + ".dex"); n++)
            dex.add(components.resolve("code/classes" + n + ".dex").toFile());
        File nativeDirectory = null;
        if (!release.abis.isEmpty()) {
            for (String abi : device.abis) if (release.abis.contains(abi)) {
                nativeDirectory = components.resolve("native").resolve(abi).toFile(); break;
            }
            if (nativeDirectory == null || !nativeDirectory.isDirectory()) throw fail(Code.INCOMPATIBLE);
        }
        return new GenerationFiles(dex, components.resolve("resources.apk").toFile(),
            components.resolve("java-resources.jar").toFile(), nativeDirectory);
    }
    private static final Map<String, String> UNRECORDED = new HashMap<>();
    /**
     * Display-only: the shell contract named in a retained archive's release envelope, for generations
     * stored before the journal recorded contracts. The signature is not checked here; a relaunch
     * verifies the archive completely. Null when unreadable. Cached per process.
     */
    static String unrecordedContract(Path root, SelectionJournal.Generation generation) {
        String key = generation.directory + ":" + generation.identity.archiveSha256;
        synchronized (UNRECORDED) {
            if (UNRECORDED.containsKey(key)) return UNRECORDED.get(key);
        }
        String contract = null;
        Path archive = root.resolve("generations").resolve(generation.directory).resolve("archive.vpk");
        if (Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                ZipEntry entry = zip.getEntry("release.json");
                if (entry != null && entry.getSize() > 0 && entry.getSize() <= Protocol.MAX_RELEASE_BYTES) {
                    byte[] envelope;
                    try (InputStream input = zip.getInputStream(entry)) { envelope = readBounded(input, Protocol.MAX_RELEASE_BYTES); }
                    Object outer = StrictJson.parse(envelope, Protocol.MAX_RELEASE_BYTES);
                    Object body = outer instanceof Map ? ((Map<?, ?>) outer).get("body") : null;
                    if (body instanceof String) {
                        Object fields = StrictJson.parse(Base64.getDecoder().decode((String) body), Protocol.MAX_RELEASE_BYTES);
                        Object value = fields instanceof Map ? ((Map<?, ?>) fields).get("shellContractId") : null;
                        if (value instanceof String && ((String) value).matches("[0-9a-f]{64}")) contract = (String) value;
                    }
                }
            } catch (IOException | ContractException | RuntimeException unreadable) { contract = null; }
        }
        synchronized (UNRECORDED) {
            if (UNRECORDED.size() > 64) UNRECORDED.clear();
            UNRECORDED.put(key, contract);
        }
        return contract;
    }
    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
        while ((count = input.read(buffer)) != -1) {
            if (bytes.size() + count > limit) throw new IOException("Release envelope too large");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }
    private static Path component(Path root, String name) throws ContractException {
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw fail(Code.INTEGRITY);
        return path;
    }
    private static void immutable(Path path) throws IOException, ContractException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || Files.getPosixFilePermissions(path).stream().anyMatch(p -> p.name().endsWith("WRITE")))
            throw fail(Code.INTEGRITY);
    }
    private static void verify(Path path, long size, String hash) throws IOException, ContractException {
        immutable(path);
        try (InputStream input = Files.newInputStream(path)) { digest(input, null, size, hash); }
    }
    private static void copy(InputStream input, Path target, long size, String hash) throws IOException, ContractException {
        try (FileChannel file = FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
            digest(input, java.nio.channels.Channels.newOutputStream(file), size, hash);
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--------"));
            file.force(true);
        }
    }
    private static void digest(InputStream input, OutputStream output, long size, String expected) throws IOException, ContractException {
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        byte[] buffer = new byte[8192]; long total = 0; int count;
        while ((count = input.read(buffer)) != -1) {
            total += count; if (total > size) throw fail(Code.INTEGRITY);
            hash.update(buffer, 0, count); if (output != null) output.write(buffer, 0, count);
        }
        if (total != size) throw fail(Code.INTEGRITY);
        StringBuilder actual = new StringBuilder(); for (byte b : hash.digest()) actual.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (expected != null && !expected.contentEquals(actual)) throw fail(Code.INTEGRITY);
    }
    private static ContractException fail(Code code) { return new ContractException(code, "Generation storage: " + code.name()); }
}
