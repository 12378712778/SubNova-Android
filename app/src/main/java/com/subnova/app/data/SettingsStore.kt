package com.subnova.app.data

import android.content.Context
import com.subnova.app.model.AppSettings
import com.subnova.app.model.LocalAsrProfile
import com.subnova.app.model.TranslatorBackend

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("subnova_v5_settings", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val backendName = prefs.getString("translatorBackend", TranslatorBackend.BUILTIN_SAKURA_JNI.name)
        val profileName = prefs.getString("localAsrProfile", LocalAsrProfile.SENSE_VOICE.name)
        return AppSettings(
            translatorBackend = runCatching { TranslatorBackend.valueOf(backendName ?: "") }
                .getOrDefault(TranslatorBackend.BUILTIN_SAKURA_JNI),
            localAsrProfile = runCatching { LocalAsrProfile.valueOf(profileName ?: "") }
                .getOrDefault(LocalAsrProfile.SENSE_VOICE),
            cpuThreads = prefs.getInt("cpuThreads", 6),
            sourceLanguage = prefs.getString("sourceLanguage", "ja") ?: "ja",
            customGlossary = prefs.getString("customGlossary", "") ?: "",
            maxChunkSeconds = prefs.getFloat("maxChunkSeconds", 2.5f),
            silenceHoldMs = prefs.getInt("silenceHoldMs", 220),
            vadThreshold = prefs.getInt("vadThreshold", 220),
            showBilingual = prefs.getBoolean("showBilingual", true),
            fontSizeSp = prefs.getFloat("fontSizeSp", 16f),
            bgOpacity = prefs.getFloat("bgOpacity", 0.72f),
            preferHighQualityLive = prefs.getBoolean("preferHighQualityLive", false),
            vadMode = prefs.getInt("vadMode", 1).coerceIn(0, 2)
        )
    }

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString("translatorBackend", settings.translatorBackend.name)
            .putString("localAsrProfile", settings.localAsrProfile.name)
            .putInt("cpuThreads", settings.cpuThreads)
            .putString("sourceLanguage", settings.sourceLanguage)
            .putString("customGlossary", settings.customGlossary)
            .putFloat("maxChunkSeconds", settings.maxChunkSeconds)
            .putInt("silenceHoldMs", settings.silenceHoldMs)
            .putInt("vadThreshold", settings.vadThreshold)
            .putBoolean("showBilingual", settings.showBilingual)
            .putFloat("fontSizeSp", settings.fontSizeSp)
            .putFloat("bgOpacity", settings.bgOpacity)
            .putBoolean("preferHighQualityLive", settings.preferHighQualityLive)
            .putInt("vadMode", settings.vadMode.coerceIn(0, 2))
            .apply()
    }
}
