package com.localmind.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.localmind.app.engine.Accelerator
import com.localmind.app.engine.LlamaEngine
import com.localmind.app.engine.Turn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Proves the engine actually runs: it loads a real GGUF model pushed to
 * /data/local/tmp/smoke.gguf by CI and checks that tokens come out. This is the
 * test that would have caught every "Load failed" build, because it exercises
 * the native path end to end rather than only compiling it.
 */
@RunWith(AndroidJUnit4::class)
class EngineSmokeTest {

    private val modelPath = "/data/local/tmp/smoke.gguf"

    @Test
    fun loadsAndGenerates() = runBlocking {
        assumeTrue("no test model at $modelPath", File(modelPath).exists())

        val engine = LlamaEngine()
        assertNull("native library must load", LlamaEngine.loadError)
        engine.init()

        val result = engine.load(modelPath, Accelerator.CPU, threads = 2)
        assertTrue("model must load on CPU: ${result.error}", result.ok)

        val prompt = engine.formatPrompt(listOf(Turn("user", "Say hello in one short sentence.")))
        assertTrue("template must produce a prompt", prompt.isNotBlank())

        val pieces = engine.generate(prompt, maxTokens = 24).toList()
        val text = pieces.joinToString("")
        assertTrue("engine must emit at least one token", text.isNotEmpty())

        engine.unload()
    }
}
