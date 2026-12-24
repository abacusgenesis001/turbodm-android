package com.turbodm.downloader.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("turbodm_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun load(): AppSettings {
        val defaults = AppSettings()
        return AppSettings(
            defaultConnections = prefs.getInt("defaultConnections", defaults.defaultConnections).coerceIn(1, 16),
            maxConcurrentDownloads = prefs.getInt("maxConcurrentDownloads", defaults.maxConcurrentDownloads).coerceIn(1, 5),
            wifiOnly = prefs.getBoolean("wifiOnly", defaults.wifiOnly),
            clipboardDetection = prefs.getBoolean("clipboardDetection", defaults.clipboardDetection),
            autoSniffer = prefs.getBoolean("autoSniffer", defaults.autoSniffer),
            desktopMode = prefs.getBoolean("desktopMode", defaults.desktopMode),
            darkTheme = prefs.getBoolean("darkTheme", defaults.darkTheme),
            globalSpeedLimitKbps = prefs.getInt("globalSpeedLimitKbps", defaults.globalSpeedLimitKbps).coerceAtLeast(0),
            defaultUserAgent = prefs.getString("defaultUserAgent", defaults.defaultUserAgent)
                ?: defaults.defaultUserAgent
        )
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putInt("defaultConnections", next.defaultConnections)
            .putInt("maxConcurrentDownloads", next.maxConcurrentDownloads)
            .putBoolean("wifiOnly", next.wifiOnly)
            .putBoolean("clipboardDetection", next.clipboardDetection)
            .putBoolean("autoSniffer", next.autoSniffer)
            .putBoolean("desktopMode", next.desktopMode)
            .putBoolean("darkTheme", next.darkTheme)
            .putInt("globalSpeedLimitKbps", next.globalSpeedLimitKbps)
            .putString("defaultUserAgent", next.defaultUserAgent)
            .apply()
    }
}
