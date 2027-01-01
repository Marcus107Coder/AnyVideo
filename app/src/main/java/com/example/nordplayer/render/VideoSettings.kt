package com.example.nordplayer.render

import android.content.Context

/** What the person picked on the player's HDR/SDR button. */
enum class OutputMode { SDR, HDR }

/** Room above normal white kept for HDR highlights. The screen dims normal white to make it. */
enum class Highlights(val label: String, val headroom: Float) {
    SOFT("Soft", 1.5f), NORMAL("Normal", 2.2f), STRONG("Strong", 3.5f)
}

enum class Look(val label: String, val contrast: Float, val saturation: Float) {
    NATURAL("Natural", 0f, 1f), PUNCHY("Punchy", 0.22f, 1.14f), VIVID("Vivid", 0.4f, 1.28f)
}

enum class Brightness(val label: String, val gamma: Float) { SOFT("Soft", 1.12f), NORMAL("Normal", 1f), BRIGHT("Bright", 0.85f) }

enum class Shadows(val label: String, val lift: Float) { NORMAL("Normal", 0f), LIFTED("Lifted", 0.5f) }

enum class Sharpness(val label: String, val amount: Float) { OFF("Off", 0f), LOW("Low", 0.5f), HIGH("High", 1f) }

data class VideoSettings(
    val outputMode: OutputMode = OutputMode.HDR,
    val look: Look = Look.PUNCHY,
    val brightness: Brightness = Brightness.NORMAL,
    val highlights: Highlights = Highlights.NORMAL,
    val shadows: Shadows = Shadows.NORMAL,
    val sharpness: Sharpness = Sharpness.OFF
) {
    /** True when an ordinary SDR video needs the GPU path at all. */
    val changesSdrVideo: Boolean
        get() = look != Look.NATURAL || brightness != Brightness.NORMAL ||
            shadows != Shadows.NORMAL || sharpness != Sharpness.OFF

    companion object {
        private const val PREFS = "player_ui"
        private const val K_MODE = "madvr_output_mode_v2" // "hdr" / "sdr", kept from older versions

        fun load(context: Context): VideoSettings {
            val all = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
            fun <T : Enum<T>> pick(key: String, values: List<T>, def: T) =
                values.firstOrNull { it.name == all[key] as? String } ?: def
            return VideoSettings(
                outputMode = if ((all[K_MODE] as? String) == "sdr") OutputMode.SDR else OutputMode.HDR,
                look = pick("pq_look", Look.entries, Look.PUNCHY),
                brightness = pick("pq_brightness", Brightness.entries, Brightness.NORMAL),
                highlights = pick("pq_highlights", Highlights.entries, Highlights.NORMAL),
                shadows = pick("pq_shadows", Shadows.entries, Shadows.NORMAL),
                sharpness = pick("pq_sharpness", Sharpness.entries, Sharpness.OFF)
            )
        }

        fun save(context: Context, s: VideoSettings) {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val e = p.edit()
            e.putString(K_MODE, if (s.outputMode == OutputMode.SDR) "sdr" else "hdr")
            e.putString("pq_look", s.look.name)
            e.putString("pq_brightness", s.brightness.name)
            e.putString("pq_highlights", s.highlights.name)
            e.putString("pq_shadows", s.shadows.name)
            e.putString("pq_sharpness", s.sharpness.name)
            // Keys used by the removed implementations
            p.all.keys.filter { it.startsWith("tm_") || it.startsWith("vp_") || it.startsWith("video_") || (it.startsWith("madvr_") && it != K_MODE) }
                .forEach { e.remove(it) }
            e.apply()
        }
    }
}
