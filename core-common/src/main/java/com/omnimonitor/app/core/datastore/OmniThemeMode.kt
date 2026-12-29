package com.omnimonitor.app.core.datastore

enum class OmniThemeMode(val key: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    CHARCOAL_DARK("charcoal", "Charcoal"),
    AMOLED_DARK("amoled", "AMOLED");

    companion object {
        fun fromKey(key: String?): OmniThemeMode =
            entries.firstOrNull { it.key == key } ?: CHARCOAL_DARK
    }
}
