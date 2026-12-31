package com.localmind.app.skills

import android.content.Context

/**
 * A declarative, non-executable custom skill imported from a GitHub link
 * (`skill.json` or `SKILL.md`). Contains only prompt data — never runnable code.
 *
 * Once imported and saved locally, it runs 100% offline with the loaded LLM.
 */
data class PromptSkill(
    override val id: String,
    override val displayName: String,
    override val description: String,
    override val example: String,
    val systemPrompt: String,
    val sourceUrl: String = "",
    override val connectivity: SkillConnectivity = SkillConnectivity.OFFLINE,
    override val keywords: List<String> = emptyList(),
) : Skill {

    override suspend fun execute(context: Context, input: String): SkillResult {
        // Execution is handled by MainActivity through LlamaEngine using systemPrompt.
        return SkillResult(
            ok = true,
            title = displayName,
            content = input.ifBlank { description },
        )
    }
}
