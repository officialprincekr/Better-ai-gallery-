package com.localmind.app.speech

/**
 * Rewrites a reply into something a text-to-speech voice can read aloud.
 *
 * Reading a raw answer is unusable: the voice spells out every asterisk,
 * dollar sign and backslash, so "**Step 1:** $x^2$" is heard as "star star
 * step one star star dollar x caret two dollar". The rules below are the
 * opposite of the renderer's: where KaTeX draws a symbol, this says its name.
 *
 * Nothing here is model-specific or language-specific. It works on the
 * notation itself, so any GGUF model that writes ordinary Markdown and LaTeX
 * is covered without naming a single model.
 */
object MathToSpeech {

    /** Letters that must be spoken by name, not by shape. */
    private val GREEK = listOf(
        "\\alpha" to "alpha", "\\beta" to "beta", "\\gamma" to "gamma",
        "\\delta" to "delta", "\\epsilon" to "epsilon", "\\varepsilon" to "epsilon",
        "\\zeta" to "zeta", "\\eta" to "eta", "\\theta" to "theta",
        "\\iota" to "iota", "\\kappa" to "kappa", "\\lambda" to "lambda",
        "\\mu" to "mu", "\\nu" to "nu", "\\xi" to "xi", "\\pi" to "pi",
        "\\rho" to "rho", "\\sigma" to "sigma", "\\tau" to "tau",
        "\\upsilon" to "upsilon", "\\phi" to "phi", "\\varphi" to "phi",
        "\\chi" to "chi", "\\psi" to "psi", "\\omega" to "omega",
        "\\Gamma" to "capital gamma", "\\Delta" to "capital delta",
        "\\Theta" to "capital theta", "\\Lambda" to "capital lambda",
        "\\Sigma" to "capital sigma", "\\Phi" to "capital phi",
        "\\Psi" to "capital psi", "\\Omega" to "capital omega",
    )

    /** Operators and relations, longest names first so prefixes cannot win. */
    private val OPERATORS = listOf(
        "\\approx" to " approximately equals ",
        "\\neq" to " is not equal to ",
        "\\leq" to " is less than or equal to ",
        "\\geq" to " is greater than or equal to ",
        "\\equiv" to " is equivalent to ",
        "\\propto" to " is proportional to ",
        "\\infty" to " infinity ",
        "\\times" to " times ",
        "\\cdot" to " times ",
        "\\div" to " divided by ",
        "\\pm" to " plus or minus ",
        "\\mp" to " minus or plus ",
        "\\rightarrow" to " gives ",
        "\\Rightarrow" to " implies ",
        "\\leftarrow" to " from ",
        "\\to" to " to ",
        "\\circ" to " degrees ",
        "\\degree" to " degrees ",
        "\\ldots" to " and so on ",
        "\\dots" to " and so on ",
        "\\sum" to " the sum of ",
        "\\prod" to " the product of ",
        "\\lim" to " the limit of ",
        "\\log" to " log ",
        "\\ln" to " natural log ",
        "\\sin" to " sine ",
        "\\cos" to " cosine ",
        "\\tan" to " tangent ",
        "\\left" to "",
        "\\right" to "",
        "\\quad" to " ",
        "\\qquad" to " ",
        "\\," to " ",
        "\\;" to " ",
        "\\!" to "",
    )

    /**
     * The whole pipeline. Order matters: blocks are removed before inline
     * notation, and structure is resolved before single symbols, so a
     * fraction is never half-converted.
     */
    fun speakable(markdown: String): String {
        if (markdown.isBlank()) return ""
        var t = markdown

        t = dropFencedBlocks(t)
        t = dropMathDelimiters(t)
        t = expandStructures(t)
        t = expandOperators(t)
        t = dropMarkdown(t)
        t = tidy(t)
        return t
    }

    /**
     * Code and paste-ready cards are not worth hearing: a voice reading
     * braces and semicolons one by one is noise. The card's label is spoken
     * instead so the listener knows something was skipped.
     */
    private fun dropFencedBlocks(text: String): String =
        Regex("```([a-zA-Z0-9_-]*)\\n?([\\s\\S]*?)```")
            .replace(text) { m ->
                val tag = m.groupValues[1].trim()
                if (tag.isEmpty()) " (code block) " else " ($tag block) "
            }

    /** $$..$$, $..$, \[..\] and \(..\) carry no sound of their own. */
    private fun dropMathDelimiters(text: String): String = text
        .replace("$$", " ")
        .replace("\\[", " ")
        .replace("\\]", " ")
        .replace("\\(", " ")
        .replace("\\)", " ")
        .replace(Regex("(?<!\\\\)\\$"), " ")
        .replace(Regex("\\\\begin\\{[a-zA-Z*]+\\}"), " ")
        .replace(Regex("\\\\end\\{[a-zA-Z*]+\\}"), " ")
        .replace("\\\\", ". ")

    /**
     * Notation that has parts: a fraction, a root, a power, a bounded
     * integral. Each is rebuilt as the phrase a person would say.
     */
    private fun expandStructures(text: String): String {
        var t = text

        // \int_a^b -> integral from a to b. Done before powers so the
        // superscript is read as a limit, not as "to the power of".
        t = Regex("\\\\int_\\{?([^{}\\s^]+)\\}?\\^\\{?([^{}\\s]+)\\}?")
            .replace(t) { " integral from ${it.groupValues[1]} to ${it.groupValues[2]} of " }
        t = t.replace("\\int", " integral of ")

        // Nested fractions are resolved by repeating until nothing changes.
        val frac = Regex("\\\\d?frac\\{([^{}]*)\\}\\{([^{}]*)\\}")
        repeat(4) {
            val next = frac.replace(t) { " ${it.groupValues[1]} over ${it.groupValues[2]} " }
            if (next == t) return@repeat
            t = next
        }

        t = Regex("\\\\sqrt\\[3\\]\\{([^{}]*)\\}")
            .replace(t) { " cube root of ${it.groupValues[1]} " }
        t = Regex("\\\\sqrt\\{([^{}]*)\\}")
            .replace(t) { " square root of ${it.groupValues[1]} " }

        // Powers people have a word for, then the general case.
        t = Regex("\\^\\{?2\\}?").replace(t, " squared ")
        t = Regex("\\^\\{?3\\}?").replace(t, " cubed ")
        t = Regex("\\^\\{([^{}]*)\\}").replace(t) { " to the power of ${it.groupValues[1]} " }
        t = Regex("\\^([A-Za-z0-9]+)").replace(t) { " to the power of ${it.groupValues[1]} " }

        t = Regex("_\\{([^{}]*)\\}").replace(t) { " sub ${it.groupValues[1]} " }
        t = Regex("_([A-Za-z0-9])").replace(t) { " sub ${it.groupValues[1]} " }

        t = Regex("\\\\(?:math|text|mathrm|mathbf|operatorname)\\{([^{}]*)\\}")
            .replace(t) { " ${it.groupValues[1]} " }
        return t
    }

    /** Single commands, longest first so \leq cannot be eaten by \le. */
    private fun expandOperators(text: String): String {
        var t = text
        (OPERATORS + GREEK.map { it.first to " ${it.second} " })
            .sortedByDescending { it.first.length }
            .forEach { (from, to) -> if (t.contains(from)) t = t.replace(from, to) }
        // Anything left over is an unknown command; its name is still better
        // heard than its backslash.
        return Regex("\\\\([a-zA-Z]+)").replace(t) { " ${it.groupValues[1]} " }
    }

    /** Markdown is layout, not speech. */
    private fun dropMarkdown(text: String): String = text
        .replace(Regex("!\\[([^\\]]*)\\]\\([^)]*\\)"), " $1 ")
        .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        .replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
        .replace(Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE), ", ")
        .replace(Regex("^\\s*>\\s?", RegexOption.MULTILINE), "")
        .replace(Regex("^\\s*\\|.*\\|\\s*$", RegexOption.MULTILINE)) { row ->
            row.value.trim().trim('|').split('|').joinToString(", ") { it.trim() }
        }
        .replace("***", "")
        .replace("**", "")
        .replace("~~", "")
        .replace("`", "")
        .replace(Regex("(?<![A-Za-z0-9])\\*(?![A-Za-z0-9])"), "")
        .replace(Regex("(?<![A-Za-z0-9])_(?![A-Za-z0-9])"), "")
        .replace(Regex("\\{|\\}"), " ")

    /** Collapses the whitespace all the substitutions leave behind. */
    private fun tidy(text: String): String = text
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex(" *\\n *"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .replace(Regex(" +([,.;:!?])"), "$1")
        .replace(Regex("(?:\\.\\s*){2,}"), ". ")
        .trim()
}
