package com.localmind.app.ui

import android.app.Activity
import android.content.Context
import android.os.StatFs
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.localmind.app.R
import com.localmind.app.speech.ReadAloud
import java.io.File
import java.util.Locale

/**
 * Shows what the imported models are costing in storage, and lets them go.
 *
 * Imported GGUF files are copied into app storage because llama.cpp has to
 * memory-map a real path, so a few models quietly occupy several gigabytes
 * with nothing in the UI admitting it. This sheet is the admission, and the
 * delete button is the way out.
 *
 * Reading speed lives here too rather than in generation settings: it changes
 * how the app sounds, not how the model thinks.
 */
object ModelStorageSheet {

    /**
     * @param onDeleted receives the deleted file, so a caller whose engine is
     *   holding that exact model can unload it instead of pointing at a path
     *   that no longer exists.
     */
    fun show(
        activity: Activity,
        modelsDir: File,
        currentModelPath: String?,
        speech: ReadAloud,
        onDeleted: (File) -> Unit,
    ) {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(activity, 22), pad(activity, 8), pad(activity, 22), pad(activity, 8))
        }

        body.addView(heading(activity, "Read aloud speed"))
        val rateLabel = TextView(activity).apply {
            text = rateText(speech.rate)
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_variant))
            textSize = 12f
        }
        body.addView(rateLabel)
        // The bar carries 0.5x to 2.0x in 0.1 steps, so it is stored as
        // progress 0..15 and converted on both sides.
        body.addView(SeekBar(activity).apply {
            max = 15
            progress = ((speech.rate - 0.5f) * 10f).toInt().coerceIn(0, 15)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    val rate = 0.5f + value / 10f
                    speech.rate = rate
                    rateLabel.text = rateText(rate)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        })

        body.addView(heading(activity, "Imported models"))

        val files = modelsDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("gguf", true) }
            ?.sortedByDescending { it.length() }
            .orEmpty()

        if (files.isEmpty()) {
            body.addView(note(activity, "No models imported yet."))
        } else {
            val used = files.sumOf { it.length() }
            val free = runCatching { StatFs(modelsDir.path).availableBytes }.getOrDefault(0L)
            body.addView(note(activity, "${fmt(used)} used by ${files.size} model" +
                (if (files.size == 1) "" else "s") + "  ·  ${fmt(free)} free on this phone"))
            files.forEach { file ->
                body.addView(modelRow(activity, file, currentModelPath, onDeleted))
            }
        }

        AlertDialog.Builder(activity)
            .setTitle("Models and speech")
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.diagnostics_close, null)
            .show()
    }

    private fun modelRow(
        activity: Activity,
        file: File,
        currentModelPath: String?,
        onDeleted: (File) -> Unit,
    ): LinearLayout {
        val inUse = file.absolutePath == currentModelPath
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, pad(activity, 10), 0, pad(activity, 10))
        }
        row.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(activity).apply {
                text = file.name + if (inUse) "  ·  in use" else ""
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
                textSize = 14f
            })
            addView(TextView(activity).apply {
                text = fmt(file.length())
                setTextColor(ContextCompat.getColor(activity, R.color.on_surface_variant))
                textSize = 12f
            })
        })
        row.addView(TextView(activity).apply {
            text = "Delete"
            setTextColor(ContextCompat.getColor(activity, R.color.brand))
            textSize = 14f
            isClickable = true
            setPadding(pad(activity, 12), pad(activity, 6), 0, pad(activity, 6))
            setOnClickListener { confirmDelete(activity, file, inUse, onDeleted, this@apply) }
        })
        return row
    }

    private fun confirmDelete(
        activity: Activity,
        file: File,
        inUse: Boolean,
        onDeleted: (File) -> Unit,
        deleteButton: TextView,
    ) {
        val warning = if (inUse) {
            "\n\nThis model is loaded right now. Deleting it unloads it, and chat stops " +
                "until another model is chosen."
        } else {
            ""
        }
        AlertDialog.Builder(activity)
            .setTitle("Delete this model?")
            .setMessage("${file.name} (${fmt(file.length())}) will be removed from this " +
                "phone. The chats it wrote are kept.$warning")
            .setPositiveButton("Delete") { _, _ ->
                if (file.delete()) {
                    deleteButton.text = "Deleted"
                    deleteButton.isClickable = false
                    onDeleted(file)
                } else {
                    deleteButton.text = "Could not delete"
                }
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    private fun heading(context: Context, text: String) = TextView(context).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
        textSize = 12f
        setPadding(0, pad(context, 14), 0, pad(context, 4))
    }

    private fun note(context: Context, text: String) = TextView(context).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
        textSize = 12f
        setPadding(0, 0, 0, pad(context, 4))
    }

    private fun rateText(rate: Float): String =
        String.format(Locale.US, "%.1fx — 1.0x is the voice's normal speed", rate)

    private fun pad(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / 1048576.0)
        else -> "$bytes B"
    }
}
