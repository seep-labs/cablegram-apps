package app.cablegram.player

import android.content.Context
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * How subtitles look for one profile, on every TV (#241). Kept on the server with the profile
 * (`subtitle_style`, PATCH api/profiles/:id/subtitle-style), so the phone and the TVs share it. Same values and
 * defaults as the TV web app and the phones.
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
    enum class Field { SIZE, COLOR, BACKGROUND, EDGE, BOLD }

    fun toJson(): JsonObject = buildJsonObject {
        put("size", size.wire)
        put("color", color.wire)
        put("background", background.wire)
        put("edge", edge.wire)
        put("bold", bold)
    }

    /** The next value of one field, wrapping around; the player's settings rows step through them with Left / Right. */
    fun step(field: Field, delta: Int): SubtitleStyle = when (field) {
        Field.SIZE -> copy(size = Size.entries.cycle(size, delta))
        Field.COLOR -> copy(color = TextColor.entries.cycle(color, delta))
        Field.BACKGROUND -> copy(background = Background.entries.cycle(background, delta))
        Field.EDGE -> copy(edge = Edge.entries.cycle(edge, delta))
        Field.BOLD -> copy(bold = !bold)
    }

    /**
     * LibVLC options for the subtitles VLC draws itself (tracks inside the video file). LibVLC reads them only when
     * its single engine starts, so these apply from the next app launch; Cablegram subtitles are drawn by the app and
     * change at once.
     */
    fun vlcOptions(): List<String> = listOf(
        "--freetype-rel-fontsize=" + when (size) { Size.SMALL -> 20; Size.MEDIUM -> 16; Size.LARGE -> 13; Size.X_LARGE -> 10 },
        "--freetype-color=${color.rgb}",
        if (bold) "--freetype-bold" else "--no-freetype-bold",
        "--freetype-background-color=0",
        "--freetype-background-opacity=" + when (background) { Background.NONE -> 0; Background.TRANSLUCENT -> 90; Background.SOLID -> 255 },
        "--freetype-outline-thickness=" + if (edge == Edge.OUTLINE) 4 else 0,
        "--freetype-shadow-opacity=" + if (edge == Edge.SHADOW) 200 else 0,
    )

    companion object {
        val DEFAULT = SubtitleStyle()

        private fun <T> List<T>.cycle(current: T, delta: Int): T = this[Math.floorMod(indexOf(current) + delta, size)]

        private inline fun <reified T : Enum<T>> wire(value: JsonElement?, all: Array<T>, wireOf: (T) -> String, fallback: T): T {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return fallback
            return all.firstOrNull { wireOf(it) == text } ?: fallback
        }

        /** From the server's `subtitle_style`: null means the defaults, and an unknown value that field's default. */
        fun from(raw: JsonElement?): SubtitleStyle {
            val o = raw as? JsonObject ?: return DEFAULT
            return SubtitleStyle(
                size = wire(o["size"], Size.entries.toTypedArray(), { it.wire }, DEFAULT.size),
                color = wire(o["color"], TextColor.entries.toTypedArray(), { it.wire }, DEFAULT.color),
                background = wire(o["background"], Background.entries.toTypedArray(), { it.wire }, DEFAULT.background),
                edge = wire(o["edge"], Edge.entries.toTypedArray(), { it.wire }, DEFAULT.edge),
                bold = (o["bold"] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT.bold,
            )
        }
    }
}

/**
 * The style of the profile last played, for LibVLC's start-up options. Nothing is stored while the profile has no
 * style of its own, so VLC keeps its usual look for embedded subtitles.
 */
class SubtitleStyleStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("cablegram_subtitle_style", Context.MODE_PRIVATE)

    fun load(): SubtitleStyle? = preferences.getString(KEY, null)?.let { text ->
        runCatching { SubtitleStyle.from(kotlinx.serialization.json.Json.parseToJsonElement(text)) }.getOrNull()
    }

    fun save(style: SubtitleStyle?) {
        preferences.edit().apply { if (style == null) remove(KEY) else putString(KEY, style.toJson().toString()) }.apply()
    }

    private companion object { const val KEY = "engine_style" }
}
