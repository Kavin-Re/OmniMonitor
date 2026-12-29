package com.omnimonitor.app.core.shizuku

fun interface ShellCommandExecutor {
    fun run(command: String): Pair<Int, String>
}
