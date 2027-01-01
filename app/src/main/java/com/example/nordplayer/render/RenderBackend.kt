package com.example.nordplayer.render

/** How the current video reaches the screen. Exactly one is active at a time. */
enum class RenderBackend(val label: String) {
    DIRECT("Direct (decoder to screen)"),
    GL_SDR("GPU SDR"),
    GL_HDR("GPU HDR (10-bit PQ)")
}

data class RenderRequest(
    val hasVideo: Boolean,
    val hdrContent: Boolean,
    val wantHdr: Boolean,       // HDR picked on the player button
    val screenHdr: Boolean,
    val settings: VideoSettings,
    val glWorks: Boolean,
    val glHdrWorks: Boolean
)

/**
 * The only place that decides HDR vs SDR. Everything else (surface, window colour mode,
 * button label, stats) follows the answer.
 */
fun chooseBackend(r: RenderRequest): RenderBackend = when {
    !r.hasVideo -> RenderBackend.DIRECT
    !r.hdrContent ->
        if (r.settings.changesSdrVideo && r.glWorks) RenderBackend.GL_SDR else RenderBackend.DIRECT
    r.wantHdr && r.screenHdr ->
        // Fallback: the decoder's own HDR output if the phone cannot do 10-bit PQ through the GPU
        if (r.glWorks && r.glHdrWorks) RenderBackend.GL_HDR else RenderBackend.DIRECT
    // Fallback: let Android convert if the shader cannot run
    else -> if (r.glWorks) RenderBackend.GL_SDR else RenderBackend.DIRECT
}
