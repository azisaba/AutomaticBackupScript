package net.azisaba.automaticbackupscript.util

import java.io.File

/**
 * The original, purely local "is `<repo>/locks` non-empty" check. Only meaningful when `repo` is a
 * plain filesystem path; for remote repositories listFiles() yields null and this reports unlocked.
 * Kept as the fallback for when the repository cannot be inspected through restic.
 */
object LocalLockCheck {
    fun isLocked(repo: File): Boolean =
        runCatching { File(repo, "locks").listFiles()?.isNotEmpty() == true }.getOrDefault(false)
}
