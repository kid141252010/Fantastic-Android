package io.github.kid141252010.fantastic.localization

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import io.github.kid141252010.fantastic.R

internal enum class AppLanguage(val tag: String, val nativeName: String) {
    System("", ""),
    SimplifiedChinese("zh-Hans-CN", "简体中文"),
    HongKongChinese("zh-Hant-HK", "繁體中文（香港）"),
    TaiwanChinese("zh-Hant-TW", "繁體中文（台灣）"),
    AmericanEnglish("en-US", "English (United States)"),
}

/** Application language for UI and lyric localization; never changes the catalog storefront. */
internal object AppLanguages {
    private const val PREFERENCES = "fantastic"
    private const val LANGUAGE_KEY = "appLanguage"

    /** Hand the pre-Android 13 preference to the platform once after an OS upgrade. */
    fun initialize(context: Context) {
        if (Build.VERSION.SDK_INT < 33) return
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (!preferences.contains(LANGUAGE_KEY)) return
        val saved = preferences.getString(LANGUAGE_KEY, "").orEmpty()
        val manager = context.getSystemService(LocaleManager::class.java)
        if (manager.applicationLocales.isEmpty && AppLanguage.entries.any { it.tag == saved } && saved.isNotEmpty()) {
            manager.applicationLocales = LocaleList.forLanguageTags(saved)
        }
        preferences.edit().remove(LANGUAGE_KEY).apply()
    }

    fun selected(context: Context): AppLanguage {
        val tag = if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java).applicationLocales[0]?.toLanguageTag().orEmpty()
        } else {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(LANGUAGE_KEY, "").orEmpty()
        }
        return AppLanguage.entries.firstOrNull { it.tag.equals(tag, ignoreCase = true) } ?: AppLanguage.System
    }

    /** Resolve through the same resource selection as the UI, including system-language fallback. */
    fun effective(context: Context): AppLanguage {
        val tag = wrap(context).resources.getString(R.string.app_language_tag)
        return AppLanguage.entries.first { it.tag == tag }
    }

    fun wrap(context: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return context
        val tag = selected(context).tag
        if (tag.isEmpty()) {
            LocaleList.setDefault(context.resources.configuration.locales)
            return context
        }
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocales(LocaleList.forLanguageTags(tag))
        LocaleList.setDefault(configuration.locales)
        return context.createConfigurationContext(configuration)
    }

    fun select(activity: Activity, language: AppLanguage) {
        if (selected(activity) == language) return
        if (Build.VERSION.SDK_INT >= 33) {
            activity.getSystemService(LocaleManager::class.java).applicationLocales =
                LocaleList.forLanguageTags(language.tag)
        } else {
            activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(LANGUAGE_KEY, language.tag).apply()
            AppText.refresh(activity.application)
            activity.recreate()
        }
    }

    fun label(language: AppLanguage): String =
        if (language == AppLanguage.System) AppText.get(R.string.settings_language_system) else language.nativeName
}
