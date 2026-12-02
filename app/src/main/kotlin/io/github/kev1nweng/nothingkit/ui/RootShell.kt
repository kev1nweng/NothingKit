package io.github.kev1nweng.nothingkit.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Minimal `su` runner for convenience actions such as restarting the scope's processes. */
object RootShell {
    suspend fun run(command: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
                .waitFor() == 0
        }.getOrDefault(false)
    }

    /** Kills each package's processes; ones not running are skipped. False when `su` is refused. */
    suspend fun restart(packageNames: List<String>): Boolean =
        run(packageNames.joinToString("; ") { "killall $it 2>/dev/null" } + "; true")
}
