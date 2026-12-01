package app.pi.bridge;

import android.os.ParcelFileDescriptor;

/**
 * Shizuku UserService AIDL interface for running shell commands and privileged
 * queries under Shizuku's UID (ADB uid=2000 or root uid=0).
 *
 * Follows RikkaApps/Shizuku-API official UserService specification:
 * - destroy() uses the fixed AIDL transaction code 16777114 (wire code 16777115)
 *   so the Shizuku server can cleanly terminate the remote service process.
 */
interface IShizukuExecService {

    /** Reserved by Shizuku server to tear down the UserService process. */
    void destroy() = 16777114;

    /** Returns the UID of the remote UserService process (2000 for ADB, 0 for root). */
    int getUid() = 1;

    /**
     * Legacy buffered exec via /system/bin/sh -c (kept capped safely under Binder's
     * 1 MiB transaction limit). Prefer [execStream] for large or streaming output.
     */
    String exec(String execId, String command, String cwd, int timeoutMs, int maxOutputBytes) = 2;

    /** Forcibly terminates an active command and its process group identified by execId. */
    boolean cancel(String execId) = 3;

    /**
     * Streaming exec via /system/bin/sh -c that writes raw stdout/stderr directly into
     * caller-provided OS pipes (ParcelFileDescriptor), eliminating Binder's 1 MiB payload
     * ceiling and enabling real-time progress + stdin + custom environment variables.
     * Returns compact JSON metadata (exitCode, timedOut, cancelled, durationMs, uid).
     */
    String execStream(
        String execId,
        String command,
        String cwd,
        String stdinText,
        String envJson,
        int timeoutMs,
        in ParcelFileDescriptor stdoutPipe,
        in ParcelFileDescriptor stderrPipe
    ) = 4;

    /** Lists installed packages under privileged UID without QUERY_ALL_PACKAGES restrictions. */
    String queryPackages(String filter, boolean includeSystem, int limit) = 5;

    /** Reads an Android system property (or returns JSON map when key is empty). */
    String getSystemProp(String key) = 6;
}
