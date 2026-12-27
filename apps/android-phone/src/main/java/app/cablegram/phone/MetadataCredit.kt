package app.cablegram.phone

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration

/**
 * The services the server gets titles, summaries and artwork from. Both ask for a credit in the app; TheTVDB also asks
 * for a direct link where its data is shown. The wording is theirs, so it is not translated.
 */
enum class MetadataCredit(val text: String, val url: String, private val imageHost: String, private val serverPath: String) {
    TheTvdb("Metadata provided by TheTVDB. Please consider adding missing information or subscribing.", "https://thetvdb.com", "artworks.thetvdb.com", "/api/artwork/tvdb/"),
    Tmdb("This product uses the TMDB API but is not endorsed or certified by TMDB.", "https://www.themoviedb.org", "image.tmdb.org", "/api/artwork/tmdb/");

    companion object {
        /**
         * The service a title came from, by its artwork's address: the service's own, or the server's copy of it
         * (`/api/artwork/<service>/`). Null for the user's own cover or none.
         */
        fun of(vararg imageUrls: String?): MetadataCredit? = imageUrls.firstNotNullOfOrNull { url ->
            val address = url?.let { runCatching { java.net.URI(it) }.getOrNull() }
            entries.firstOrNull { it.imageHost.equals(address?.host, ignoreCase = true) || address?.path?.startsWith(it.serverPath) == true }
        }
    }
}

/** The credit as a link to the service. */
@Composable
fun MetadataCreditLink(credit: MetadataCredit, modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    Text(
        credit.text, color = VlcMuted, style = MaterialTheme.typography.bodySmall, textDecoration = TextDecoration.Underline,
        // A phone without a browser has nothing to open the link with.
        modifier = modifier.clickable(role = Role.Button) { runCatching { uriHandler.openUri(credit.url) } },
    )
}
