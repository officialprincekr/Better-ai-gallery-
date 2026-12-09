package com.localmind.app.engine

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.File

/** Copies imported GGUF files into app storage and remembers the last one. */
class ModelStore(private val context: Context) {

    private fun dir(): File =
        (context.getExternalFilesDir("models") ?: File(context.filesDir, "models"))
            .apply { mkdirs() }

    /**
     * Public handle to the models directory, for screens that list or delete
     * imported files (ModelStorageSheet). Same directory dir() uses internally.
     */
    fun modelsDir(): File = dir()

    sealed interface ImportResult {
        data class Success(val file: File) : ImportResult
        data class NotEnoughSpace(val needed: Long, val free: Long) : ImportResult
        data class Truncated(val copied: Long, val expected: Long) : ImportResult
        data class Failed(val reason: String) : ImportResult
    }

    fun lastModel(): File? =
        dir().listFiles()
            ?.filter { it.isFile && it.length() > 0 && it.extension.equals("gguf", true) }
            ?.maxByOrNull { it.lastModified() }

    /**
     * Copies [uri] into app storage. llama.cpp memory-maps a real path, so the
     * model cannot stay behind a content provider. The size checks turn the old
     * silent "load failed" (really a short copy) into a clear message.
     */
    fun import(uri: Uri): ImportResult {
        val name = (displayName(uri) ?: "model.gguf").let {
            if (it.endsWith(".gguf", true)) it else "$it.gguf"
        }
        val expected = size(uri)
        val free = StatFs(dir().path).availableBytes
        if (expected > 0 && free < expected + (64L shl 20)) {
            return ImportResult.NotEnoughSpace(expected, free)
        }

        val dest = File(dir(), name)
        val copied = runCatching {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Android could not open that file" }
                dest.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
            dest.length()
        }.getOrElse {
            dest.delete()
            return ImportResult.Failed(it.message ?: it.toString())
        }

        if (copied <= 0L || (expected > 0 && copied != expected)) {
            dest.delete()
            return ImportResult.Truncated(maxOf(copied, 0), expected)
        }
        dest.setLastModified(System.currentTimeMillis())
        return ImportResult.Success(dest)
    }

    private fun displayName(uri: Uri): String? =
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        }

    private fun size(uri: Uri): Long =
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.SIZE)
            if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getLong(i) else -1L
        } ?: -1L
}
