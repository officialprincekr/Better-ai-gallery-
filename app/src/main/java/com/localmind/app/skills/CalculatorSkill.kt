package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * CalculatorSkill - performs basic arithmetic operations
 * Works entirely offline
 */
class CalculatorSkill : Skill {

    private val operations = mapOf(
        "add" to { a: Double, b: Double -> a + b },
        "subtract" to { a: Double, b: Double -> a - b },
        "multiply" to { a: Double, b: Double -> a * b },
        "divide" to { a: Double, b: Double -> if (b != 0) a / b else Double.NaN },
        "power" to { a: Double, b: Double -> Math.pow(a, b) },
        "modulo" to { a: Double, b: Double -> a % b }
    )

    override fun execute(context: Context, *params: Any): Flow<Any> {
        return flow {
            val args = parseParams(params)
            val op = args["operation"] as? String ?: throw IllegalArgumentException("Missing operation")
            val a = args["a"] as? Double ?: throw IllegalArgumentException("Missing operand a")
            val b = args["b"] as? Double ?: throw IllegalArgumentException("Missing operand b")

            val result = operations[op]?.let { it(a, b) }
                ?: throw IllegalArgumentException("Unknown operation: $op")

            emit(result)
            emit(mapOf(
                "operation" to op,
                "a" to a,
                "b" to b,
                "result" to result
            ))
        }
    }

    private fun parseParams(params: Any?): Map<String, Any> = when (params) {
        is Map<String, Any> -> params
        is String -> {
            // Parse JSON string
            try {
                val json = JSONObject(params)
                mapOf(
                    "operation" to json.optString("operation"),
                    "a" to json.optDouble("a"),
                    "b" to json.optDouble("b")
                )
            } catch (e: Exception) {
                emptyMap()
            }
        }
        else -> emptyMap()
    }
}