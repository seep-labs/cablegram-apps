package app.cablegram.phone

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleStyleTest {
    @Test
    fun `reads the profile's style with defaults for null missing or unknown values`() {
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.from(null))
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.from(JsonNull))
        val odd = Json.parseToJsonElement("""{"size":"huge","color":"yellow","edge":"shadow","bold":1}""")
        assertEquals(SubtitleStyle.DEFAULT.copy(color = SubtitleStyle.TextColor.YELLOW, edge = SubtitleStyle.Edge.SHADOW), SubtitleStyle.from(odd))
    }

    @Test
    fun `sends exactly the fields the server accepts`() {
        val style = SubtitleStyle(SubtitleStyle.Size.X_LARGE, SubtitleStyle.TextColor.CYAN, SubtitleStyle.Background.SOLID, SubtitleStyle.Edge.NONE, true)
        assertEquals("""{"size":"x_large","color":"cyan","background":"solid","edge":"none","bold":true}""", style.toJson().toString())
        assertEquals(style, SubtitleStyle.from(style.toJson()))
    }

    @Test
    fun `profiles without the field still decode`() {
        val json = Json { ignoreUnknownKeys = true }
        val profile = json.decodeFromString<HouseholdProfile>("""{"id":"p","name":"Me"}""")
        assertEquals(null, profile.subtitleStyle)
        val styled = json.decodeFromString<HouseholdProfile>("""{"id":"p","name":"Me","subtitle_style":{"size":"large"}}""")
        assertEquals(SubtitleStyle.Size.LARGE, SubtitleStyle.from(styled.subtitleStyle).size)
    }
}
