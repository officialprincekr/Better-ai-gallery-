package com.localmind.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.localmind.app.engine.Accelerator
import com.localmind.app.engine.LlamaEngine
import com.localmind.app.engine.Turn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream

/**
 * Proves the engine runs end to end: loads a real GGUF model that CI pushed to
 * /data/local/tmp/smoke.gguf and checks tokens come out. The file is streamed
 * through the shell into the app's cache, because app sandboxes may not be
 * allowed to read /data/local/tmp directly.
 */
@RunWith(AndroidJUnit4::class)
class EngineSmokeTest {

    private fun stageModel(): File {
        val instr = InstrumentationRegistry.getInstrumentation()
        val dest = File(instr.targetContext.cacheDir, "smoke.gguf")
        val pfd = instr.uiAutomation.executeShellCommand("cat /data/local/tmp/smoke.gguf")
        FileInputStream(pfd.fileDescriptor).use { input ->
            dest.outputStream().use { input.copyTo(it, 1 shl 16) }
        }
        pfd.close()
        return dest
    }

    @Test
    fun loadsAndGenerates() = runBlocking {
        val model = stageModel()
        assertTrue("test model was not staged (size ${model.length()})", model.length() > 100_000)

        assertNull("native library must load", LlamaEngine.loadError)
        val engine = LlamaEngine()
        engine.init()

        val result = engine.load(model.absolutePath, Accelerator.CPU, threads = 2)
        assertTrue("model must load on CPU: ${result.error}", result.ok)

        val prompt = engine.formatPrompt(listOf(Turn("user", "Once upon a time")))
        assertTrue("template must produce a prompt", prompt.isNotBlank())

        val text = engine.generate(prompt, maxTokens = 24).toList().joinToString("")
        assertTrue("engine must emit at least one token", text.isNotEmpty())
        android.util.Log.i("localmind", "SMOKE OUTPUT: $text")

        engine.unload()
        model.delete()
    }
}
