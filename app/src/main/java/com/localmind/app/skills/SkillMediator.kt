package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * SkillMediator - AI mediator that analyzes user commands
 * and routes them to the appropriate skill
 *
 * Modes:
 * - AUTO: Automatically detect and apply skills
 * - MANUAL: User must explicitly specify skill name
 * - PROMPT: Ask user for confirmation before applying skill
 */
enum class MediatorMode { AUTO, MANUAL, PROMPT }

class SkillMediator(private val context: Context, private val skillManager: SkillManager) {

    var mode: MediatorMode = MediatorMode.AUTO

    // Keywords that trigger skills
    private val skillKeywords = mapOf(
        "search" to listOf("search", "google", "look up", "find", "browse"),
        "calc" to listOf("calculate", "compute", "math", "add", "subtract", "multiply", "divide", "plus", "minus"),
        "weather" to listOf("weather", "temperature", "forecast", "climate"),
        "info" to listOf("info", "device", "app", "package", "system"),
        "help" to listOf("help", "skills", "commands", "features")
    )

    /**
     * Analyzes user input and determines if a skill should be applied
     * @param input User's command text
     * @return MediatorResult with detected skill or null
     */
    fun analyze(input: String): MediatorResult {
        val lowerInput = input.lowercase()

        for ((skillName, keywords) in skillKeywords) {
            for (keyword in keywords) {
                if (lowerInput.contains(keyword)) {
                    return MediatorResult(skillName, input)
                }
            }
        }

        return MediatorResult(null, input)
    }

    /**
     * Execute skill based on mediator mode
     * @param input User's input text
     * @param onResult Callback with result
     */
    fun processInput(input: String, onResult: (MediatorResult) -> Unit) {
        val result = analyze(input)

        when (mode) {
            MediatorMode.AUTO -> {
                if (result.skillName != null) {
                    executeSkill(result)
                    onResult(result.copy(applied = true))
                } else {
                    onResult(result.copy(applied = false))
                }
            }
            MediatorMode.MANUAL -> {
                // Only apply if explicitly requested
                if (result.skillName != null && input.contains(skillName)) {
                    executeSkill(result)
                    onResult(result.copy(applied = true))
                } else {
                    onResult(result.copy(applied = false))
                }
            }
            MediatorMode.PROMPT -> {
                if (result.skillName != null) {
                    onResult(result.copy(needsConfirmation = true))
                } else {
                    onResult(result.copy(applied = false))
                }
            }
        }
    }

    private fun executeSkill(result: MediatorResult) {
        val skillName = result.skillName ?: return
        val params = extractParams(skillName, result.input)

        val skill = skillManager.getSkills()[skillName] ?: return
        skill.execute(context, *params.toTypedArray())
    }

    private fun extractParams(skillName: String, input: String): List<Any> {
        return when (skillName) {
            "calc" -> listOf(parseCalcParams(input))
            "search" -> listOf(extractSearchQuery(input))
            "weather" -> listOf(extractWeatherLocation(input))
            "info" -> emptyList()
            "help" -> emptyList()
            else -> emptyList()
        }
    }

    private fun parseCalcParams(input: String): Any {
        // Simple extraction: "add 5 and 3" → {"operation": "add", "a": 5, "b": 3}
        val lower = input.lowercase()
        val operation = when {
            lower.contains("add") -> "add"
            lower.contains("subtract") -> "subtract"
            lower.contains("multiply") -> "multiply"
            lower.contains("divide") -> "divide"
            lower.contains("power") -> "power"
            else -> "add"
        }

        // Extract numbers from input
        val numbers = input.regex(Regex("-?\\d+(\\.\\d+)?"))
            .map { it.value.toDouble() }

        val a = numbers.firstOrNull() ?: 0.0
        val b = numbers.getOrNull(1) ?: 0.0

        return JSONObject()
            .put("operation", operation)
            .put("a", a)
            .put("b", b)
    }

    private fun extractSearchQuery(input: String): String {
        val keywords = listOf("search", "google", "look up", "find", "browse")
        var query = input
        for (kw in keywords) {
            query = query.replace(kw, "", ignoreCase = true)
        }
        return query.trim()
    }

    private fun extractWeatherLocation(input: String): String {
        // Simple extraction - after "weather" keyword
        val lower = input.lowercase()
        val idx = lower.indexOf("weather")
        if (idx >= 0) {
            return input.substring(idx + 7).trim()
        }
        return input
    }
}

/**
 * Result of mediator analysis
 */
data class MediatorResult(
    val skillName: String?,
    val input: String,
    val applied: Boolean = false,
    val needsConfirmation: Boolean = false
)