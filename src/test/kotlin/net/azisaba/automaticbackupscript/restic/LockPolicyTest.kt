package net.azisaba.automaticbackupscript.restic

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LockPolicyTest {
    private fun state(
        verdict: LockVerdict,
        id: String = "a".repeat(64),
    ): LockState =
        LockState(
            entry = LockEntry(id, ResticLock(time = "2026-11-08T03:00:00Z", pid = 1, hostname = "h")),
            verdict = verdict,
            reason = verdict.name.lowercase(),
            age = Duration.ofMinutes(5),
            process = null,
        )

    /** A file restic itself cannot load, e.g. the 0-byte leftover of an interrupted upload. */
    private fun ignored(id: String): LockState =
        LockState(
            entry = LockEntry(id, lock = null, error = "LoadRaw(<lock/$id>): invalid data returned", unreadableByRestic = true),
            verdict = LockVerdict.IGNORED,
            reason = "restic cannot load this lock, so it is ignored",
            age = null,
            process = null,
        )

    @Test
    fun `no locks means proceed`() {
        assertEquals(RepairPlan.Proceed, LockPolicy.plan(emptyList(), enabled = true))
    }

    @Test
    fun `a single stale lock is unlocked when enabled`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.STALE, "a".repeat(64))), enabled = true)
        assertTrue(plan is RepairPlan.Unlock)
        assertEquals(1, (plan as RepairPlan.Unlock).stale.size)
    }

    @Test
    fun `a stale lock is kept when unlockedStaleLocks is disabled`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.STALE)), enabled = false)
        assertEquals(RepairPlan.Blocked(LockBlockReason.DISABLED, listOf(state(LockVerdict.STALE))).reason, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `an active lock is never removed`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.ACTIVE)), enabled = true)
        assertEquals(LockBlockReason.ACTIVE_LOCK, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `active and stale together is blocked`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.ACTIVE, "a".repeat(64)), state(LockVerdict.STALE, "b".repeat(64))), enabled = true)
        assertEquals(LockBlockReason.MIXED_LOCKS, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `an unreadable lock blocks even when stale locks exist`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.UNKNOWN), state(LockVerdict.STALE)), enabled = true)
        assertEquals(LockBlockReason.UNKNOWN_LOCK, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `force unlocks stale locks even when an active lock coexists`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.ACTIVE), state(LockVerdict.STALE)), enabled = true, force = true)
        assertTrue(plan is RepairPlan.Unlock)
    }

    @Test
    fun `force does not unlock unknown locks`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.UNKNOWN)), enabled = true, force = true)
        assertEquals(LockBlockReason.UNKNOWN_LOCK, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `stale locks remaining after unlock are reported`() {
        assertEquals(LockBlockReason.UNLOCK_FAILED, LockPolicy.evaluateAfterUnlock(listOf(state(LockVerdict.STALE))))
    }

    @Test
    fun `an empty repository after unlock proceeds`() {
        assertEquals(null, LockPolicy.evaluateAfterUnlock(emptyList()))
    }

    @Test
    fun `an active lock reappearing after unlock blocks`() {
        assertEquals(LockBlockReason.ACTIVE_LOCK, LockPolicy.evaluateAfterUnlock(listOf(state(LockVerdict.ACTIVE))))
    }

    /**
     * Regression: a 0-byte lock file from an interrupted upload used to block every backup forever,
     * even though restic itself ignores such files and its own backup succeeds with them present.
     */
    @Test
    fun `locks restic cannot load do not block the backup`() {
        val plan = LockPolicy.plan(listOf(ignored("a".repeat(64))), enabled = true)
        assertEquals(RepairPlan.Proceed, plan)
    }

    @Test
    fun `locks restic cannot load do not block even when unlocking is disabled`() {
        assertEquals(RepairPlan.Proceed, LockPolicy.plan(listOf(ignored("a".repeat(64))), enabled = false))
    }

    @Test
    fun `an unreadable lock file plus a stale one still unlocks the stale one`() {
        val plan = LockPolicy.plan(listOf(ignored("a".repeat(64)), state(LockVerdict.STALE, "b".repeat(64))), enabled = true)
        assertTrue(plan is RepairPlan.Unlock)
        assertEquals(1, plan.stale.size)
    }

    @Test
    fun `an unreadable lock file alongside an active lock does not hide the active lock`() {
        val plan = LockPolicy.plan(listOf(ignored("a".repeat(64)), state(LockVerdict.ACTIVE, "b".repeat(64))), enabled = true)
        assertEquals(LockBlockReason.ACTIVE_LOCK, (plan as RepairPlan.Blocked).reason)
    }

    /** A lock restic read fine but we cannot parse must still block: restic honours it. */
    @Test
    fun `a lock we cannot parse is not treated as ignored`() {
        val plan = LockPolicy.plan(listOf(state(LockVerdict.UNKNOWN)), enabled = true)
        assertEquals(LockBlockReason.UNKNOWN_LOCK, (plan as RepairPlan.Blocked).reason)
    }

    @Test
    fun `unreadable files surviving unlock are not a failed unlock`() {
        assertNull(LockPolicy.evaluateAfterUnlock(listOf(ignored("a".repeat(64)))))
    }
}
