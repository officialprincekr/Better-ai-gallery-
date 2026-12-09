package com.localmind.app.skills

/**
 * Chooses one short instruction for the question being asked.
 *
 * The obvious design, writing every rule into the system prompt, is the wrong
 * one here. A 2B model keeps only a small context, and a long preamble both
 * eats that context and pulls the reply towards whichever rule was listed
 * first. So the router scores the question against a handful of skills and
 * appends at most one line, or nothing at all when no skill clearly fits.
 *
 * Matching is plain keyword scoring. There is no second model to load, no
 * file to download and no network call, so this costs no APK size, no RAM and
 * no permission. The trade-off is honest: a skill is only found when the
 * question uses words the skill lists.
 */
object SkillRouter {

    /**
     * One routable skill.
     *
     * [instruction] is what the model is actually told, and it is deliberately
     * one or two sentences: anything longer starts competing with the user's
     * own question.
     */
    data class Skill(
        val id: String,
        val title: String,
        val triggers: List<String>,
        val instruction: String,
    )

    /**
     * The routable set.
     *
     * Every entry exists to make the answer easier to use, not to change what
     * the model knows. Each one asks for the paste-ready part to arrive inside
     * a fenced block, which is exactly what the renderer turns into a card
     * with its own copy button.
     */
    val SKILLS: List<Skill> = listOf(
        Skill(
            id = "whatsapp",
            title = "Message writer",
            triggers = listOf(
                "whatsapp", "message", "msg", "text my", "reply to", "sms",
                "telegram", "dm", "notice", "invite",
            ),
            instruction = "Put only the final message the user will send inside a fenced " +
                "block tagged whatsapp. Keep any explanation outside that block.",
        ),
        Skill(
            id = "email",
            title = "Email writer",
            triggers = listOf("email", "e-mail", "mail to", "subject line", "cover letter"),
            instruction = "Put only the final email, subject line included, inside a fenced " +
                "block tagged email. Keep any explanation outside that block.",
        ),
        Skill(
            id = "plan",
            title = "Planner",
            triggers = listOf(
                "plan", "schedule", "timetable", "roadmap", "routine",
                "study plan", "day by day", "week by week",
            ),
            instruction = "Put the plan itself inside a fenced block tagged plan, as dated or " +
                "numbered lines. Keep any explanation outside that block.",
        ),
        Skill(
            id = "checklist",
            title = "Checklist",
            triggers = listOf("checklist", "steps", "step by step", "to-do", "todo", "procedure"),
            instruction = "Put the steps inside a fenced block tagged checklist, one step per " +
                "line. Keep any explanation outside that block.",
        ),
        Skill(
            id = "code",
            title = "Code helper",
            triggers = listOf(
                "code", "function", "script", "program", "kotlin", "java", "python",
                "javascript", "sql", "regex", "bug", "error", "compile",
            ),
            instruction = "Put every piece of code inside a fenced block tagged with its " +
                "language. Explain in plain sentences outside the block.",
        ),
        Skill(
            id = "maths",
            title = "Maths tutor",
            triggers = listOf(
                "solve", "prove", "derivative", "integral", "equation", "theorem",
                "calculate", "simplify", "factorise", "factorize", "trigonometry",
                "probability", "sin ", "cos ", "tan ",
            ),
            instruction = "Show the working one step at a time and write every formula in " +
                "LaTeX between dollar signs. State the final answer on its own line.",
        ),
        Skill(
            id = "summary",
            title = "Summariser",
            triggers = listOf("summarise", "summarize", "summary", "tl;dr", "in short", "key points"),
            instruction = "Put the summary inside a fenced block tagged summary. Keep it " +
                "shorter than the source and keep any comment outside that block.",
        ),
        Skill(
            id = "caption",
            title = "Caption writer",
            triggers = listOf("caption", "instagram", "post for", "tweet", "bio", "hashtag"),
            instruction = "Put only the final caption inside a fenced block tagged caption. " +
                "Keep any explanation outside that block.",
        ),
        Skill(
            id = "translate",
            title = "Translator",
            triggers = listOf("translate", "in hindi", "in english", "meaning of", "hinglish"),
            instruction = "Give the translation first, then a short note on anything that " +
                "does not carry over.",
        ),
    )

    /** Words too common to tell two skills apart. */
    private val STOP_WORDS = setOf(
        "a", "an", "and", "are", "can", "for", "from", "how", "is", "it", "me",
        "my", "of", "on", "please", "the", "to", "what", "with", "you", "your",
    )

    /**
     * The skill that best fits [question], or null when none clearly does.
     *
     * Returning null matters as much as returning a skill: forcing an
     * instruction onto an ordinary question is how a general chat app starts
     * answering everything in the same shape.
     */
    fun route(question: String): Skill? {
        val q = question.lowercase()
        if (q.isBlank()) return null

        var best: Skill? = null
        var bestScore = 0
        for (skill in SKILLS) {
            var score = 0
            for (trigger in skill.triggers) {
                if (!q.contains(trigger)) continue
                if (trigger.trim() in STOP_WORDS) continue
                // A multi-word trigger is a much stronger signal than one word
                // that happened to appear.
                score += if (trigger.contains(' ')) 3 else 2
            }
            if (score > bestScore) {
                bestScore = score
                best = skill
            }
        }
        return if (bestScore >= 2) best else null
    }

    /**
     * The system prompt to send for this turn.
     *
     * The user's own instructions always come first and are never replaced;
     * the routed line is appended beneath them. With the Personalized
     * intelligence switch off, [userPrompt] arrives blank and only the routed
     * line is sent, which is still one short sentence.
     */
    fun systemPromptFor(question: String, userPrompt: String, enabled: Boolean): String {
        val base = userPrompt.trim()
        if (!enabled) return base
        val skill = route(question) ?: return base
        return if (base.isEmpty()) skill.instruction else base + "\n\n" + skill.instruction
    }
}
