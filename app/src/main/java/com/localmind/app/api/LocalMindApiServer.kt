package com.localmind.app.api

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.nanohttpd.NanoHTTPD
import org.nanohttpd.http.Request
import org.nanohttpd.http.Response
import org.nanohttpd.http.ResponseInfo
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * LocalMind API server - runs on localhost and exposes local model via HTTP
 * Runs on port 8080 by default, can be configured
 */
class LocalMindApiServer(private val context: Context) {

    private var server: NanoHTTPD? = null
    private var isRunning = false
    private val scope = CoroutineScope(Dispatchers.IO)

    /**
     * Starts the local API server on the given port
     * @param port Port to listen on (default 8080)
     * @return true if started successfully
     */
    fun start(port: Int = 8080): Boolean {
        if (isRunning) return true

        try {
            server = LocalMindHttpd(port, this@LocalMindApiServer)
            server.start()
            isRunning = true
            Log.i("LocalMindAPI", "Local API server started on port $port")
            return true
        } catch (e: IOException) {
            Log.e("LocalMindAPI", "Failed to start API server: ${e.message}", e)
            return false
        }
    }

    fun stop() {
        if (!isRunning) return
        try {
            server?.stop()
        } catch (e: Exception) {
            Log.e("LocalMindAPI", "Error stopping API server: ${e.message}", e)
        }
        server = null
        isRunning = false
    }

    fun running(): Boolean = isRunning
}

/**
 * NanoHTTPD request handler for LocalMind API
 */
private class LocalMindHttpd(port: Int, private val apiServer: LocalMindApiServer) : NanoHTTPD(port) {

    override fun serve(session: org.nanohttpd.IHTTPSession): Response {
        try {
            val uri = URI(session.uri)
            val path = uri.path
            val method = session.method.toString()

            Log.d("LocalMindAPI", "$method $path")

            return when {
                path == "/api/v1/chat" && method == "POST" -> handleChat(session)
                else -> Response.newFixedLength(404, "Not Found".toByteArray())
            }
        } catch (e: Exception) {
            Log.e("LocalMindAPI", "Error handling request: ${e.message}", e)
            return Response.newFixedLength(500, "Internal Server Error".toByteArray())
        }
    }

    private fun handleChat(session: org.nanohttpd.IHTTPSession): Response {
        try {
            // Read request body
            val bodyBuffer = java.io.ByteArrayOutputStream()
            session.body?.copyTo(bodyBuffer)
            val body = bodyBuffer.toString("UTF-8")

            val json = JSONObject(body)
            val prompt = json.optString("prompt", "")
            val maxTokens = json.optInt("max_tokens", 1024)

            if (prompt.isBlank()) {
                return Response.newFixedLength(400, "Missing prompt".toByteArray())
            }

            // Run generation synchronously - nanohttpd session is blocking
            return runBlocking {
                generateChatResponse(prompt, maxTokens)
            }
        } catch (e: Exception) {
            Log.e("LocalMindAPI", "Error processing chat request: ${e.message}", e)
            return Response.newFixedLength(500, "Error: ${e.message}".toByteArray())
        }
    }

    private fun generateChatResponse(prompt: String, maxTokens: Int): Response {
        try {
            // Get model path
            val modelStore = com.localmind.app.engine.ModelStore(apiServer.context)
            val modelPath = modelStore.lastModel()?.absolutePath ?: return Response.newFixedLength(404, "No model loaded".toByteArray())

            // Get engine instance from MainActivity (singleton pattern)
            val engine = com.localmind.app.ui.MainActivity.engineInstance
            if (engine == null || !engine.isLoaded) {
                return Response.newFixedLength(400, "Model not loaded".toByteArray())
            }

            // Format prompt
            val promptText = engine.formatPrompt(
                listOf(com.localmind.app.engine.Turn("user", prompt))
            )

            if (promptText.isBlank()) {
                return Response.newFixedLength(400, "Failed to format prompt".toByteArray())
            }

            // Generate response
            val sb = StringBuilder()
            engine.generate(promptText, maxTokens = maxTokens).collect { piece ->
                sb.append(piece)
            }

            val response = JSONObject()
            response.put("response", sb.toString())
            response.put("tokens", sb.length)

            return Response.newFixedLength(200, response.toString().toByteArray())
        } catch (e: Exception) {
            Log.e("LocalMindAPI", "Error generating response: ${e.message}", e)
            return Response.newFixedLength(500, "Error: ${e.message}".toByteArray())
        }
    }
}