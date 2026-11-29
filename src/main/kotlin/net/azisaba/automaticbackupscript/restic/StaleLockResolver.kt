package net.azisaba.automaticbackupscript.restic

import net.azisaba.automaticbackupscript.util.WebhookUtil
import net.azisaba.automaticbackupscript.util.formatAge
import org.slf4j.LoggerFactory
import java.io.File

/** Outcome of the pre-backup lock check for a single repository. */
sealed interface LockGuard {
    /** No lock, or stale locks were successfully removed. The backup may run. */
    data object Proceed : LockGuard

    /** The backup must not run; the user has already been notified. */
    data object Skip : LockGuard

    /** Locks could not be inspected through restic; the caller should fall back to a local check. */
    data class InspectionFailed(val reason: String) : LockGuard
}

/**
 * Runs the "list locks -> check the owning process -> unlock if stale" sequence before a backup.
 *
 * Removal is always delegated to `restic unlock`, never to a direct file delete and never with
 * `--remove-all`, so a lock held by a live process is preserved even if our own classification is
 * wrong.
 */
class StaleLockResolver(
    private val webhookUrl: String,
    private val enabled: Boolean,
    private val resticBinary: String,
    private val runAsSudo: Boolean,
) {
    private val logger = LoggerFactory.getLogger(StaleLockResolver::class.java)

    suspend fun resolve(
        name: String,
        repo: String,
        passwordFile: File,
    ): LockGuard {
        val inspector =
            LockInspector(
                resticBinary = resticBinary,
                repo = repo,
                passwordFile = passwordFile,
                runAsSudo = runAsSudo,
            )

        val initial =
            try {
                inspector.inspect()
            } catch (e: LockInspectionException) {
                logger.warn("Unable to inspect locks of $repo: ${e.message}")
                notify(name, LockSummary.inspectionFailedMessage(name, e.message ?: "unknown error"))
                return LockGuard.InspectionFailed(e.message ?: "unknown error")
            }

        if (initial.isEmpty()) {
            logger.info("No locks found in $repo")
            return LockGuard.Proceed
        }

        logger.info(
            "Found ${initial.size} lock(s) in $repo: " +
                initial.joinToString(", ") { "${it.shortId}=${it.verdict}(${it.reason}, ${formatAge(it.age)})" },
        )

        // Files restic cannot load are not locks as far as restic is concerned; report them and move
        // on instead of blocking every scheduled run for a 0-byte leftover.
        initial.filter { it.verdict == LockVerdict.IGNORED }.takeIf { it.isNotEmpty() }?.let { ignored ->
            logger.warn("restic cannot load ${ignored.size} lock file(s) in $repo and will ignore them")
            notify(name, LockSummary.ignoredLockMessage(name, ignored))
        }

        return when (val plan = LockPolicy.plan(initial, enabled)) {
            RepairPlan.Proceed -> LockGuard.Proceed

            is RepairPlan.Blocked -> {
                logger.warn("Skipping backup of $repo: ${plan.reason}")
                notify(name, LockSummary.blockedMessage(name, plan.reason, plan.states))
                LockGuard.Skip
            }

            is RepairPlan.Unlock -> unlock(inspector, name, repo, plan.stale)
        }
    }

    private suspend fun unlock(
        inspector: LockSource,
        name: String,
        repo: String,
        stale: List<LockState>,
    ): LockGuard {
        logger.info("Removing ${stale.size} stale lock(s) from $repo via restic unlock")
        val outcome =
            try {
                inspector.unlock()
            } catch (e: Exception) {
                logger.error("restic unlock failed for $repo", e)
                notify(name, LockSummary.inspectionFailedMessage(name, e.message ?: "unknown error"))
                return LockGuard.Skip
            }

        if (outcome.exitCode != 0) {
            logger.warn("restic unlock exited with ${outcome.exitCode}: ${outcome.output}")
            notify(name, LockSummary.unlockFailedMessage(name, outcome))
            return LockGuard.Skip
        }

        val remaining =
            try {
                inspector.inspect()
            } catch (e: LockInspectionException) {
                logger.warn("Unable to re-inspect locks of $repo after unlock: ${e.message}")
                notify(name, LockSummary.inspectionFailedMessage(name, e.message ?: "unknown error"))
                return LockGuard.Skip
            }

        val failure = LockPolicy.evaluateAfterUnlock(remaining)
        if (failure != null) {
            logger.warn("Locks remain in $repo after unlock: $failure")
            notify(name, LockSummary.blockedMessage(name, failure, remaining))
            return LockGuard.Skip
        }

        logger.info("Removed stale locks from $repo")
        notify(name, LockSummary.unlockedMessage(name, stale))
        return LockGuard.Proceed
    }

    private suspend fun notify(name: String, content: String) {
        WebhookUtil.executeWebhook(webhookUrl, LockSummary.truncate(content))
    }
}
