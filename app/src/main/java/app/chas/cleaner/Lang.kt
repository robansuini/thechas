package app.chas.cleaner

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Per-app language helper with zero external dependencies.
 * - Android 13+ (API 33+): delegates to platform [LocaleManager] so it stays in sync with Settings.
 * - Android 11–12 (API 30–32): persists the choice in SharedPreferences and wraps base contexts.
 */
object Lang {
    const val SYSTEM = ""
    const val EN = "en"
    const val ES = "es"

    private const val PREF = "chas_prefs"
    private const val KEY = "lang"

    private val systemLocale: Locale = Locale.getDefault()

    /** Current app language tag (`""` for system default, `"en"`, or `"es"`). */
    fun current(ctx: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val lm = ctx.getSystemService(LocaleManager::class.java)
            val locales = lm?.applicationLocales
            if (locales == null || locales.isEmpty) return SYSTEM
            val lang = locales[0]?.language.orEmpty()
            return if (lang == EN || lang == ES) lang else SYSTEM
        }
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, SYSTEM).orEmpty()
    }

    /**
     * Applies [tag] (`""`, `"en"`, or `"es"`). Returns `true` if the caller should call `recreate()`
     * (Android 11–12 only; Android 13+ recreates the activity automatically via [LocaleManager]).
     */
    fun apply(ctx: Context, tag: String): Boolean {
        if (tag == current(ctx)) return false
        if (Build.VERSION.SDK_INT >= 33) {
            val lm = ctx.getSystemService(LocaleManager::class.java) ?: return false
            lm.applicationLocales = if (tag.isEmpty()) LocaleList.getEmptyLocaleList()
            else LocaleList.forLanguageTags(tag)
            return false
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, tag).apply()
        Locale.setDefault(if (tag.isEmpty()) systemLocale else Locale.forLanguageTag(tag))
        return true
    }

    /** Wraps a base Context on Android 11–12 so resources and notifications use the chosen locale. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val tag = base.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, SYSTEM).orEmpty()
        if (tag.isEmpty()) {
            Locale.setDefault(systemLocale)
            return base
        }
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
