package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * HelpSkill - lists available skills and their usage
 * Works offline
 */
class HelpSkill : Skill {

    override fun execute(context: Context, *params: Any): Flow<Any> {
        return flow {
            val helpText = """
            Available Skills:
            • calc - Calculator (add, subtract, multiply, divide)
              Example: "add 5 and 3"
            • search - Web search
              Example: "search weather forecast"
            • weather - Weather info (requires internet)
              Example: "weather Delhi"
            • info - Device info
              Example: "device info"
            • help - Show this help

            Mediator Modes:
            • AUTO - Automatically apply skills
            • MANUAL - Manual skill selection
            • PROMPT - Ask before applying
            """.trimIndent()

            emit(helpText)
        }
    }
}