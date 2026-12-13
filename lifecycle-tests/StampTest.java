package com.lelloman.paravoidandroid.runtime.lifecycle;

import com.lelloman.paravoidandroid.contract.*;
import com.lelloman.paravoidandroid.contract.ContractException.Code;
import com.lelloman.paravoidandroid.contract.Protocol.*;
import java.io.File;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/**
 * Process starts check a generation's verification stamp instead of verifying it completely again;
 * every stamp mismatch falls back to complete verification, whose failures keep their codes.
 */
public final class StampTest {
    private static void check(boolean value) { AdmissionTest.check(value); }
    private static final class Store {
        final Path parent, root; final LifecycleTest.Fixture fixture; final SelectionJournal.Generation generation;
        Store(String name) throws Exception {
            parent = Files.createTempDirectory("stamp-" + name + "-");
            fixture = new LifecycleTest.Fixture(parent, 1);
            root = parent.resolve("store");
            RuntimeLifecycle lifecycle = LifecycleTest.lifecycle(root, fixture, true);
            lifecycle.initializeNew();
            lifecycle.stageDownloaded(fixture.source, LifecycleTest.admit(lifecycle, fixture));
            generation = SelectionTest.locked(root, SelectionJournal::candidate);
            fixture.retained = 0; fixture.envelopes = 0;
        }
        GenerationStore store(VpkVerifier verifier, int sdk) {
            return new GenerationStore(root, AdmissionTest.policy(Authentication.PUBLIC, "contract"),
                AdmissionTest.scope("contract", sdk), verifier);
        }
        GenerationStore store() { return store(fixture, 30); }
        Path stamp() { return GenerationStamp.path(root, generation.directory); }
        Path directory() { return root.resolve("generations").resolve(generation.directory); }
        Path component(String name) { return directory().resolve("components").resolve(name); }
        /** Loads once and reports whether the stamp admitted it, checking the verifier calls made. */
        boolean load(GenerationStore store) throws Exception {
            int retained = fixture.retained;
            GenerationStore.Loaded loaded = store.load(generation);
            check(loaded.release.identity.equals(fixture.release.identity));
            check(loaded.files.resourcesApk.toPath().equals(component("resources.apk")));
            check(fixture.retained == retained + (loaded.stamped ? 0 : 1));
            return loaded.stamped;
        }
    }
    private static void permissions(Path path, String value) throws Exception {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(value));
    }

    /** Staging records the stamp; later loads skip complete verification but re-authenticate the envelope. */
    static void stagedGenerationLoadsByStamp() throws Exception {
        Store s = new Store("staged");
        check(Files.isRegularFile(s.stamp()));
        GenerationStore store = s.store();
        check(s.load(store) && s.load(store));
        check(s.fixture.envelopes == 2 && s.fixture.retained == 0);
        // Generations stay read-only; the stamp lives beside the journal.
        check(Files.getPosixFilePermissions(s.directory()).equals(PosixFilePermissions.fromString("r-x------")));
        check(Files.getPosixFilePermissions(s.component("resources.apk")).equals(PosixFilePermissions.fromString("r--------")));
        // The facade uses it for process starts and reports it.
        GenerationLease lease = LifecycleTest.lifecycle(s.root, s.fixture, true).acquireForProcess();
        check(RuntimeLifecycle.checkedByStamp(lease) && s.fixture.retained == 0);
    }

    /** Metadata changes with intact content verify completely once, then the new stamp is used. */
    static void changedMetadataVerifiesCompletelyOnce() throws Exception {
        Store s = new Store("metadata");
        GenerationStore store = s.store();
        Path resources = s.component("resources.apk");
        permissions(resources, "rw-------"); permissions(resources, "r--------"); // Status-change time only.
        check(!s.load(store) && s.load(store));
        // The same bytes in a new file (new inode), as a restore or copy would leave them.
        byte[] bytes = Files.readAllBytes(resources);
        permissions(resources.getParent(), "rwx------");
        Files.delete(resources); Files.write(resources, bytes); permissions(resources, "r--------");
        permissions(resources.getParent(), "r-x------");
        check(!s.load(store) && s.load(store));
    }

    /** A generation without a stamp (stored by an older runtime) verifies completely once. */
    static void missingStampVerifiesCompletelyOnce() throws Exception {
        Store s = new Store("legacy");
        Files.delete(s.stamp());
        GenerationStore store = s.store();
        check(!s.load(store));
        check(Files.isRegularFile(s.stamp()) && s.load(store));
    }

    /** Damaged or foreign stamps and changed policy or device scope never stand in for verification. */
    static void unusableStampsVerifyCompletely() throws Exception {
        Store s = new Store("unusable");
        byte[] valid = Files.readAllBytes(s.stamp());
        byte[] damaged = valid.clone(); damaged[damaged.length / 2] ^= 1;
        Files.write(s.stamp(), damaged);
        check(!s.load(s.store()) && s.load(s.store()));
        // A stamp recorded for another generation directory is ignored.
        Store other = new Store("other");
        Files.copy(other.stamp(), s.stamp(), StandardCopyOption.REPLACE_EXISTING);
        check(!s.load(s.store()) && s.load(s.store()));
        // Recorded under another device scope: verify completely under the current one.
        check(!s.load(s.store(s.fixture, 31)) && s.load(s.store(s.fixture, 31)));
        check(!s.load(s.store()));
        // A verifier without envelope-only checks always verifies completely.
        VpkVerifier complete = new VpkVerifier() {
            public VerifiedRelease verifyDownloaded(File f, ShellPolicy p, RequestScope d, ExpectedArchive e) throws ContractException { return s.fixture.verifyDownloaded(f, p, d, e); }
            public VerifiedRelease verifyEmbedded(File f, ShellPolicy p, RequestScope d) throws ContractException { return s.fixture.verifyEmbedded(f, p, d); }
            public VerifiedRelease verifyRetained(File f, ShellPolicy p, RequestScope d, ExpectedArchive e) throws ContractException { return s.fixture.verifyRetained(f, p, d, e); }
        };
        check(!s.load(s.store(complete, 30)) && !s.load(s.store(complete, 30)));
        // An envelope that no longer authenticates falls back too, and complete verification decides.
        s.fixture.envelopes = 0;
        LifecycleTest.Fixture refusing = new LifecycleTest.Fixture(s.parent, 1, true, "contract") {
            @Override public VerifiedRelease verifyRetainedEnvelope(byte[] e, ShellPolicy p, RequestScope d, ExpectedArchive a) throws ContractException {
                throw new ContractException(Code.INTEGRITY, "envelope");
            }
        };
        GenerationStore.Loaded loaded = s.store(refusing, 30).load(s.generation);
        check(!loaded.stamped && refusing.retained == 1);
    }

    /** Changed content fails complete verification with its own code and removes the stamp. */
    static void changedContentKeepsIntegrityFailure() throws Exception {
        Store s = new Store("content");
        Path resources = s.component("resources.apk");
        byte[] original = Files.readAllBytes(resources);
        permissions(resources, "rw-------");
        byte[] changed = original.clone(); changed[0] ^= 1;
        Files.write(resources, changed); permissions(resources, "r--------");
        AdmissionTest.fails(Code.INTEGRITY, () -> s.store().load(s.generation));
        check(!Files.exists(s.stamp()) && s.fixture.retained == 1);
        // A writable component is refused even with its original content.
        permissions(resources, "rw-------"); Files.write(resources, original);
        AdmissionTest.fails(Code.INTEGRITY, () -> s.store().load(s.generation));
        permissions(resources, "r--------");
        check(!s.load(s.store()) && s.load(s.store()));
        // Recovery's explicit retry and relaunch always verify completely.
        int retained = s.fixture.retained;
        check(!s.store().load(s.generation, false).stamped && s.fixture.retained == retained + 1);
    }

    /** Cleanup removes stamps whose generation is gone. */
    static void cleanupRemovesOrphanStamps() throws Exception {
        Store s = new Store("cleanup");
        Path orphan = GenerationStamp.path(s.root, "removed-generation");
        Files.copy(s.stamp(), orphan);
        LifecycleTest.lifecycle(s.root, s.fixture, true).cleanup();
        check(!Files.exists(orphan) && Files.isRegularFile(s.stamp()));
    }

    public static void main(String[] args) throws Exception {
        stagedGenerationLoadsByStamp(); changedMetadataVerifiesCompletelyOnce(); missingStampVerifiesCompletelyOnce();
        unusableStampsVerifyCompletely(); changedContentKeepsIntegrityFailure(); cleanupRemovesOrphanStamps();
        System.out.println("PASS generation stamps: staged generations start without complete verification, metadata/inode/stamp/policy/scope changes and older generations verify completely once, changed content keeps INTEGRITY and drops the stamp, explicit recovery verifies completely, orphan stamps cleaned");
    }
}
