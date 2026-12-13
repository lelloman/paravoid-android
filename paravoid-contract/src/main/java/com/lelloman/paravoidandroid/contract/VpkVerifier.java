package com.lelloman.paravoidandroid.contract;

import java.io.File;
import com.lelloman.paravoidandroid.contract.Protocol.*;

/** Reads caller-owned stable bytes; never extracts, writes state, admits or executes. */
public interface VpkVerifier {
    VerifiedRelease verifyDownloaded(File archive, ShellPolicy policy, RequestScope device,
        ExpectedArchive expected) throws ContractException;
    VerifiedRelease verifyEmbedded(File archive, ShellPolicy policy, RequestScope device) throws ContractException;
    /** Rechecks accepted bytes offline; no fresh head or credential is required. */
    VerifiedRelease verifyRetained(File archive, ShellPolicy policy, RequestScope device,
        ExpectedArchive acceptedIdentity) throws ContractException;
    /**
     * Re-authenticates the signed release envelope of a retained generation that was already
     * verified completely, without reading the archive. Returns null when this verifier offers no
     * envelope-only check, in which case the caller must use {@link #verifyRetained}.
     */
    default VerifiedRelease verifyRetainedEnvelope(byte[] envelope, ShellPolicy policy, RequestScope device,
            ExpectedArchive acceptedIdentity) throws ContractException { return null; }
}
