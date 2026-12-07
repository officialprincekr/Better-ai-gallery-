package com.localmind.app.workspace

/**
 * The app's task sections.
 *
 * Only CHAT runs today. A text GGUF model physically cannot generate an image,
 * a video or audio: those need separate engines (for example a diffusion model
 * for images, a TTS model for audio). Rather than show dead buttons or pretend
 * a chat model can draw, each non-chat section states plainly what it needs, so
 * the structure is honest now and a real engine can be dropped in later without
 * reworking the UI.
 *
 * Kept as its own file so adding an image or audio engine later changes this
 * list and nothing else.
 */
enum class Workspace(
    val title: String,
    val available: Boolean,
    val note: String,
) {
    CHAT(
        "Chat",
        true,
        "Chat with any GGUF text model, fully offline.",
    ),
    IMAGE(
        "Image",
        false,
        "Image generation needs a separate image model (for example a diffusion " +
            "model). A text GGUF cannot create pictures. This arrives in a later update.",
    ),
    VIDEO(
        "Video",
        false,
        "Video generation needs a dedicated video model and far more memory than a " +
            "phone usually has. Planned as a later, clearly separate feature.",
    ),
    AUDIO(
        "Audio",
        false,
        "Speech and audio need a separate text-to-speech or audio model. A text GGUF " +
            "cannot produce sound. This arrives in a later update.",
    );

    companion object {
        val DEFAULT = CHAT
    }
}
