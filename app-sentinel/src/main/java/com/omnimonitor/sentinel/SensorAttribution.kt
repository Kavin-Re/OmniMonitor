package com.omnimonitor.sentinel

data class RecordingClient(val sessionId: Int, val uid: Int, val packageName: String)

data class ShizukuAttributionSnapshot(
    /** Camera id to the app that has it open. */
    val cameraClients: Map<String, String> = emptyMap(),
    val audioClients: List<RecordingClient> = emptyList(),
    val screenCapturePackage: String? = null,
    val shizukuAvailable: Boolean = false
) {
    fun cameraPackage(cameraId: String): String? = cameraClients[cameraId]

    /** Null when no client, or more than one app, uses this audio session. */
    fun micPackage(sessionId: Int): String? =
        audioClients.filter { it.sessionId == sessionId }.map { it.packageName }.distinct().singleOrNull()
}

/** Reads package names out of dumpsys. A line that is not a running client gives nothing, never a guess. */
object SensorAttribution {
    const val CAMERA_COMMAND = "dumpsys media.camera | grep 'Client Package Name'"
    const val AUDIO_COMMAND = "dumpsys audio | grep -E '^riid |session:[0-9]+ -- source'"
    const val PROJECTION_COMMAND = "dumpsys media_projection | head -n 12"

    private const val PACKAGE = """[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)*"""
    private val CAMERA_CLIENT = Regex("""\(Camera ID: ([^,\s]+),.*Client Package Name: ($PACKAGE)""")
    private val RECORDER_STATE = Regex("""^riid -?\d+; active\? (true|false)""")
    private val RECORDER = Regex("""session:(\d+) -- source client=.* -- uid:(\d+) .*-- pack:($PACKAGE)""")
    private val PROJECTION = Regex("""^\(($PACKAGE), uid=\d+\): TYPE_""")

    fun parseCameraClients(dump: String): Map<String, String> =
        dump.lineSequence().mapNotNull { CAMERA_CLIENT.find(it) }.associate { it.groupValues[1] to it.groupValues[2] }

    fun parseRecordingClients(dump: String): List<RecordingClient> {
        var active = false
        return dump.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            RECORDER_STATE.find(line)?.let { active = it.groupValues[1] == "true" }
            RECORDER.find(line)?.takeIf { active }?.let { RecordingClient(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3]) }
        }.toList()
    }

    fun parseScreenCapture(dump: String): String? =
        dump.lineSequence().firstNotNullOfOrNull { PROJECTION.find(it.trim())?.groupValues?.get(1) }

    fun read(run: (String) -> Pair<Int, String>): ShizukuAttributionSnapshot = ShizukuAttributionSnapshot(
        cameraClients = parseCameraClients(run(CAMERA_COMMAND).second),
        audioClients = parseRecordingClients(run(AUDIO_COMMAND).second),
        screenCapturePackage = parseScreenCapture(run(PROJECTION_COMMAND).second),
        shizukuAvailable = true
    )
}
