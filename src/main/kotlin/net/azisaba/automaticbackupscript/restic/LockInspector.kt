package net.azisaba.automaticbackupscript.restic

import net.azisaba.automaticbackupscript.config.BackupConfig
import net.azisaba.automaticbackupscript.util.ProcessExecutor
import net.azisaba.automaticbackupscript.util.ProcessUtil
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Instant

class LockInspectionException(
    message: String,
    val exitCode: Int?,
) : Exception(message)

data class UnlockOutcome(
    val exitCode: Int,
    val removedCount: Int?,
    val output: String,
)

/** The subset of [LockInspector] that the repair policy needs, so it can be faked in tests. */
interface LockSource {
    fun inspect(): List<LockState>

    fun unlock(): UnlockOutcome
}

/**
 * Lists, inspects and removes restic locks through the restic binary itself. Lock bodies are
 * encrypted inside the repository, so `restic cat lock` is the only portable way to read them.
 *
 * `--no-lock` is passed for the read-only commands so inspection works while another process holds
 * the repository (and so we never create a lock of our own just to look around).
 */
class LockInspector(
    private val resticBinary: String = BackupConfig.config.binaries.restic,
    private val repo: String = "",
    private val passwordFile: File,
    private val runAsSudo: Boolean = BackupConfig.config.runAsSudo,
) : LockSource {
    private val logger = LoggerFactory.getLogger(LockInspector::class.java)

    private fun baseCommand(): MutableList<String> {
        val command = mutableListOf<String>()
        if (runAsSudo) command.add("sudo")
        command.add(resticBinary)
        command.add("-r")
        command.add(repo)
        command.add("-p")
        command.add(passwordFile.absolutePath)
        return command
    }

    private fun execute(vararg args: String): ProcessExecutor.Result =
        ProcessExecutor.executeCommandCaptureOutput(File("."), *baseCommand().apply { addAll(args) }.toTypedArray())

    private fun executeOrThrow(vararg args: String): String {
        val result = execute(*args)
        if (result.exitValue != 0) {
            throw LockInspectionException(
                describeFailure(args.firstOrNull() ?: "", result.exitValue, result.stderr, result.stdout),
                result.exitValue,
            )
        }
        return result.stdout
    }

    private fun describeFailure(command: String, exitCode: Int, stderr: String, stdout: String): String {
        val hint = when (exitCode) {
            10 -> " (repository does not exist)"
            11 -> " (repository is already locked)"
            12 -> " (incorrect password)"
            else -> ""
        }
        val detail = listOf(stderr, stdout)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .lines()
            .take(5)
            .joinToString("\n")
        return "restic $command exited with code $exitCode$hint" + if (detail.isEmpty()) "" else "\n$detail"
    }

    /** IDs of all lock files present in the repository. */
    fun listLockIds(): List<String> =
        executeOrThrow("--no-lock", "--no-cache", "list", "locks")
            .lineSequence()
            .map { it.trim() }
            .filter { it.matches(ID_PATTERN) }
            .distinct()
            .toList()

    override fun inspect(): List<LockState> {
        val ids = listLockIds()
        if (ids.isEmpty()) return emptyList()
        val currentHostname = ProcessUtil.currentHostname()
        val now = Instant.now()
        return ids.map { id -> inspectOne(id, currentHostname, now) }
    }

    private fun inspectOne(id: String, currentHostname: String, now: Instant): LockState {
        val entry =
            try {
                // `cat` failing means restic cannot load the body either, which matters: restic skips
                // those files, so they must not block a backup the way a readable lock would.
                val result = execute("--no-lock", "--no-cache", "cat", "lock", id)
                if (result.exitValue != 0) {
                    val message = describeFailure("cat", result.exitValue, result.stderr, result.stdout)
                    logger.warn("restic cannot load lock $id, ignoring it: $message")
                    LockEntry(id, null, message, unreadableByRestic = true)
                } else {
                    val lock = ResticLock.decode(result.stdout)
                    LockEntry(id, lock, if (lock == null) "unexpected restic cat output" else null)
                }
            } catch (e: Exception) {
                logger.warn("Failed to read lock $id: ${e.message}")
                LockEntry(id, null, e.message ?: "failed to run restic cat")
            }
        return LockClassifier.classify(entry, currentHostname, now) { pid ->
            ProcessUtil.probe(pid)?.let {
                ProcessInfo(it.alive, it.commandLine, it.startedAt, it.user)
            }
        }
    }

    /**
     * Delegates removal to `restic unlock`, which removes only locks restic itself considers stale.
     * `--remove-all` is intentionally never used: it would also drop a lock held by a live process.
     */
    override fun unlock(): UnlockOutcome {
        val result = execute("--no-cache", "unlock")
        val removed =
            REMOVED_PATTERN.find(result.stdout)?.groupValues?.get(1)?.toIntOrNull()
                ?: REMOVED_PATTERN.find(result.stderr)?.groupValues?.get(1)?.toIntOrNull()
        return UnlockOutcome(result.exitValue, removed, (result.stdout + result.stderr).trim())
    }

    companion object {
        private val ID_PATTERN = Regex("^[0-9a-f]{8,64}$")
        private val REMOVED_PATTERN = Regex("successfully removed (\\d+) locks?")
    }
}
