package com.localmind.app.skills

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Skill interface - defines what a skill does
 * Each skill handles its own logic and UI (if any)
 */
interface Skill {
    /**
     * Execute the skill with given parameters
     * @param context Android context
     * @param params Parameters for the skill (varargs)
     * @return Flow of results or final result
     */
    fun execute(context: Context, *params: Any): Flow<Any>
}

/**
 * Skill Manager - handles skill execution and mediation
 */
class SkillManager(private val context: Context) {

    private val skills = mutableMapOf<String, Skill>()
    private val lifecycleScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    init {
        // Register built-in skills
        registerSkill("search", SearchSkill())
        registerSkill("calc", CalculatorSkill())
        registerSkill("weather", WeatherSkill())
        registerSkill("info", InfoSkill())
        registerSkill("help", HelpSkill())
    }

    fun registerSkill(name: String, skill: Skill) {
        skills[name] = skill
    }

    fun executeSkill(name: String, params: Any?): Flow<Any> {
        val skill = skills[name] ?: throw IllegalArgumentException("Skill '$name' not found")
        return lifecycleScope.launch {
            skill.execute(context, *params as AnyArray)
        }
    }

    fun getSkills(): Map<String, Skill> = skills.toMap()
}