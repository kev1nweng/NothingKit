package io.github.kev1nweng.nothingkit.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Minimal `su` runner for convenience actions such as restarting SystemUI. */
object RootShell {
    suspend fun run(command: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
                .waitFor() == 0
        }.getOrDefault(false)
    }

    suspend fun restart(packageName: String): Boolean = run("killall $packageName")
}
