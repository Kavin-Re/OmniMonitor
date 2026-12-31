package com.omnimonitor.app.core.shizuku

object ShizukuShellExecutor : ShellCommandExecutor {
    fun isShizukuAvailable(): Boolean = PrivilegedRunner.isShizukuReady()

    override fun run(command: String): Pair<Int, String> {
        val result = PrivilegedRunner.shizuku("sh", "-c", command)
        if (result.status == PrivilegedResult.Status.TIMED_OUT) return -1 to "Shizuku command timed out"
        return result.exitCode to result.combined
    }
}
