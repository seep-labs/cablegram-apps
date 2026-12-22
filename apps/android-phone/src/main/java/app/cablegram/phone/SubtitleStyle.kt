package app.cablegram.phone

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * How a profile's subtitles look on every TV (#241). Kept on the server with the profile (`subtitle_style`); the
 * phone edits it, and the TVs redraw when the server tells them it changed. Same values and defaults as the TV apps.
 */
data class SubtitleStyle(
    val size: Size = Size.MEDIUM,
    val color: TextColor = TextColor.WHITE,
    val background: Background = Background.TRANSLUCENT,
    val edge: Edge = Edge.OUTLINE,
    val bold: Boolean = false,
) {
    enum class Size(val wire: String) { SMALL("small"), MEDIUM("medium"), LARGE("large"), X_LARGE("x_large") }
    enum class TextColor(val wire: String, val rgb: Int) {
        WHITE("white", 0xFFFFFF), YELLOW("yellow", 0xFFE94D), CYAN("cyan", 0x5FF4FF), GREEN("green", 0x7DFF7A),
    }
    enum class Background(val wire: String) { NONE("none"), TRANSLUCENT("translucent"), SOLID("solid") }
    enum class Edge(val wire: String) { NONE("none"), OUTLINE("outline"), SHADOW("shadow") }

    fun toJson(): JsonObject = buildJsonObject {
        put("size", size.wire)
        put("color", color.wire)
        put("background", background.wire)
        put("edge", edge.wire)
        put("bold", bold)
    }

    companion object {
        val DEFAULT = SubtitleStyle()

        private fun <T> pick(value: JsonElement?, all: List<T>, wireOf: (T) -> String, fallback: T): T {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return fallback
            return all.firstOrNull { wireOf(it) == text } ?: fallback
        }

        /** From the server's `subtitle_style`: null means the defaults, and an unknown value that field's default. */
        fun from(raw: JsonElement?): SubtitleStyle {
            val o = raw as? JsonObject ?: return DEFAULT
            return SubtitleStyle(
                size = pick(o["size"], Size.entries, { it.wire }, DEFAULT.size),
                color = pick(o["color"], TextColor.entries, { it.wire }, DEFAULT.color),
                background = pick(o["background"], Background.entries, { it.wire }, DEFAULT.background),
                edge = pick(o["edge"], Edge.entries, { it.wire }, DEFAULT.edge),
                bold = (o["bold"] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT.bold,
            )
        }
    }
}
