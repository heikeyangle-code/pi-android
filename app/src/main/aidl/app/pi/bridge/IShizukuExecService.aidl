package app.pi.bridge;

/**
 * Shizuku UserService AIDL interface for running shell commands under Shizuku's
 * privileged UID (ADB uid=2000 or root uid=0).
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
     * Executes a shell command via /system/bin/sh -c and returns a JSON string
     * containing: exitCode, timedOut, cancelled, stdout, stderr, truncated,
     * durationMs, and uid.
     */
    String exec(String execId, String command, String cwd, int timeoutMs, int maxOutputBytes) = 2;

    /** Forcibly terminates an active command identified by execId. */
    boolean cancel(String execId) = 3;
}
