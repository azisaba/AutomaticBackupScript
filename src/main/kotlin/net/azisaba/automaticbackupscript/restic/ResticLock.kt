package net.azisaba.automaticbackupscript.restic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * The JSON body of a restic lock file (`restic cat lock <id>`). Lock files are encrypted inside the
 * repository, so this must be obtained through restic rather than read off the filesystem.
 */
@Serializable
data class ResticLock(
    val time: String,
    val exclusive: Boolean = false,
    val hostname: String = "",
    val username: String = "",
    val pid: Int = 0,
    val uid: Long? = null,
    val gid: Long? = null,
) {
    val createdAt: Instant? get() = parseInstant(time)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        private val offsetFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

        /** restic writes Go's RFC3339Nano, which may carry a zone offset instead of `Z`. */
        fun parseInstant(raw: String): Instant? =
            runCatching { Instant.parse(raw) }
                .recoverCatching { OffsetDateTime.parse(raw, offsetFormatter).toInstant() }
                .getOrNull()

        /** Restricts parsing to the JSON object itself, ignoring log lines around it. */
        fun decode(raw: String): ResticLock? {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching { json.decodeFromString(serializer(), raw.substring(start, end + 1)) }.getOrNull()
        }
    }
}

data class LockEntry(
    val id: String,
    val lock: ResticLock?,
    val error: String? = null,
    /**
     * True when `restic cat lock` itself failed, i.e. restic cannot load this body either. restic
     * skips such files ("some backends do not guarantee atomic uploads") and its own `backup`
     * succeeds with them present, so they must not block the backup. Contrast with [error] being
     * set by our own decoder while restic read the lock fine: that one is a real lock.
     */
    val unreadableByRestic: Boolean = false,
)

enum class LockVerdict {
    /** A restic process is (most likely) still using the repository. Never remove. */
    ACTIVE,

    /** The owning process is gone, so the lock will block every future run. Safe to remove. */
    STALE,

    /** The lock cannot be interpreted safely. Never remove automatically. */
    UNKNOWN,

    /**
     * restic cannot decrypt/load this file, so it carries no lock restic will honour. Typically a
     * 0-byte file left by an interrupted upload. Nothing to remove and nothing to wait for: the
     * backup may proceed, with a warning.
     */
    IGNORED,
}

data class LockState(
    val entry: LockEntry,
    val verdict: LockVerdict,
    val reason: String,
    val age: Duration?,
    val process: ProcessInfo?,
) {
    val id: String get() = entry.id
    val shortId: String get() = id.take(8)
    val lock: ResticLock? get() = entry.lock
}

data class ProcessInfo(
    val alive: Boolean,
    val commandLine: String?,
    val startedAt: Instant?,
    val user: String?,
)

/**
 * Decides whether a lock is still meaningful. Deliberately stricter than restic's own `stale()`,
 * which probes liveness with SIGHUP: that fails with EPERM for a process owned by another user and
 * would classify a live lock as stale. Here a process that exists is always ACTIVE.
 */
object LockClassifier {
    /** Mirrors restic's `staleLockTimeout`. */
    val STALE_TIMEOUT: Duration = Duration.ofMinutes(30)

    /** Absorbs the gap between a lock's timestamp and the process start time reported by the OS. */
    val PID_REUSE_MARGIN: Duration = Duration.ofSeconds(2)

    fun classify(
        entry: LockEntry,
        currentHostname: String,
        now: Instant,
        probe: (Long) -> ProcessInfo?,
    ): LockState {
        val lock = entry.lock
            ?: return if (entry.unreadableByRestic) {
                LockState(entry, LockVerdict.IGNORED, "restic cannot load this lock, so it is ignored", null, null)
            } else {
                LockState(entry, LockVerdict.UNKNOWN, "lock body could not be parsed", null, null)
            }

        val createdAt = lock.createdAt
            ?: return LockState(entry, LockVerdict.UNKNOWN, "lock timestamp is not a valid RFC3339 time", null, null)

        val age = Duration.between(createdAt, now)

        if (lock.pid <= 0) {
            return LockState(entry, LockVerdict.UNKNOWN, "lock has no usable PID", age, null)
        }
        if (lock.hostname.isBlank()) {
            return LockState(entry, LockVerdict.UNKNOWN, "lock has no hostname", age, null)
        }

        val sameHost = currentHostname.isNotBlank() && lock.hostname.equals(currentHostname, ignoreCase = true)
        if (!sameHost) {
            val process = probe(lock.pid.toLong())
            return if (age > STALE_TIMEOUT) {
                LockState(
                    entry,
                    LockVerdict.STALE,
                    "created on another host and older than ${STALE_TIMEOUT.toMinutes()} minutes",
                    age,
                    process,
                )
            } else {
                LockState(
                    entry,
                    LockVerdict.ACTIVE,
                    "created on another host; cannot verify its process",
                    age,
                    process,
                )
            }
        }

        val process = probe(lock.pid.toLong())
            ?: return LockState(entry, LockVerdict.UNKNOWN, "process $lock.pid status is unavailable", age, null)

        if (!process.alive) {
            return LockState(entry, LockVerdict.STALE, "process ${lock.pid} is no longer running", age, process)
        }

        val startedAt = process.startedAt
        if (startedAt != null && startedAt.isAfter(createdAt + PID_REUSE_MARGIN)) {
            return LockState(
                entry,
                LockVerdict.STALE,
                "process ${lock.pid} started after the lock was created (PID was reused)",
                age,
                process,
            )
        }

        val detail = when {
            startedAt != null -> "process ${lock.pid} is still running"
            else -> "process ${lock.pid} exists but its start time is unavailable"
        }
        return LockState(entry, LockVerdict.ACTIVE, detail, age, process)
    }
}
