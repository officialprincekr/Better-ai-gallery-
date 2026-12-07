package com.localmind.app.ui

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.localmind.app.history.ChatRepository
import com.localmind.app.history.ChatSession
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/**
 * The chat history screen with a live search box. Built in code so it needs no
 * layout file. Tapping a chat opens it; the Delete button deletes it; Clear all
 * empties the store. The list rebuilds itself on every keystroke from
 * ChatRepository.search, so search and list are always consistent.
 */
object HistorySheet {

    fun show(
        context: Context,
        repo: ChatRepository,
        onOpen: (ChatSession) -> Unit,
    ) {
        val onSurface = 0xFFF5F3FA.toInt()
        val muted = 0xFFB9B5C3.toInt()
        val accent = 0xFFA78BFA.toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8))
        }

        val search = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "Search chats"
            setTextColor(onSurface)
            setHintTextColor(muted)
            textSize = 15f
        }
        root.addView(search)

        val listHolder = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroller = ScrollView(context).apply {
            addView(listHolder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 380),
            )
        }
        root.addView(scroller)

        val dialog = AlertDialog.Builder(context)
            .setTitle("History")
            .setView(root)
            .setNegativeButton("Clear all", null)
            .setPositiveButton("Close", null)
            .create()

        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

        fun rebuild(query: String) {
            listHolder.removeAllViews()
            val items = repo.search(query)
            if (items.isEmpty()) {
                listHolder.addView(TextView(context).apply {
                    this.text = if (query.isBlank()) "No saved chats yet." else "No chats match \"$query\"."
                    setTextColor(muted)
                    setPadding(0, dp(context, 20), 0, dp(context, 20))
                    gravity = Gravity.CENTER
                })
                return
            }
            for (session in items) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(context, 12), 0, dp(context, 12))
                }
                val textColumn = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    isClickable = true
                    setOnClickListener { onOpen(session); dialog.dismiss() }
                }
                textColumn.addView(TextView(context).apply {
                    this.text = session.title
                    setTextColor(onSurface)
                    textSize = 15f
                    maxLines = 1
                })
                textColumn.addView(TextView(context).apply {
                    this.text = "${session.messages.size} messages  \u00b7  ${fmt.format(Date(session.updatedAt))}"
                    setTextColor(muted)
                    textSize = 12f
                })
                val deleteButton = TextView(context).apply {
                    this.text = "Delete"
                    setTextColor(accent)
                    textSize = 13f
                    setPadding(dp(context, 12), 0, 0, 0)
                    setOnClickListener {
                        repo.delete(session.id)
                        rebuild(search.text.toString())
                    }
                }
                row.addView(textColumn)
                row.addView(deleteButton)
                listHolder.addView(row)
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = rebuild(s?.toString().orEmpty())
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                AlertDialog.Builder(context)
                    .setTitle("Clear all chats?")
                    .setMessage("This permanently deletes every saved chat on this device.")
                    .setPositiveButton("Clear all") { _, _ ->
                        repo.clear()
                        rebuild(search.text.toString())
                    }
                    .setNegativeButton("Keep", null)
                    .show()
            }
        }
        rebuild("")
        dialog.show()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
