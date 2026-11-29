package net.azisaba.automaticbackupscript.restic

import net.azisaba.automaticbackupscript.util.formatAge

/**
 * Why an automatic unlock was not performed. Each value maps to a distinct operator action.
 */
enum class LockBlockReason {
    /** A restic process is still running; wait for it. */
    ACTIVE_LOCK,

    /** A lock exists that we refuse to interpret; inspect it by hand. */
    UNKNOWN_LOCK,

    /** Stale and active locks coexist, so `restic unlock` cannot be trusted to touch only the stale ones. */
    MIXED_LOCKS,

    /** Stale locks exist but `unlockStaleLocks` is disabled in the config. */
    DISABLED,

    /** `restic unlock` ran but did not clear the stale locks. */
    UNLOCK_FAILED,
}

sealed interface RepairPlan {
    /** Nothing to do; the backup may run. */
    data object Proceed : RepairPlan

    /** Remove these locks with `restic unlock`, then re-inspect. */
    data class Unlock(val stale: List<LockState>) : RepairPlan

    /** The backup must not run. */
    data class Blocked(
        val reason: LockBlockReason,
        val states: List<LockState>,
    ) : RepairPlan
}

/**
 * Policy for what to do with the locks of one repository. Kept pure so the safety rules can be
 * tested without a repository: in particular, an active or unreadable lock must never be removed.
 */
object LockPolicy {
    fun plan(
        states: List<LockState>,
        enabled: Boolean,
        force: Boolean = false,
    ): RepairPlan {
        if (states.isEmpty()) return RepairPlan.Proceed

        val stale = states.filter { it.verdict == LockVerdict.STALE }
        val active = states.filter { it.verdict == LockVerdict.ACTIVE }
        val unknown = states.filter { it.verdict == LockVerdict.UNKNOWN }

        if (force && stale.isNotEmpty()) return RepairPlan.Unlock(stale)
        if (unknown.isNotEmpty()) return RepairPlan.Blocked(LockBlockReason.UNKNOWN_LOCK, states)
        if (active.isNotEmpty()) {
            return if (stale.isEmpty()) {
                RepairPlan.Blocked(LockBlockReason.ACTIVE_LOCK, states)
            } else {
                RepairPlan.Blocked(LockBlockReason.MIXED_LOCKS, states)
            }
        }
        // Left over: only IGNORED and/or STALE. IGNORED files are ones restic itself cannot load, so
        // they do not block a backup; there is nothing to remove and nothing to wait for.
        if (stale.isEmpty()) return RepairPlan.Proceed
        if (!enabled) return RepairPlan.Blocked(LockBlockReason.DISABLED, states)
        return RepairPlan.Unlock(stale)
    }

    /**
     * Re-evaluates the repository after `restic unlock`. Returns the failure reason, or null when
     * the backup may proceed.
     */
    fun evaluateAfterUnlock(states: List<LockState>): LockBlockReason? {
        // Unreadable files survive `restic unlock` by design, so they are not a failed unlock.
        val relevant = states.filter { it.verdict != LockVerdict.IGNORED }
        if (relevant.isEmpty()) return null
        if (relevant.any { it.verdict == LockVerdict.STALE }) return LockBlockReason.UNLOCK_FAILED
        return LockBlockReason.ACTIVE_LOCK
    }
}

/** Human-readable rendering of lock state for logs, webhooks and the `locks` command. */
object LockSummary {
    private const val MAX_CONTENT_LENGTH = 1900

    fun describe(state: LockState): String {
        val lock = state.lock
        if (lock == null) return state.reason + (state.entry.error?.lineSequence()?.firstOrNull()?.let { " [$it]" } ?: "")
        val host = lock.hostname.ifBlank { "unknown" }
        val pid = lock.pid
        val detail = buildString {
            append("PID ").append(pid).append(" @ ").append(host)
            append(" (").append(formatAge(state.age)).append(") ")
            append(state.reason)
        }
        val command = state.process?.commandLine?.takeIf { it.isNotBlank() }
        return if (command == null) detail else "$detail [$command]"
    }

    fun describeAll(states: List<LockState>): String =
        states.joinToString("\n") { "- ${it.verdict} ${it.shortId}: ${describe(it)}" }

    fun truncate(content: String, max: Int = MAX_CONTENT_LENGTH): String =
        if (content.length <= max) content else content.take(max - 1) + "…"

    fun activeLockedMessage(name: String, states: List<LockState>): String =
        truncate(
            ":warning: `$name`のリポジトリは他のプロセスによってロックされているためバックアップは作成されません。\n" +
                describeAll(states) +
                "\n実行中の restic が終わるのを待ってから再実行してください。",
        )

    fun mixedMessage(name: String, states: List<LockState>): String =
        truncate(
            ":warning: `$name`に稼働中のロックと古いロックが混在しているため、自動削除をスキップしました。\n" +
                describeAll(states) +
                "\n稼働中の restic を停止してから `restic unlock` を実行してください。",
        )

    fun unknownMessage(name: String, states: List<LockState>): String =
        truncate(
            ":warning: `$name`に解釈できないロックがあるため、自動削除をスキップしました。\n" +
                describeAll(states) +
                "\n他に restic が動いていないことを確認したうえで `restic unlock --remove-all` を実行してください。",
        )

    fun disabledMessage(name: String, states: List<LockState>): String =
        truncate(
            ":warning: `$name`に古いロックがありますが、`unlockStaleLocks` が無効のため削除しませんでした。\n" +
                describeAll(states) +
                "\n設定を有効にするか `restic unlock` を実行してください。",
        )

    fun unlockedMessage(name: String, removed: List<LockState>): String =
        truncate(
            ":unlock: `$name`の古いロックを${removed.size}件削除しました。\n" + describeAll(removed),
        )

    /**
     * restic treats an unreadable lock file as absent, so the backup proceeds. This is information,
     * not a failure: the file is usually a 0-byte leftover from an interrupted upload.
     */
    fun ignoredLockMessage(name: String, states: List<LockState>): String =
        truncate(
            ":information_source: `$name`に restic が読み込めないロックファイルが${states.size}件ありますが、" +
                "restic はこれらを無視するためバックアップは実行します。\n" +
                describeAll(states) +
                "\n中断されたアップロードの残骸である可能性があります。気になる場合は手動で削除してください。",
        )

    fun unlockFailedMessage(name: String, outcome: UnlockOutcome): String =
        truncate(
            ":warning: `$name`の古いロックの削除に失敗しました [exit ${outcome.exitCode}]。バックアップは作成されません。\n" +
                outcome.output.lines().take(5).joinToString("\n"),
        )

    fun inspectionFailedMessage(name: String, reason: String): String =
        truncate(":warning: `$name`のロック状態を確認できませんでした。\n$reason")

    fun blockedMessage(name: String, reason: LockBlockReason, states: List<LockState>): String =
        when (reason) {
            LockBlockReason.ACTIVE_LOCK -> activeLockedMessage(name, states)
            LockBlockReason.UNKNOWN_LOCK -> unknownMessage(name, states)
            LockBlockReason.MIXED_LOCKS -> mixedMessage(name, states)
            LockBlockReason.DISABLED -> disabledMessage(name, states)
            LockBlockReason.UNLOCK_FAILED ->
                truncate(
                    ":warning: `$name`の古いロックを削除しましたが、まだ残っています。バックアップは作成されません。\n" +
                        describeAll(states),
                )
        }
}
