package com.localmind.app.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import com.localmind.app.engine.SamplingPreset
import com.localmind.app.engine.SamplingSettings
import com.localmind.app.settings.GenerationSettingsStore
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The generation settings screen, built in code so it needs no layout file and
 * stays self-contained. Shows the four presets plus a Custom option, a stepper
 * (minus / value / plus) for each sampling number, the personalisation switch
 * with its instruction box, and a Reset button that returns to Auto without
 * closing the dialog.
 *
 * Editing any number switches the selection to Custom. Applying stores the
 * result and hands the settings back; it never reloads the model.
 */
object SettingsSheet {

    fun show(
        context: Context,
        store: GenerationSettingsStore,
        onApply: (SamplingSettings, String) -> Unit,
    ) {
        val accent = 0xFFA78BFA.toInt()
        val onSurface = 0xFFF5F3FA.toInt()
        val muted = 0xFFB9B5C3.toInt()

        // Working copy, seeded from whatever is in force now.
        var working = store.current()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 12), dp(context, 20), dp(context, 8))
        }

        fun label(text: String) = TextView(context).apply {
            this.text = text
            setTextColor(muted)
            textSize = 12f
            setPadding(0, dp(context, 14), 0, dp(context, 4))
        }

        // ---- preset spinner -------------------------------------------------
        val presets = SamplingPreset.entries
        val presetLabels = presets.map { it.label } + "Custom"
        val presetSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, presetLabels)
            setSelection(
                if (store.presetName == "CUSTOM") presetLabels.lastIndex
                else presets.indexOfFirst { it.name == store.presetName }.coerceAtLeast(0),
            )
        }

        // ---- steppers --------------------------------------------------------
        // Each returns a reader so Apply can collect the current values, and a
        // setter so choosing a preset can refresh every row at once.
        data class Stepper(val read: () -> Float, val set: (Float) -> Unit)

        val steppers = mutableMapOf<String, Stepper>()
        var suppress = false // true while a preset refreshes rows, to avoid loops

        fun stepperRow(
            key: String, caption: String, min: Float, max: Float, step: Float,
            decimals: Int, initial: Float,
        ): View {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cap = TextView(context).apply {
                text = caption
                setTextColor(onSurface)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val value = TextView(context).apply {
                setTextColor(accent)
                textSize = 15f
                gravity = Gravity.CENTER
                minWidth = dp(context, 64)
            }
            var v = initial.coerceIn(min, max)
            fun render() {
                value.text = if (decimals == 0) v.roundToInt().toString()
                else String.format(Locale.US, "%.${decimals}f", v)
            }
            render()
            fun minus() = TextView(context).apply {
                text = "\u2212"; setTextColor(onSurface); textSize = 22f
                gravity = Gravity.CENTER; minWidth = dp(context, 40)
                setOnClickListener {
                    v = (v - step).coerceIn(min, max); render()
                    if (!suppress) markCustom(presetSpinner, presetLabels.lastIndex)
                }
            }
            fun plus() = TextView(context).apply {
                text = "+"; setTextColor(onSurface); textSize = 20f
                gravity = Gravity.CENTER; minWidth = dp(context, 40)
                setOnClickListener {
                    v = (v + step).coerceIn(min, max); render()
                    if (!suppress) markCustom(presetSpinner, presetLabels.lastIndex)
                }
            }
            row.addView(cap)
            row.addView(minus())
            row.addView(value)
            row.addView(plus())
            steppers[key] = Stepper(read = { v }, set = { nv -> v = nv.coerceIn(min, max); render() })
            return row
        }

        root.addView(label("Preset"))
        root.addView(presetSpinner)
        root.addView(stepperRow("temp", "Temperature", 0f, 1.5f, 0.05f, 2, working.temp))
        root.addView(stepperRow("topk", "Top-K", 1f, 100f, 1f, 0, working.topK.toFloat()))
        root.addView(stepperRow("topp", "Top-P", 0.1f, 1f, 0.05f, 2, working.topP))
        root.addView(stepperRow("minp", "Min-P", 0f, 0.5f, 0.01f, 2, working.minP))
        root.addView(stepperRow("rep", "Repeat penalty", 1f, 1.5f, 0.01f, 2, working.repeatPenalty))
        root.addView(stepperRow("max", "Max reply tokens", 128f, 4096f, 128f, 0, working.maxTokens.toFloat()))

        // ---- personalisation --------------------------------------------------
        // The switch decides whether the instructions reach the model; the box
        // always holds the user's words, so turning it off never erases them.
        root.addView(label("Personalisation"))

        val personaSwitch = SwitchCompat(context).apply {
            text = "Personalized intelligence"
            setTextColor(onSurface)
            textSize = 14f
            isChecked = store.personaEnabled
        }
        root.addView(personaSwitch)

        val personaHint = TextView(context).apply {
            text = "Standing instructions sent with every message in every chat, " +
                "such as how to answer or which language to use."
            setTextColor(muted)
            textSize = 12f
            setPadding(0, dp(context, 2), 0, dp(context, 6))
        }
        root.addView(personaHint)

        val systemBox = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            // The user's own words, not the resolved prompt: reading the resolved
            // value would show an empty box whenever the switch is off, and Apply
            // would then save that emptiness over the text.
            setText(store.systemPromptText)
            hint = "e.g. Answer briefly and factually."
            setTextColor(onSurface)
            setHintTextColor(muted)
            textSize = 14f
            minLines = 2
        }
        root.addView(systemBox)

        fun renderPersonaState(on: Boolean) {
            systemBox.isEnabled = on
            systemBox.alpha = if (on) 1f else 0.45f
        }
        renderPersonaState(personaSwitch.isChecked)
        personaSwitch.setOnCheckedChangeListener { _, checked -> renderPersonaState(checked) }

        // Apply a preset's numbers to every stepper.
        fun applyPreset(s: SamplingSettings) {
            suppress = true
            steppers["temp"]?.set?.invoke(s.temp)
            steppers["topk"]?.set?.invoke(s.topK.toFloat())
            steppers["topp"]?.set?.invoke(s.topP)
            steppers["minp"]?.set?.invoke(s.minP)
            steppers["rep"]?.set?.invoke(s.repeatPenalty)
            steppers["max"]?.set?.invoke(s.maxTokens.toFloat())
            suppress = false
        }

        presetSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos < presets.size) applyPreset(presets[pos].settings)
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        }

        fun collect(): SamplingSettings = SamplingSettings(
            temp = steppers["temp"]!!.read(),
            topK = steppers["topk"]!!.read().roundToInt(),
            topP = steppers["topp"]!!.read(),
            minP = steppers["minp"]!!.read(),
            repeatPenalty = steppers["rep"]!!.read(),
            repeatLastN = working.repeatLastN,
            maxTokens = steppers["max"]!!.read().roundToInt(),
        )

        val scroller = ScrollView(context).apply { addView(root) }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Generation settings")
            .setView(scroller)
            .setPositiveButton("Apply", null)   // overridden below so it can read values
            .setNegativeButton("Reset", null)
            .setNeutralButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val result = collect()
                val selected = presetSpinner.selectedItemPosition
                if (selected < presets.size) store.selectPreset(presets[selected])
                else store.saveCustom(result)
                // Text first, then the switch, so the caller reads a settled store.
                store.systemPromptText = systemBox.text.toString()
                store.personaEnabled = personaSwitch.isChecked
                // The resolved prompt, so a caller warning about templates with no
                // system role stays quiet while personalisation is off.
                onApply(result, store.systemPrompt)
                dialog.dismiss()
            }
            // Reset returns the sampling numbers to Auto and refreshes the rows,
            // staying open. Personalisation is left alone on purpose: it is the
            // user's writing, and losing it to a sampling reset would surprise.
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                store.reset()
                presetSpinner.setSelection(presets.indexOf(SamplingPreset.DEFAULT))
                applyPreset(SamplingPreset.DEFAULT.settings)
            }
        }
        dialog.show()
    }

    private fun markCustom(spinner: Spinner, customIndex: Int) {
        if (spinner.selectedItemPosition != customIndex) spinner.setSelection(customIndex)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
