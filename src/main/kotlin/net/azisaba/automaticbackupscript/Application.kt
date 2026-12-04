package net.azisaba.automaticbackupscript

import kotlinx.coroutines.delay
import net.azisaba.automaticbackupscript.config.BackupConfig
import net.azisaba.automaticbackupscript.config.BackupInfo
import net.azisaba.automaticbackupscript.config.DependOp
import net.azisaba.automaticbackupscript.config.DownloadInfo
import net.azisaba.automaticbackupscript.restic.LockGuard
import net.azisaba.automaticbackupscript.restic.StaleLockResolver
import net.azisaba.automaticbackupscript.util.DurationLocale
import net.azisaba.automaticbackupscript.util.LocalLockCheck
import net.azisaba.automaticbackupscript.util.ProcessExecutor
import net.azisaba.automaticbackupscript.util.WebhookUtil
import net.azisaba.automaticbackupscript.util.toLocaleString
import net.azisaba.automaticbackupscript.util.use
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.time.ExperimentalTime
import kotlin.time.measureTime

@OptIn(ExperimentalTime::class)
class Application {
    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 30_000L

        val logger: Logger = LoggerFactory.getLogger(Application::class.java)
    }

    private val successfulDownloads = mutableListOf<String>()

    suspend fun backup() {
        val duration =
            measureTime {
                checkBinaries()
                forgetHosts()
                downloadAll()
                backupAll()
            }
        WebhookUtil.executeWebhook(
            BackupConfig.config.webhookUrl,
            ":white_check_mark: バックアップが完了しました(${duration.toLocaleString(DurationLocale.JAPANESE)})",
        )
    }

    private fun checkBinaries() {
        logger.info("Checking binaries")
        measureTime {
            ProcessExecutor.executeCommandCaptureOutput(File("."), BackupConfig.config.binaries.sshKeygen, "--help")
            ProcessExecutor.executeCommandCaptureOutput(File("."), BackupConfig.config.binaries.rsync, "--version")
            ProcessExecutor.executeCommandCaptureOutput(File("."), BackupConfig.config.binaries.restic, "version")
        }.apply {
            logger.info("Completed in ${toLocaleString(DurationLocale.ENGLISH)}")
        }
    }

    private suspend fun downloadAll() {
        logger.info("Downloading files")
        measureTime {
            BackupConfig.config.downloads.forEach { info ->
                download(info)
            }
        }.apply {
            logger.info("Downloaded all files in ${toLocaleString(DurationLocale.ENGLISH)}")
        }
    }

    private suspend fun runWithRetry(
        operation: String,
        command: List<String>,
        isSuccessful: (Int) -> Boolean,
    ): Int {
        for (attempt in 1..MAX_ATTEMPTS) {
            val exitCode = ProcessExecutor.executeCommandStreamedOutput(File("."), *command.toTypedArray())
            logger.info("$operation exited with code $exitCode (attempt $attempt/$MAX_ATTEMPTS)")
            if (isSuccessful(exitCode) || attempt == MAX_ATTEMPTS) return exitCode
            logger.warn("$operation failed with code $exitCode. Retrying in ${RETRY_DELAY_MS / 1000} seconds")
            delay(RETRY_DELAY_MS)
        }
        error("No attempts configured for $operation")
    }

    private suspend fun download(info: DownloadInfo) {
        val command = mutableListOf<String>()
        if (BackupConfig.config.runAsSudo) command.add("sudo")
        command.add(BackupConfig.config.binaries.rsync)
        if (info.archive) command.add("-a")
        if (info.verbose) command.add("-v")
        if (info.compress) command.add("-z")
        if (info.delete) command.add("--delete")
        command.add("-L")
        if (info.rsh != null) {
            command.add("-e")
            command.add(info.rsh)
        }
        info.exclude.forEach {
            command.add("--exclude")
            command.add(it)
        }
        command.add(info.from)
        command.add(info.to)
        var exitCode: Int
        val duration =
            measureTime {
                exitCode = runWithRetry("rsync ${info.webhookName}", command, ::isSuccessfulDownload)
            }
        if (isSuccessfulDownload(exitCode)) {
            successfulDownloads.add(info.from)
            successfulDownloads.add(info.to)
            WebhookUtil.executeWebhook(
                BackupConfig.config.webhookUrl,
                ":inbox_tray: `${info.webhookName}`のダウンロードが完了(${duration.toLocaleString(DurationLocale.JAPANESE)})",
            )
        } else {
            WebhookUtil.executeWebhook(
                BackupConfig.config.webhookUrl,
                "${BackupConfig.config.prefixIfWarning}`${info.webhookName}`のダウンロードに失敗しました(${duration.toLocaleString(
                    DurationLocale.JAPANESE,
                )}) [$exitCode]",
            )
        }
    }

    private fun isSuccessfulDownload(exitCode: Int): Boolean = exitCode == 0 || exitCode == 23 || exitCode == 24

    private suspend fun backupAll() {
        val duration =
            measureTime {
                BackupConfig.config.backups.forEach { info ->
                    backup(info)
                }
            }
        logger.info("Backup completed in ${duration.toLocaleString(DurationLocale.ENGLISH)}")
    }

    private suspend fun backup(info: BackupInfo) {
        val effectiveDepends = info.depend.filter { !it.startsWith("#") }
        if ((info.dependOp == DependOp.OR && !effectiveDepends.any { successfulDownloads.contains(it) }) ||
            (info.dependOp == DependOp.AND && !effectiveDepends.all { successfulDownloads.contains(it) })
        ) {
            WebhookUtil.executeWebhook(
                BackupConfig.config.webhookUrl,
                ":warning: `${info.webhookName}`はデータのダウンロードに失敗しているためバックアップは作成されません。",
            )
            return
        }
        File.createTempFile("restic-password", ".tmp").use { tmp ->
            tmp.writeText(info.repoPassword)
            when (checkLocks(info, tmp)) {
                LockGuard.Skip -> return
                LockGuard.Proceed, is LockGuard.InspectionFailed -> Unit
            }
            val command = mutableListOf<String>()
            if (BackupConfig.config.runAsSudo) command.add("sudo")
            command.add(BackupConfig.config.binaries.restic)
            command.add("-r")
            command.add(info.repo)
            command.add("-p")
            command.add(tmp.absolutePath)
            for (i in 1..info.verbose) {
                command.add("--verbose")
            }
            command.add("backup")
            val file = File(info.path)
            val paths =
                if (info.backupChildDirectoriesOnly) {
                    if (!file.exists()) {
                        logger.warn("${info.path} does not exist")
                        WebhookUtil.executeWebhook(
                            BackupConfig.config.webhookUrl,
                            "${BackupConfig.config.prefixIfWarning}`${info.webhookName}`のバックアップに失敗しました(`${info.path}`が見つかりません)",
                        )
                        return
                    }
                    if (!file.isDirectory) {
                        logger.warn("${info.path} is not a directory")
                        WebhookUtil.executeWebhook(
                            BackupConfig.config.webhookUrl,
                            "${BackupConfig.config.prefixIfWarning}`${info.webhookName}`のバックアップに失敗しました(`${info.path}`はディレクトリではありません)",
                        )
                        return
                    }
                    val children = file.listFiles { it.isDirectory }
                    if (children == null) {
                        logger.warn("Could not list directories in ${info.path}")
                        WebhookUtil.executeWebhook(
                            BackupConfig.config.webhookUrl,
                            "${BackupConfig.config.prefixIfWarning}`${info.webhookName}`のバックアップに失敗しました（子ディレクトリを取得できません）",
                        )
                        return
                    }
                    children.asList()
                } else {
                    listOf(file)
                }
            var success = true
            val duration = measureTime {
                for (path in paths) {
                    val exitCode = runWithRetry("restic backup ${path.absolutePath}", command + path.absolutePath) {
                        it == 0
                    }
                    if (exitCode != 0) {
                        logger.warn("restic backup failed: ${describeResticExitCode(exitCode)}")
                        success = false
                    }
                }
            }
            if (success) {
                WebhookUtil.executeWebhook(
                    BackupConfig.config.webhookUrl,
                    ":pencil: `${info.webhookName}`のバックアップが完了(${duration.toLocaleString(DurationLocale.JAPANESE)})",
                )
            } else {
                WebhookUtil.executeWebhook(
                    BackupConfig.config.webhookUrl,
                    "${BackupConfig.config.prefixIfWarning}`${info.webhookName}`のバックアップに失敗しました(${duration.toLocaleString(
                        DurationLocale.JAPANESE,
                    )})",
                )
            }
        }
    }

    /**
     * Checks the repository locks through restic, removing stale ones when that is safe. Falls back
     * to the local `locks/` directory check when restic cannot be queried (unreachable repository,
     * wrong password, ...) so the previous behaviour is preserved for those cases.
     */
    private suspend fun checkLocks(
        info: BackupInfo,
        passwordFile: File,
    ): LockGuard {
        val resolver =
            StaleLockResolver(
                webhookUrl = BackupConfig.config.webhookUrl,
                enabled = BackupConfig.config.unlockStaleLocks,
                resticBinary = BackupConfig.config.binaries.restic,
                runAsSudo = BackupConfig.config.runAsSudo,
            )
        return when (val guard = resolver.resolve(info.webhookName, info.repo, passwordFile)) {
            is LockGuard.InspectionFailed -> {
                if (LocalLockCheck.isLocked(File(info.repo))) {
                    logger.warn("Falling back to local lock check: ${info.repo}/locks is not empty")
                    WebhookUtil.executeWebhook(
                        BackupConfig.config.webhookUrl,
                        ":warning: `${info.webhookName}`のリポジトリは他のプロセスによってロックされているためバックアップは作成されません。",
                    )
                    LockGuard.Skip
                } else {
                    logger.warn("Falling back to local lock check: proceeding because ${info.repo}/locks is empty")
                    LockGuard.Proceed
                }
            }

            else -> guard
        }
    }

    private fun describeResticExitCode(exitCode: Int): String =
        when (exitCode) {
            3 -> "some source files could not be read (an incomplete snapshot was created)"
            10 -> "repository does not exist"
            11 -> "repository is already locked by another process"
            12 -> "incorrect password"
            else -> "unknown error"
        }

    private fun forgetHosts() {
        BackupConfig.config.forgetHosts.forEach { forgetHost(it, BackupConfig.config.knownHostsFile) }
    }

    private fun forgetHost(
        host: String,
        file: String?,
    ) {
        val command = mutableListOf<String>()
        if (BackupConfig.config.runAsSudo) {
            command.add("sudo")
        }
        command.add(BackupConfig.config.binaries.sshKeygen)
        command.add("-R")
        command.add(host)
        if (file != null) {
            command.add("-f")
            command.add(file)
        }
        val exitCode = ProcessExecutor.executeCommandStreamedOutput(File("."), *command.toTypedArray())
        logger.info("ssh-keygen exited with code $exitCode")
    }
}
