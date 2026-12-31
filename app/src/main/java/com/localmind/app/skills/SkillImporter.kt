package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class SkillImportResult(
    val ok: Boolean,
    val skill: PromptSkill? = null,
    val error: String = "",
)

/**
 * Safely imports declarative prompt skills (`skill.json` or `SKILL.md`) from
 * GitHub URLs and persists them atomically in app-private storage.
 *
 * Reliability & security guardrails:
 * - HTTPS only, restricted to GitHub hosts (`github.com`, `raw.githubusercontent.com`, `gist.githubusercontent.com`).
 * - Strict timeouts (5s connect / 8s read) and a 64 KB response size cap.
 * - Rejects executable code; parses only metadata + `systemPrompt`.
 * - Atomic temp-file write + rename so interrupted saves never corrupt stored skills.
 * - Blocks collisions with built-in skill IDs.
 */
class SkillImporter(
    private val context: Context,
    private val reservedIds: Set<String>,
) {
    private val storeFile: File
        get() = File(context.filesDir, "imported_skills.json")

    fun loadAll(): List<PromptSkill> {
        val file = storeFile
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val skill = fromJson(obj, "") ?: continue
                    if (skill.id !in reservedIds) add(skill)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun remove(skillId: String): Boolean {
        val current = loadAll()
        val updated = current.filterNot { it.id == skillId }
        if (updated.size == current.size) return false
        saveAll(updated)
        return true
    }

    suspend fun importFromUrl(rawInputUrl: String): SkillImportResult = withContext(Dispatchers.IO) {
        val normalized = normalizeGitHubRawUrl(rawInputUrl.trim())
            ?: return@withContext SkillImportResult(
                ok = false,
                error = "Only HTTPS links from github.com, raw.githubusercontent.com, or gist.githubusercontent.com are supported.",
            )

        val body = fetchWithLimits(normalized)
            ?: return@withContext SkillImportResult(
                ok = false,
                error = "Could not download skill file (check URL, size <= 64 KB, and internet connection).",
            )

        val parsed = if (body.trimStart().startsWith("{")) {
            parseJsonSkill(body, normalized)
        } else {
            parseMarkdownSkill(body, normalized)
        } ?: return@withContext SkillImportResult(
            ok = false,
            error = "Invalid skill format. Provide a valid skill.json or SKILL.md with name/description and prompt.",
        )

        if (parsed.id in reservedIds) {
            return@withContext SkillImportResult(
                ok = false,
                error = "Skill ID '${parsed.id}' conflicts with a built-in skill.",
            )
        }

        val current = loadAll().filterNot { it.id == parsed.id }
        saveAll(current + parsed)
        SkillImportResult(ok = true, skill = parsed)
    }

    private fun saveAll(skills: List<PromptSkill>) {
        val arr = JSONArray()
        for (s in skills) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("displayName", s.displayName)
                    .put("description", s.description)
                    .put("example", s.example)
                    .put("systemPrompt", s.systemPrompt)
                    .put("sourceUrl", s.sourceUrl)
                    .put("connectivity", s.connectivity.name),
            )
        }
        val target = storeFile
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun parseJsonSkill(raw: String, sourceUrl: String): PromptSkill? =
        runCatching { fromJson(JSONObject(raw), sourceUrl) }.getOrNull()

    private fun fromJson(obj: JSONObject, fallbackUrl: String): PromptSkill? {
        val rawId = obj.optString("id", obj.optString("name", ""))
        val id = sanitizeId(rawId) ?: return null
        val displayName = obj.optString("displayName", obj.optString("name", id))
            .trim().take(48).ifEmpty { id }
        val description = obj.optString("description", "Custom imported skill")
            .trim().take(160).ifEmpty { "Custom imported skill" }
        val systemPrompt = obj.optString("systemPrompt", obj.optString("prompt", ""))
            .trim().take(MAX_PROMPT_CHARS)
        if (systemPrompt.isEmpty()) return null
        val example = obj.optString("example", "/$id hello")
            .trim().take(80).ifEmpty { "/$id hello" }
        val sourceUrl = obj.optString("sourceUrl", fallbackUrl).trim()
        return PromptSkill(
            id = id,
            displayName = displayName,
            description = description,
            example = example,
            systemPrompt = systemPrompt,
            sourceUrl = sourceUrl,
            connectivity = SkillConnectivity.OFFLINE,
        )
    }

    private fun parseMarkdownSkill(raw: String, sourceUrl: String): PromptSkill? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("---")) return null
        val endIdx = trimmed.indexOf("\n---", startIndex = 3)
        if (endIdx < 0) return null

        val frontmatter = trimmed.substring(3, endIdx).lines()
        val body = trimmed.substring(endIdx + 4).trim().take(MAX_PROMPT_CHARS)
        if (body.isEmpty()) return null

        var name = ""
        var description = ""
        var example = ""
        for (line in frontmatter) {
            val sep = line.indexOf(':')
            if (sep <= 0) continue
            val key = line.substring(0, sep).trim().lowercase()
            val value = line.substring(sep + 1).trim().trim('"', '\'')
            when (key) {
                "name", "id" -> if (name.isEmpty()) name = value
                "description" -> description = value
                "example" -> example = value
            }
        }

        val id = sanitizeId(name) ?: return null
        val displayName = name.trim().take(48).ifEmpty { id }
        val desc = description.trim().take(160).ifEmpty { "Imported SKILL.md prompt skill" }
        val ex = example.trim().take(80).ifEmpty { "/$id hello" }
        return PromptSkill(
            id = id,
            displayName = displayName,
            description = desc,
            example = ex,
            systemPrompt = body,
            sourceUrl = sourceUrl,
            connectivity = SkillConnectivity.OFFLINE,
        )
    }

    private fun fetchWithLimits(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "LocalMind-Android")
            if (conn.responseCode !in 200..299) return null

            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_SKILL_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8")
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val MAX_SKILL_BYTES = 64 * 1024
        private const val MAX_PROMPT_CHARS = 4000
        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "raw.githubusercontent.com",
            "gist.githubusercontent.com",
        )

        internal fun sanitizeId(raw: String): String? {
            val cleaned = raw.trim().lowercase()
                .replace(Regex("[^a-z0-9_-]+"), "-")
                .trim('-', '_')
                .take(32)
            return cleaned.takeIf { it.isNotEmpty() && it[0].isLetterOrDigit() }
        }

        internal fun normalizeGitHubRawUrl(rawUrl: String): String? {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
            if (!"https".equals(uri.scheme, ignoreCase = true)) return null
            val host = uri.host?.lowercase() ?: return null
            if (host !in ALLOWED_HOSTS) return null

            if (host == "github.com") {
                val path = uri.path.orEmpty()
                val match = Regex("^/([^/]+)/([^/]+)/blob/(.+)$").matchEntire(path)
                    ?: return null
                val owner = match.groupValues[1]
                val repo = match.groupValues[2]
                val rest = match.groupValues[3]
                return "https://raw.githubusercontent.com/$owner/$repo/$rest"
            }
            return rawUrl
        }
    }
}
