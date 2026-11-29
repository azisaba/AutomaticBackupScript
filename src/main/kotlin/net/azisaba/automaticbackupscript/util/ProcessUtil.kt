package net.azisaba.automaticbackupscript.util

import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

data class ProcessSnapshot(
    val pid: Long,
    val alive: Boolean,
    val commandLine: String?,
    val startedAt: Instant?,
    val user: String?,
)

/**
 * Answers "is the PID that a restic lock names still the process that created it?" without sending
 * any signal. restic itself probes liveness with SIGHUP, which fails with EPERM for a process owned
 * by another user and would make a live lock look dead; ProcessHandle does not have that problem.
 */
object ProcessUtil {
    private val logger = LoggerFactory.getLogger(ProcessUtil::class.java)

    @Volatile
    private var cachedHostname: String? = null

    /**
     * Returns null when the lookup itself failed, which callers must treat as "undetermined"
     * rather than "the process is gone".
     */
    fun probe(pid: Long): ProcessSnapshot? {
        if (pid <= 0) return ProcessSnapshot(pid, false, null, null, null)
        return try {
            val handle = ProcessHandle.of(pid).orElse(null)
                ?: return ProcessSnapshot(pid, false, null, null, null)
            if (!handle.isAlive) {
                ProcessSnapshot(pid, false, null, null, null)
            } else {
                val info = handle.info()
                ProcessSnapshot(
                    pid = pid,
                    alive = true,
                    commandLine = info.commandLine().orElse(null),
                    startedAt = info.startInstant().orElse(null),
                    user = info.user().orElse(null),
                )
            }
        } catch (e: Exception) {
            logger.debug("Failed to look up process $pid", e)
            null
        }
    }

    /**
     * Hostname in the form restic records it (Go's os.Hostname). Only used to decide whether a lock
     * was created on this machine; when it cannot be determined the caller falls back to the
     * conservative "another host" branch.
     */
    fun currentHostname(): String {
        cachedHostname?.let { return it }
        val resolved = detectHostname()
        cachedHostname = resolved
        return resolved
    }

    private fun detectHostname(): String {
        System.getenv("HOSTNAME")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        runCatching { InetAddress.getLocalHost().hostName?.trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        runCatching { Files.readString(Path.of("/etc/hostname")).trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }
}
