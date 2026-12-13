package com.lelloman.paravoidandroid.runtime.lifecycle;

import com.lelloman.paravoidandroid.contract.Protocol.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * File-system identity of a generation's files, recorded right after they passed complete
 * verification. A later process start compares it with the files' current metadata instead of
 * hashing them again; any difference sends that start back to complete verification.
 *
 * <p>Like the selection journal it is app-private state, outside the immutable generation
 * directory. It proves only that the verified files were not replaced or modified through the file
 * system since they were verified: a writer must change the inode, size, mode, modification or
 * status-change time. It is not a defense against code running as the app UID, which can
 * already rewrite every lifecycle record (see V1.md section 7).
 */
final class GenerationStamp {
    static final String PREFIX = "stamp-";
    private static final int VERSION = 1;
    private static final String ATTRIBUTES = "unix:dev,ino,mode,size,lastModifiedTime,ctime";

    static final class FileStamp {
        final long device, inode, size, modifiedNanos, changedNanos; final int mode;
        FileStamp(long device, long inode, int mode, long size, long modifiedNanos, long changedNanos) {
            this.device = device; this.inode = inode; this.mode = mode; this.size = size;
            this.modifiedNanos = modifiedNanos; this.changedNanos = changedNanos;
        }
        /** A regular file without any write permission bit. */
        boolean immutableRegular() { return (mode & 0170000) == 0100000 && (mode & 0222) == 0; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof FileStamp)) return false;
            FileStamp b = (FileStamp) other;
            return device == b.device && inode == b.inode && mode == b.mode && size == b.size
                && modifiedNanos == b.modifiedNanos && changedNanos == b.changedNanos;
        }
        @Override public int hashCode() { return Objects.hash(device, inode, mode, size, modifiedNanos, changedNanos); }
    }

    final String directory, policy;
    final ExpectedArchive identity;
    private final byte[] envelope;
    /** Keyed by path relative to the generation directory: archive.vpk and components/&lt;inventory path&gt;. */
    final Map<String, FileStamp> files;

    private GenerationStamp(String directory, ExpectedArchive identity, String policy, byte[] envelope, Map<String, FileStamp> files) {
        this.directory = directory; this.identity = identity; this.policy = policy;
        this.envelope = envelope.clone(); this.files = Collections.unmodifiableMap(new TreeMap<>(files));
    }
    byte[] envelope() { return envelope.clone(); }

    static Path path(Path root, String directory) { return root.resolve(PREFIX + directory); }

    /** The files a verified release consists of, relative to its generation directory. */
    static List<String> paths(VerifiedRelease release) {
        List<String> paths = new ArrayList<>();
        paths.add("archive.vpk");
        for (InventoryEntry entry : release.inventory) paths.add("components/" + entry.path);
        return paths;
    }

    /** Current metadata of a verified release's files; null when the platform does not expose it. */
    static GenerationStamp capture(Path generation, String directory, VerifiedRelease release, String policy) throws IOException {
        Map<String, FileStamp> files = new TreeMap<>();
        for (String relative : paths(release)) {
            FileStamp stamp = stat(generation.resolve(relative));
            if (stamp == null) return null;
            if (files.put(relative, stamp) != null) throw new IOException("Duplicate generation path");
        }
        return new GenerationStamp(directory, release.identity, policy, release.envelope(), files);
    }

    /** True when every file has the recorded identity, the verified size and no write permission. */
    boolean matches(GenerationStamp current, VerifiedRelease release) {
        if (!files.equals(current.files) || !files.keySet().equals(new TreeSet<>(paths(release)))) return false;
        FileStamp archive = current.files.get("archive.vpk");
        if (archive == null || archive.size != release.identity.archiveSize) return false;
        for (InventoryEntry entry : release.inventory) {
            FileStamp component = current.files.get("components/" + entry.path);
            if (component == null || component.size != entry.size) return false;
        }
        for (FileStamp file : current.files.values()) if (!file.immutableRegular()) return false;
        return true;
    }

    private static FileStamp stat(Path path) throws IOException {
        Map<String, Object> a;
        try { a = Files.readAttributes(path, ATTRIBUTES, LinkOption.NOFOLLOW_LINKS); }
        catch (UnsupportedOperationException | IllegalArgumentException unavailable) { return null; }
        Object device = a.get("dev"), inode = a.get("ino"), mode = a.get("mode"), size = a.get("size"),
            modified = a.get("lastModifiedTime"), changed = a.get("ctime");
        if (!(device instanceof Long) || !(inode instanceof Long) || !(mode instanceof Integer) || !(size instanceof Long)
                || !(modified instanceof FileTime) || !(changed instanceof FileTime)) return null;
        return new FileStamp((Long) device, (Long) inode, (Integer) mode, (Long) size,
            ((FileTime) modified).to(TimeUnit.NANOSECONDS), ((FileTime) changed).to(TimeUnit.NANOSECONDS));
    }

    byte[] encode() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(VERSION); out.writeUTF(directory); out.writeUTF(policy);
            out.writeUTF(identity.releaseId); out.writeLong(identity.payloadVersion);
            out.writeUTF(identity.manifestSha256); out.writeUTF(identity.archiveSha256); out.writeLong(identity.archiveSize);
            out.writeInt(envelope.length); out.write(envelope);
            out.writeInt(files.size());
            for (Map.Entry<String, FileStamp> file : files.entrySet()) {
                FileStamp f = file.getValue();
                out.writeUTF(file.getKey()); out.writeLong(f.device); out.writeLong(f.inode); out.writeInt(f.mode);
                out.writeLong(f.size); out.writeLong(f.modifiedNanos); out.writeLong(f.changedNanos);
            }
        }
        return bytes.toByteArray();
    }

    static GenerationStamp decode(byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != VERSION) throw new IOException("Unknown generation stamp");
            String directory = in.readUTF(), policy = in.readUTF();
            ExpectedArchive identity = new ExpectedArchive(in.readUTF(), in.readLong(), in.readUTF(), in.readUTF(), in.readLong());
            int length = in.readInt();
            if (length < 1 || length > AtomicRecord.MAX_BYTES) throw new IOException("Invalid generation stamp");
            byte[] envelope = new byte[length]; in.readFully(envelope);
            int count = in.readInt();
            if (count < 1 || count > 4096) throw new IOException("Invalid generation stamp");
            Map<String, FileStamp> files = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                String path = in.readUTF();
                FileStamp file = new FileStamp(in.readLong(), in.readLong(), in.readInt(), in.readLong(), in.readLong(), in.readLong());
                if (files.put(path, file) != null) throw new IOException("Invalid generation stamp");
            }
            if (in.read() != -1) throw new IOException("Trailing generation stamp bytes");
            return new GenerationStamp(directory, identity, policy, envelope, files);
        } catch (EOFException | RuntimeException malformed) { throw new IOException("Invalid generation stamp"); }
    }

    /**
     * Installed policy and device scope a stamp was recorded under. Release authentication is
     * repeated on every load anyway; this also covers inputs only complete verification reads,
     * such as the installed resource reservations checked against the resource ledger.
     */
    static String fingerprint(ShellPolicy policy, RequestScope device) {
        StringBuilder text = new StringBuilder();
        text.append(policy.applicationId).append('\n').append(policy.shellContractId).append('\n')
            .append(policy.runtimeAbi).append('\n').append(policy.trust.minimumPayloadVersion).append('\n');
        for (Map.Entry<String, String> reserved : new TreeMap<>(policy.resourceReservations).entrySet())
            text.append("reserve ").append(reserved.getKey()).append('=').append(reserved.getValue()).append('\n');
        for (Map.Entry<String, PublicKey> key : new TreeMap<>(policy.trust.releaseKeys).entrySet())
        {
            byte[] encoded = key.getValue().getEncoded();
            text.append("key ").append(key.getKey()).append('=')
                .append(encoded == null ? "" : Base64.getEncoder().encodeToString(encoded)).append('\n');
        }
        text.append(device.sdk).append(' ').append(device.runtimeAbi).append(' ').append(String.join(",", device.abis));
        StringBuilder hex = new StringBuilder();
        for (byte b : AtomicRecord.hash(text.toString().getBytes(StandardCharsets.UTF_8)))
            hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }
}
