package com.localmind.app.settings

import android.content.Context
import com.localmind.app.engine.SamplingPreset
import com.localmind.app.engine.SamplingSettings

/**
 * Persists the user's generation choices.
 *
 * Kept out of MainActivity so the settings screen, the engine and the activity
 * each stay replaceable. Two things are stored: which preset is selected, and
 * the custom numbers used only when the preset is CUSTOM. A named preset always
 * wins over the stored numbers, which is what makes Reset a plain return to the
 * Auto preset rather than a separate code path.
 *
 * Nothing here is tuned to a model or a phone; these are general sampling
 * properties that hold for any GGUF.
 */
class GenerationSettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The preset the user picked, or CUSTOM when they edited the numbers. */
    var presetName: String
        get() = prefs.getString(KEY_PRESET, SamplingPreset.DEFAULT.name) ?: SamplingPreset.DEFAULT.name
        set(value) { prefs.edit().putString(KEY_PRESET, value).apply() }

    var systemPrompt: String
        get() = prefs.getString(KEY_SYSTEM, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SYSTEM, value.trim()).apply() }

    /** True once the user has saved their own numbers at least once. */
    private val hasCustom: Boolean get() = prefs.contains(KEY_TEMP)

    /** The sampling settings in force now, resolved from preset or custom. */
    fun current(): SamplingSettings {
        if (presetName == CUSTOM && hasCustom) return readCustom()
        return SamplingPreset.fromName(presetName).settings
    }

    /** Stores explicit numbers and marks the active preset as CUSTOM. */
    fun saveCustom(s: SamplingSettings) {
        prefs.edit()
            .putString(KEY_PRESET, CUSTOM)
            .putFloat(KEY_TEMP, s.temp)
            .putInt(KEY_TOPK, s.topK)
            .putFloat(KEY_TOPP, s.topP)
            .putFloat(KEY_MINP, s.minP)
            .putFloat(KEY_REPEAT, s.repeatPenalty)
            .putInt(KEY_REPEAT_N, s.repeatLastN)
            .putInt(KEY_MAXTOK, s.maxTokens)
            .apply()
    }

    fun selectPreset(preset: SamplingPreset) {
        presetName = preset.name
    }

    /** Back to Auto, and the custom numbers are forgotten. */
    fun reset() {
        prefs.edit()
            .putString(KEY_PRESET, SamplingPreset.DEFAULT.name)
            .remove(KEY_TEMP).remove(KEY_TOPK).remove(KEY_TOPP)
            .remove(KEY_MINP).remove(KEY_REPEAT).remove(KEY_REPEAT_N).remove(KEY_MAXTOK)
            .apply()
    }

    private fun readCustom(): SamplingSettings {
        val d = SamplingPreset.DEFAULT.settings
        return SamplingSettings(
            temp = prefs.getFloat(KEY_TEMP, d.temp),
            topK = prefs.getInt(KEY_TOPK, d.topK),
            topP = prefs.getFloat(KEY_TOPP, d.topP),
            minP = prefs.getFloat(KEY_MINP, d.minP),
            repeatPenalty = prefs.getFloat(KEY_REPEAT, d.repeatPenalty),
            repeatLastN = prefs.getInt(KEY_REPEAT_N, d.repeatLastN),
            maxTokens = prefs.getInt(KEY_MAXTOK, d.maxTokens),
        )
    }

    private companion object {
        const val PREFS = "localmind_generation"
        const val CUSTOM = "CUSTOM"
        const val KEY_PRESET = "preset"
        const val KEY_SYSTEM = "system_prompt"
        const val KEY_TEMP = "temp"
        const val KEY_TOPK = "topk"
        const val KEY_TOPP = "topp"
        const val KEY_MINP = "minp"
        const val KEY_REPEAT = "repeat"
        const val KEY_REPEAT_N = "repeat_n"
        const val KEY_MAXTOK = "maxtok"
    }
}
