package com.localmind.app.skills

import android.content.Context

/**
 * Single authoritative registry and executor for LocalMind skills.
 *
 * Enforces offline/online gating so online skills never fail silently or hang
 * when the device has no validated internet connection.
 */
class SkillManager(private val context: Context) {

    private val skills = linkedMapOf<String, Skill>()
    private val builtInIds: Set<String>
    val notesDb = NotesDb(context)
    private val importer: SkillImporter

    init {
        registerSkill(CalculatorSkill())
        registerSkill(ConvertSkill())
        registerSkill(TimerSkill())
        registerSkill(NoteSkill(notesDb))
        registerSkill(NotesListSkill(notesDb))
        registerSkill(InfoSkill())
        registerSkill(HelpSkill { allSkills() })
        registerSkill(SearchSkill())
        registerSkill(WeatherSkill())
        builtInIds = skills.keys.toSet()
        importer = SkillImporter(context, builtInIds)
        reloadCustomSkills()
    }

    fun reloadCustomSkills() {
        val toRemove = skills.keys.filter { it !in builtInIds }
        toRemove.forEach { skills.remove(it) }
        for (custom in importer.loadAll()) {
            if (custom.id !in builtInIds) {
                skills[custom.id] = custom
            }
        }
    }

    suspend fun importFromGitHub(url: String): SkillImportResult {
        val res = importer.importFromUrl(url)
        if (res.ok && res.skill != null) {
            skills[res.skill.id] = res.skill
        }
        return res
    }

    fun removeCustomSkill(skillId: String): Boolean {
        if (skillId in builtInIds) return false
        val removed = importer.remove(skillId)
        if (removed) skills.remove(skillId)
        return removed
    }

    fun isCustomSkill(skill: Skill): Boolean = skill is PromptSkill && skill.id !in builtInIds

    fun registerSkill(skill: Skill) {
        skills[skill.id] = skill
    }

    fun getSkill(id: String): Skill? = skills[id]

    fun allSkills(): List<Skill> = skills.values.toList()

    fun isAvailable(skill: Skill, isOnline: Boolean): Boolean =
        skill.connectivity == SkillConnectivity.OFFLINE || isOnline

    suspend fun execute(skillId: String, input: String, isOnline: Boolean): SkillResult {
        val skill = skills[skillId]
            ?: return SkillResult(
                ok = false,
                title = "Skills",
                content = "Unknown skill: $skillId",
            )

        if (!isAvailable(skill, isOnline)) {
            return SkillResult(
                ok = false,
                title = skill.displayName,
                content = "Internet connection is required to use ${skill.displayName}.",
                offlineBlocked = true,
            )
        }

        return runCatching { skill.execute(context, input) }
            .getOrElse { err ->
                SkillResult(
                    ok = false,
                    title = skill.displayName,
                    content = err.message ?: "Skill execution failed.",
                )
            }
    }
}
