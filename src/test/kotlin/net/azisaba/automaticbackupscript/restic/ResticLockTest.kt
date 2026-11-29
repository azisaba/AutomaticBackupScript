package net.azisaba.automaticbackupscript.restic

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResticLockParseTest {
    @Test
    fun `parses the json restic cat emits`() {
        val raw =
            """
            {
              "time": "2026-11-08T03:34:56.123456789Z",
              "exclusive": false,
              "hostname": "backup-host",
              "username": "root",
              "pid": 4242,
              "uid": 0,
              "gid": 0
            }
            """.trimIndent()
        val lock = ResticLock.decode(raw) ?: error("decode returned null")
        assertEquals("backup-host", lock.hostname)
        assertEquals(4242, lock.pid)
        assertEquals(Instant.parse("2026-11-08T03:34:56.123456789Z"), lock.createdAt)
        assertEquals(0L, lock.uid)
    }

    @Test
    fun `accepts a numeric zone offset instead of Z`() {
        val instant = ResticLock.parseInstant("2026-11-08T12:34:56.789012345+09:00")
        assertEquals(Instant.parse("2026-11-08T03:34:56.789012345Z"), instant)
    }

    @Test
    fun `returns null for garbage timestamps`() {
        assertNull(ResticLock.parseInstant("yesterday"))
        assertNull(ResticLock.parseInstant(""))
    }

    @Test
    fun `ignores unknown fields and surrounding log lines`() {
        val raw =
            """
            repository 1234abcd opened (version 2)
            {
              "time": "2026-11-08T03:34:56Z",
              "pid": 1,
              "hostname": "h",
              "futureField": true
            }
            """.trimIndent()
        val lock = ResticLock.decode(raw) ?: error("decode returned null")
        assertEquals(1, lock.pid)
    }

    @Test
    fun `decode returns null when there is no object`() {
        assertNull(ResticLock.decode("Fatal: unable to open repository"))
    }

    @Test
    fun `pid defaults to zero so the classifier can reject it`() {
        val lock = ResticLock.decode("""{"time":"2026-11-08T03:34:56Z","hostname":"h"}""")!!
        assertEquals(0, lock.pid)
    }
}

class LockClassifierTest {
    private val now = Instant.parse("2026-11-08T12:00:00Z")
    private val host = "backup-host"

    private fun entry(
        time: Instant,
        pid: Int = 4242,
        hostname: String = host,
    ): LockEntry =
        LockEntry(
            id = "9f3a1c2d" + "0".repeat(56),
            lock =
                ResticLock(
                    time = time.toString(),
                    hostname = hostname,
                    pid = pid,
                ),
        )

    private fun process(
        alive: Boolean = true,
        startedAt: Instant? = null,
    ): ProcessInfo = ProcessInfo(alive, "/usr/bin/restic", startedAt, "root")

    @Test
    fun `dead process on the same host is stale`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60)), host, now) { process(alive = false) }
        assertEquals(LockVerdict.STALE, state.verdict)
        assertTrue(state.reason.contains("no longer running"))
    }

    @Test
    fun `live process that started before the lock is active`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(120)), host, now) {
                process(startedAt = now.minusSeconds(3600))
            }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `live process that started after the lock is a reused pid`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(3600)), host, now) {
                process(startedAt = now.minusSeconds(60))
            }
        assertEquals(LockVerdict.STALE, state.verdict)
        assertTrue(state.reason.contains("reused"))
    }

    @Test
    fun `start time within the reuse margin is still the same process`() {
        val lockedAt = now.minusSeconds(600)
        val state =
            LockClassifier.classify(entry(lockedAt), host, now) {
                process(startedAt = lockedAt.plusMillis(500))
            }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `live process with an unknown start time stays active`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(7200)), host, now) { process(startedAt = null) }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `lock from another host is active while it is young`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(600), hostname = "other-host"), host, now) {
                process(alive = false)
            }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `lock from another host older than the timeout is stale`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(31 * 60), hostname = "other-host"), host, now) {
                process(alive = false)
            }
        assertEquals(LockVerdict.STALE, state.verdict)
    }

    @Test
    fun `exactly thirty minutes old is still active`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(30 * 60), hostname = "other-host"), host, now) {
                process(alive = false)
            }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `unknown current hostname falls back to the other-host branch`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60)), "", now) { process(alive = false) }
        assertEquals(LockVerdict.ACTIVE, state.verdict)
    }

    @Test
    fun `unparseable lock is unknown`() {
        val bad = LockEntry("a".repeat(64), lock = null, error = "boom")
        val state = LockClassifier.classify(bad, host, now) { null }
        assertEquals(LockVerdict.UNKNOWN, state.verdict)
        assertNull(state.age)
    }

    @Test
    fun `a lock restic cannot load itself is ignored, not unknown`() {
        val bad = LockEntry("a".repeat(64), lock = null, error = "invalid data returned", unreadableByRestic = true)
        val state = LockClassifier.classify(bad, host, now) { null }
        assertEquals(LockVerdict.IGNORED, state.verdict)
        assertTrue(state.reason.contains("ignored"), state.reason)
    }

    @Test
    fun `missing pid is unknown`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60), pid = 0), host, now) { process() }
        assertEquals(LockVerdict.UNKNOWN, state.verdict)
    }

    @Test
    fun `blank hostname is unknown`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60), hostname = ""), host, now) { process() }
        assertEquals(LockVerdict.UNKNOWN, state.verdict)
    }

    @Test
    fun `unavailable process lookup is unknown rather than stale`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60)), host, now) { null }
        assertEquals(LockVerdict.UNKNOWN, state.verdict)
    }

    @Test
    fun `hostname comparison is case insensitive`() {
        val state =
            LockClassifier.classify(entry(now.minusSeconds(60), hostname = "BACKUP-HOST"), host, now) {
                process(alive = false)
            }
        assertEquals(LockVerdict.STALE, state.verdict)
    }

    @Test
    fun `age is reported`() {
        val state =
            LockClassifier.classify(entry(now.minus(Duration.ofMinutes(45))), host, now) { process() }
        assertEquals(Duration.ofMinutes(45), state.age)
    }
}
