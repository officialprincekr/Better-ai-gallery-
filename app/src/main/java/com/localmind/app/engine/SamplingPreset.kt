package com.localmind.app.engine

/**
 * How the next token is chosen. Kept in its own file so the presets can be
 * tuned without touching the engine or the UI.
 *
 * temp <= 0 means greedy: always the single most likely token.
 * maxTokens is a ceiling on reply length, not a target.
 */
data class SamplingSettings(
    val temp: Float,
    val topK: Int,
    val topP: Float,
    val minP: Float,
    val repeatPenalty: Float,
    val repeatLastN: Int,
    val maxTokens: Int,
)

/**
 * Ready-made settings. Nothing here names a model or a phone: these are
 * general properties of sampling that hold for any GGUF.
 *
 *  - AUTO is the default and the target of Reset. Tight enough that small
 *    models stay factual, loose enough that long answers do not loop.
 *  - FASTEST caps the reply and narrows the candidate list. Per-token speed is
 *    set by the hardware, so the gain is a shorter wait for a finished answer.
 *  - ACCURATE is near-greedy. Steadiest facts and maths, least variety.
 *  - CREATIVE widens the choice for writing and brainstorming.
 */
enum class SamplingPreset(val label: String, val settings: SamplingSettings) {
    AUTO(
        "Auto (recommended)",
        SamplingSettings(0.30f, 40, 0.90f, 0.05f, 1.05f, 64, 1024),
    ),
    FASTEST(
        "Fastest",
        SamplingSettings(0.50f, 20, 0.90f, 0.05f, 1.05f, 64, 512),
    ),
    ACCURATE(
        "Most accurate",
        SamplingSettings(0.10f, 20, 0.90f, 0.10f, 1.00f, 0, 2048),
    ),
    CREATIVE(
        "Creative",
        SamplingSettings(0.80f, 64, 0.95f, 0.05f, 1.10f, 64, 2048),
    );

    companion object {
        val DEFAULT = AUTO

        fun fromName(name: String?): SamplingPreset =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
