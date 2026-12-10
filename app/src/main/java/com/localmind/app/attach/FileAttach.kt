package com.localmind.app.attach

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.charset.StandardCharsets

/**
 * Reads a text or code file picked by the user and turns it into a short
 * attachment the model can read. Images, audio, video and PDFs are refused
 * here because the current engine is text-only; those require separate
 * extraction and belong to a later bundle.
 *
 * The content is trimmed to a safe size so one file cannot flood the
 * context window. The limit is deliberately small for 2 KB-class on-device
 * models that already run close to their context on every reply.
 */
object FileAttach {

    /** 48 KB of text is close to the 2 KB-class context ceiling. */
    const val MAX_BYTES: Int = 48 * 1024

    data class Attachment(
        val name: String,
        val content: String,
        val bytes: Long,
        val truncated: Boolean,
    )

    sealed interface Result {
        data class Success(val attachment: Attachment) : Result
        data class TooLarge(val limit: Int) : Result
        data class Unsupported(val mime: String?) : Result
        data class Failed(val reason: String) : Result
    }

    private val allowedExts: Set<String> = setOf(
        "txt", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yaml", "yml",
        "ini", "toml", "env", "conf", "properties", "html", "htm", "css",
        "js", "ts", "tsx", "jsx", "mjs", "py", "rb", "go", "rs", "java",
        "kt", "kts", "swift", "c", "h", "cc", "hh", "cpp", "hpp", "cxx",
        "cs", "php", "sh", "bash", "zsh", "sql", "gradle", "pro", "proto",
    )

    private val textishMimes: Set<String> = setOf(
        "application/json",
        "application/xml",
        "application/javascript",
        "application/x-sh",
        "application/x-yaml",
    )

    fun read(context: Context, uri: Uri): Result {
        val name: String = displayName(context, uri) ?: "attachment.txt"
        val ext: String = name.substringAfterLast('.', "").lowercase()
        val mime: String? = context.contentResolver.getType(uri)
        val looksText: Boolean = ext in allowedExts ||
            mime?.startsWith("text/") == true ||
            mime in textishMimes
        if (!looksText) return Result.Unsupported(mime)

        val bytes: ByteArray = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrElse { return Result.Failed(it.message ?: it.toString()) }
            ?: return Result.Failed("empty stream")

        // Hard refuse huge files so we never hold megabytes of text in RAM.
        if (bytes.size > MAX_BYTES * 8) return Result.TooLarge(MAX_BYTES)

        val raw: String = String(bytes, StandardCharsets.UTF_8)
        val cleaned: String = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n')
        val truncated: Boolean = cleaned.length > MAX_BYTES
        val content: String = if (truncated) {
            cleaned.substring(0, MAX_BYTES) + "\n...\n[truncated at " + (MAX_BYTES / 1024) + " KB]"
        } else cleaned

        return Result.Success(
            Attachment(
                name = name,
                content = content,
                bytes = bytes.size.toLong(),
                truncated = truncated,
            )
        )
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        }
}
