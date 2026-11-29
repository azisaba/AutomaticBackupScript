package net.azisaba.automaticbackupscript.command

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.azisaba.automaticbackupscript.config.BackupConfig
import net.azisaba.automaticbackupscript.config.BackupInfo
import net.azisaba.automaticbackupscript.restic.LockInspector
import net.azisaba.automaticbackupscript.restic.LockBlockReason
import net.azisaba.automaticbackupscript.restic.LockInspectionException
import net.azisaba.automaticbackupscript.restic.LockPolicy
import net.azisaba.automaticbackupscript.restic.LockState
import net.azisaba.automaticbackupscript.restic.LockSummary
import net.azisaba.automaticbackupscript.restic.LockVerdict
import net.azisaba.automaticbackupscript.restic.RepairPlan
import net.azisaba.automaticbackupscript.restic.UnlockOutcome
import net.azisaba.automaticbackupscript.util.ProcessUtil
import net.azisaba.automaticbackupscript.util.formatAge
import net.azisaba.automaticbackupscript.util.use
import java.io.File

@OptIn(ExperimentalCli::class)
object LocksCommand : Subcommand("locks", "Inspect (and optionally remove) stale restic locks") {
    private val configPath by option(ArgType.String, "config-file", "f", "Configuration file").default("config/backup.toml")

    private val targetName by option(ArgType.String, "name", "n", "webhookName of the backup entry to inspect")
    private val all by option(ArgType.Boolean, "all", "a", "Inspect every backup entry").default(false)
    private val unlock by option(ArgType.Boolean, "unlock", "u", "Remove stale locks (dry run when omitted)").default(false)
    private val force by option(ArgType.Boolean, "force", "x", "Unlock even when active or unknown locks are present")
        .default(false)
    private val json by option(ArgType.Boolean, "json", null, "Print machine-readable JSON").default(false)

    enum class Mode {
        LIST,
        FIXED,
        REMAINING,
    }

    override fun execute() {
        val configFile = File(configPath)
        if (!configFile.exists()) {
            System.err.println("Config file not found: ${configFile.absolutePath}")
            kotlin.system.exitProcess(1)
        }
        BackupConfig.load(configFile)

        val targets = selectTargets() ?: kotlin.system.exitProcess(1)
        val reports = mutableListOf<RepoReport>()

        targets.forEach { info ->
            val report = inspectRepository(info)
            reports.add(report)
            if (json) return@forEach
            printHuman(report)
        }

        if (json) {
            println(Json { prettyPrint = true; encodeDefaults = true }.encodeToString(reports))
        }

        val exitCode =
            when {
                reports.any { it.error != null } -> 1
                reports.any { it.mode != Mode.FIXED } -> 2
                else -> 0
            }
        // Print human-readable output before exiting; exitProcess avoids a non-zero exit being
        // reported as a JVM crash.
        kotlin.system.exitProcess(exitCode)
    }

    private fun selectTargets(): List<BackupInfo>? {
        val entries = BackupConfig.config.backups
        val selectedName = targetName
        if (selectedName != null) {
            val match = entries.filter { it.webhookName == selectedName }
            if (match.isEmpty()) {
                System.err.println("No backup entry named '$selectedName'. Available:")
                entries.forEach { System.err.println("  - ${it.webhookName} (${it.repo})") }
                return null
            }
            return match
        }
        if (all) return entries
        System.err.println("Specify a target: --name <webhookName> or --all")
        System.err.println("Available entries:")
        entries.forEach { System.err.println("  - ${it.webhookName} (${it.repo})") }
        return null
    }

    private fun inspectRepository(info: BackupInfo): RepoReport {
        File.createTempFile("restic-password", ".tmp").use { tmp ->
            tmp.writeText(info.repoPassword)
            val inspector =
                LockInspector(
                    resticBinary = BackupConfig.config.binaries.restic,
                    repo = info.repo,
                    passwordFile = tmp,
                    runAsSudo = BackupConfig.config.runAsSudo,
                )
            val states =
                try {
                    inspector.inspect()
                } catch (e: LockInspectionException) {
                    return RepoReport(
                        name = info.webhookName,
                        repo = info.repo,
                        hostname = ProcessUtil.currentHostname(),
                        mode = Mode.REMAINING,
                        locks = emptyList(),
                        unlocked = emptyList(),
                        error = e.message ?: "failed to inspect locks",
                    )
                }

            if (states.isEmpty()) {
                return RepoReport(info.webhookName, info.repo, ProcessUtil.currentHostname(), Mode.FIXED, emptyList(), emptyList(), null)
            }

            if (!unlock) {
                val wouldRemove = LockPolicy.plan(states, BackupConfig.config.unlockStaleLocks, force) is RepairPlan.Unlock
                return RepoReport(
                    name = info.webhookName,
                    repo = info.repo,
                    hostname = ProcessUtil.currentHostname(),
                    mode = if (wouldRemove) Mode.LIST else Mode.REMAINING,
                    locks = states.map { it.toDto() },
                    unlocked = emptyList(),
                    error = null,
                    canUnlock = wouldRemove,
                )
            }

            val plan = LockPolicy.plan(states, BackupConfig.config.unlockStaleLocks, force)
            if (plan !is RepairPlan.Unlock) {
                // Nothing to remove means the backup is fine anyway (e.g. only files restic cannot
                // load); reporting that as an error would send the operator chasing a non-issue.
                return RepoReport(
                    name = info.webhookName,
                    repo = info.repo,
                    hostname = ProcessUtil.currentHostname(),
                    mode = if (plan == RepairPlan.Proceed) Mode.FIXED else Mode.REMAINING,
                    locks = states.map { it.toDto() },
                    unlocked = emptyList(),
                    error =
                        if (plan == RepairPlan.Proceed) {
                            null
                        } else {
                            "refusing to unlock (${plan.describe()}); " + plan.remediation()
                        },
                )
            }

            val outcome: UnlockOutcome =
                try {
                    inspector.unlock()
                } catch (e: Exception) {
                    return RepoReport(
                        name = info.webhookName,
                        repo = info.repo,
                        hostname = ProcessUtil.currentHostname(),
                        mode = Mode.REMAINING,
                        locks = states.map { it.toDto() },
                        unlocked = emptyList(),
                        error = e.message ?: "restic unlock failed",
                    )
                }
            if (outcome.exitCode != 0) {
                return RepoReport(
                    name = info.webhookName,
                    repo = info.repo,
                    hostname = ProcessUtil.currentHostname(),
                    mode = Mode.REMAINING,
                    locks = states.map { it.toDto() },
                    unlocked = emptyList(),
                    error = LockSummary.unlockFailedMessage(info.webhookName, outcome),
                )
            }

            val remaining =
                try {
                    inspector.inspect()
                } catch (e: LockInspectionException) {
                    return RepoReport(
                        name = info.webhookName,
                        repo = info.repo,
                        hostname = ProcessUtil.currentHostname(),
                        mode = Mode.REMAINING,
                        locks = emptyList(),
                        unlocked = plan.stale.map { it.toDto() },
                        error = e.message ?: "failed to re-inspect locks",
                    )
                }

            return RepoReport(
                name = info.webhookName,
                repo = info.repo,
                hostname = ProcessUtil.currentHostname(),
                mode = if (remaining.isEmpty()) Mode.FIXED else Mode.REMAINING,
                locks = remaining.map { it.toDto() },
                unlocked = plan.stale.map { it.toDto() },
                error = null,
                removedCount = outcome.removedCount,
            )
        }
    }

    private fun printHuman(report: RepoReport) {
        println("== ${report.name} (${report.repo})")
        if (report.error != null) println("error: ${report.error}")
        if (report.locks.isEmpty() && report.unlocked.isEmpty()) {
            println("  no locks")
            return
        }
        report.unlocked.forEach { println("  removed ${it.verdict} ${it.id.take(8)}: ${it.describe()}") }
        report.locks.forEach { println("  ${it.verdict} ${it.id.take(8)}: ${it.describe()}") }
        val unlockable = report.locks.any { it.verdict == LockVerdict.STALE.name }
        if (report.error == null && unlockable && !unlock) {
            println("  (dry run; pass --unlock to remove stale locks)")
        }
    }

    private fun RepairPlan.describe(): String =
        when (this) {
            RepairPlan.Proceed -> "nothing to do"
            is RepairPlan.Unlock -> "unlock ${stale.size} stale lock(s)"
            is RepairPlan.Blocked -> "blocked: $reason"
        }

    /**
     * The next command for the operator. `--force` only ever unlocks stale locks, so it must not be
     * advertised for a lock we refuse to interpret.
     */
    private fun RepairPlan.remediation(): String =
        when (this) {
            is RepairPlan.Blocked ->
                when (reason) {
                    LockBlockReason.UNKNOWN_LOCK ->
                        "stop every restic process, then run `restic unlock --remove-all` by hand"
                    LockBlockReason.ACTIVE_LOCK, LockBlockReason.MIXED_LOCKS ->
                        "wait for the running restic, or use --force to remove the stale ones anyway"
                    LockBlockReason.DISABLED ->
                        "enable `unlockStaleLocks` in the config, or use --force"
                    LockBlockReason.UNLOCK_FAILED ->
                        "check repository access; `restic unlock` could not clear the stale locks"
                }

            else -> "use --unlock to remove stale locks"
        }

    private fun LockState.toDto(): LockDto =
        LockDto(
            id = id,
            verdict = verdict.name,
            reason = reason,
            hostname = lock?.hostname,
            pid = lock?.pid,
            exclusive = lock?.exclusive,
            username = lock?.username,
            ageSeconds = age?.seconds,
            age = formatAge(age),
            process = process?.let { ProcessDto(it.alive, it.commandLine, it.startedAt?.toString(), it.user) },
        )

    private fun LockDto.describe(): String {
        val where = listOfNotNull(pid?.let { "PID $it" }, hostname?.takeIf { it.isNotBlank() }?.let { "@ $it" })
            .joinToString(" ")
        val ageText = age ?: "不明"
        val command = process?.commandLine?.takeIf { it.isNotBlank() }
        return buildString {
            if (where.isNotEmpty()) append("$where ")
            append("($ageText) ").append(reason)
            if (command != null) append(" [$command]")
        }
    }

    @Serializable
    data class LockDto(
        val id: String,
        val verdict: String,
        val reason: String,
        val hostname: String? = null,
        val pid: Int? = null,
        val exclusive: Boolean? = null,
        val username: String? = null,
        val ageSeconds: Long? = null,
        val age: String? = null,
        val process: ProcessDto? = null,
    )

    @Serializable
    data class ProcessDto(
        val alive: Boolean,
        val commandLine: String? = null,
        val startedAt: String? = null,
        val user: String? = null,
    )

    @Serializable
    data class RepoReport(
        val name: String,
        val repo: String,
        val hostname: String,
        val mode: Mode,
        val locks: List<LockDto>,
        val unlocked: List<LockDto>,
        val error: String? = null,
        val canUnlock: Boolean = false,
        val removedCount: Int? = null,
    )
}
