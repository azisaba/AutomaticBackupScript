package net.azisaba.automaticbackupscript.restic

import net.azisaba.automaticbackupscript.util.LocalLockCheck
import net.azisaba.automaticbackupscript.util.ProcessUtil
import net.azisaba.automaticbackupscript.util.formatAge
import net.azisaba.automaticbackupscript.util.toCompactString
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LockSummaryTest {
    private fun state(
        verdict: LockVerdict = LockVerdict.STALE,
        commandLine: String? = "/usr/bin/restic -r /mnt/backup backup /srv",
    ): LockState {
        val lock =
            ResticLock(
                time = Instant.parse("2026-11-08T03:00:00Z").toString(),
                hostname = "backup-host",
                username = "root",
                pid = 4242,
            )
        return LockState(
            entry = LockEntry("9f3a1c2d".padEnd(64, '0'), lock),
            verdict = verdict,
            reason = "process 4242 is no longer running",
            age = Duration.ofMinutes(12),
            process = ProcessInfo(true, commandLine, null, "root"),
        )
    }

    /** A file restic itself cannot load, e.g. the 0-byte leftover of an interrupted upload. */
    private fun ignoredState(): LockState =
        LockState(
            entry = LockEntry(
                "aaaaaaaa".padEnd(64, '0'),
                lock = null,
                error = "LoadRaw(<lock/aaaaaaaa>): invalid data returned",
                unreadableByRestic = true,
            ),
            verdict = LockVerdict.IGNORED,
            reason = "restic cannot load this lock, so it is ignored",
            age = null,
            process = null,
        )

    @Test
    fun `describe includes a short id host pid age and reason`() {
        val text = LockSummary.describe(state())
        assertTrue(text.contains("PID 4242"), text)
        assertTrue(text.contains("backup-host"), text)
        assertTrue(text.contains("12分前"), text)
        assertTrue(text.contains("no longer running"), text)
    }

    @Test
    fun `describeAll prefixes each lock with its verdict and short id`() {
        val text = LockSummary.describeAll(listOf(state()))
        assertTrue(text.startsWith("- STALE 9f3a1c2d:"), text)
    }

    @Test
    fun `webhook messages stay under the discord limit`() {
        val many = (1..200).map { state() }
        val message = LockSummary.activeLockedMessage("repo", many)
        assertTrue(message.length <= 1900, "length was ${message.length}")
    }

    @Test
    fun `truncate leaves short content untouched`() {
        assertEquals("abc", LockSummary.truncate("abc"))
    }

    @Test
    fun `active message explains that no backup was created`() {
        val message = LockSummary.activeLockedMessage("minecraft", listOf(state(LockVerdict.ACTIVE)))
        assertTrue(message.contains("バックアップは作成されません"), message)
        assertTrue(message.contains("minecraft"), message)
    }

    @Test
    fun `unlock failure message carries the exit code`() {
        val message =
            LockSummary.unlockFailedMessage(
                "repo",
                UnlockOutcome(exitCode = 1, removedCount = null, output = "Fatal: unable to open repository"),
            )
        assertTrue(message.contains("exit 1"), message)
        assertTrue(message.contains("unable to open repository"), message)
    }

    @Test
    fun `an ignored lock is reported as informational, not as a failure`() {
        val message = LockSummary.ignoredLockMessage("repo", listOf(ignoredState()))
        assertTrue(message.startsWith(":information_source:"), message)
        assertTrue(message.contains("バックアップは実行します"), message)
        assertFalse(message.contains("--remove-all"), message)
    }

    @Test
    fun `describe omits a fabricated pid when the lock body is unreadable`() {
        val text = LockSummary.describe(ignoredState())
        assertFalse(text.contains("PID 0"), text)
        assertFalse(text.contains("unknown"), text)
        assertTrue(text.contains("invalid data returned"), text)
    }

    @Test
    fun `age formatting covers seconds minutes hours and days`() {
        assertEquals("5秒前", formatAge(Duration.ofSeconds(5)))
        assertEquals("12分前", formatAge(Duration.ofMinutes(12)))
        assertEquals("2時間5分前", formatAge(Duration.ofMinutes(125)))
        assertEquals("1日3時間前", formatAge(Duration.ofHours(27)))
        assertEquals("不明", formatAge(null))
        assertEquals("0秒前", formatAge(Duration.ofSeconds(-30)))
    }

    @Test
    fun `minute granularity is dropped once days are shown`() {
        assertEquals("2日", Duration.ofHours(48).plusMinutes(30).toCompactString())
        assertEquals("1日5時間", Duration.ofHours(29).plusMinutes(30).toCompactString())
    }

    @Test
    fun `compact duration keeps minutes for sub-day ages`() {
        assertEquals("2時間5分", Duration.ofMinutes(125).toCompactString())
        assertEquals("11時間", Duration.ofHours(11).toCompactString())
    }
}

class ProcessUtilTest {
    @Test
    fun `the current process is alive and described`() {
        val snapshot = ProcessUtil.probe(ProcessHandle.current().pid())
        assertNotNull(snapshot)
        assertTrue(snapshot.alive)
        assertNotNull(snapshot.commandLine)
        assertNotNull(snapshot.startedAt)
    }

    @Test
    fun `an unused high pid is reported as not alive`() {
        val snapshot = ProcessUtil.probe(Int.MAX_VALUE.toLong())
        assertNotNull(snapshot)
        assertFalse(snapshot.alive)
    }

    @Test
    fun `non positive pids are not alive`() {
        assertEquals(false, ProcessUtil.probe(0)?.alive)
        assertEquals(false, ProcessUtil.probe(-1)?.alive)
    }

    @Test
    fun `hostname lookup is cached and does not throw`() {
        val first = ProcessUtil.currentHostname()
        val second = ProcessUtil.currentHostname()
        assertEquals(first, second)
    }
}

class LocalLockCheckTest {
    @Test
    fun `a missing locks directory counts as unlocked`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            assertFalse(LocalLockCheck.isLocked(repo))
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `an empty locks directory counts as unlocked`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            File(repo, "locks").mkdirs()
            assertFalse(LocalLockCheck.isLocked(repo))
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `a locks directory with a file counts as locked`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            File(repo, "locks").mkdirs()
            File(repo, "locks/abc").writeText("x")
            assertTrue(LocalLockCheck.isLocked(repo))
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `a nested path is not mistaken for a lock`() {
        val repo = Files.createTempDirectory("repo")
        val nested = repo.resolve("nested")
        Files.createDirectories(nested)
        try {
            assertFalse(LocalLockCheck.isLocked(nested.toFile()))
            assertNull(nested.toFile().listFiles()?.firstOrNull())
        } finally {
            repo.toFile().deleteRecursively()
        }
    }
}
