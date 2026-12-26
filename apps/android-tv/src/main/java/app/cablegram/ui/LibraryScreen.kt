package app.cablegram.ui

import android.content.res.Resources
import app.cablegram.R
import androidx.compose.runtime.mutableLongStateOf
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import app.cablegram.data.Video
import app.cablegram.data.sourceBadge
import kotlinx.coroutines.delay
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private enum class RailDestination { Home, Player, Library, Telegram, Settings }

/** Second Back within this window closes the app (see LibraryScreen's BackHandler). */
private const val EXIT_CONFIRM_MS = 2_500L

/** Android TV's overscan-safe margins (5% of a 960x540 dp screen): TVs that crop the picture edge hide anything closer. */
private val OVERSCAN_TOP_BOTTOM = 27.dp
private val OVERSCAN_SIDE = 48.dp

@Composable
internal fun LibraryScreen(
    videos: List<Video>,
    @Suppress("UNUSED_PARAMETER") isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onPlay: (Video) -> Unit,
    onToggleMyList: (videoIds: List<String>, inMyList: Boolean) -> Unit = { _, _ -> },
    selectedType: String,
    onTypeSelected: (String) -> Unit,
    profileName: String,
    profileAvatarUrl: String?,
    onSwitchProfile: () -> Unit,
    restoredFocusId: String? = null,
    restoredShowKey: String? = null,
    onExplorerFocus: (focusItemId: String?, showKey: String?) -> Unit = { _, _ -> },
    isDemoMode: Boolean = false,
    adHeadline: String? = null,
    adBody: String? = null,
    tvLanIp: String? = null,
    telegramStatus: app.cablegram.TvTelegramStatus = app.cablegram.TvTelegramStatus.Off,
    onTelegramPassword: (String) -> Unit = {},
    onTelegramAskPhone: () -> Unit = {},
    onTelegramCancelPasswordRequest: () -> Unit = {},
    telegramViaPhone: Boolean = false,
    onTelegramViaPhone: (Boolean) -> Unit = {},
    onTelegramConnect: () -> Unit = {},
    onTelegramSignInWithoutPassword: () -> Unit = {},
    onTelegramCancel: () -> Unit = {},
    serverUrl: String? = null,
    onReturnToCablegram: (() -> Unit)? = null,
    showTelegramSection: Boolean = false,
    telegramSectionContent: (@Composable (onBackToMenu: () -> Unit) -> Unit)? = null,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val exitHint = ui.getString(R.string.ui_press_back_again_to_exit_e12dfa)
    var selectedGenre by remember { mutableStateOf<String?>(null) }
    var titlesFilter by remember { mutableStateOf("all") }
    var titlesSort by remember { mutableStateOf(TitlesSort.RecentlyAdded) }
    // True once a show was opened from the "All titles" grid, so closing it puts focus back on that poster.
    var gridReturn by remember { mutableStateOf(false) }
    var selectedShow by remember { mutableStateOf<TvShow?>(null) }
    var focusedEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var rail by remember(selectedType) {
        mutableStateOf(
            when (selectedType) {
                "watchlist" -> RailDestination.Player
                "mylist" -> RailDestination.Library
                else -> RailDestination.Home
            },
        )
    }
    var listNotice by remember { mutableStateOf<String?>(null) }
    val homeFocus = remember { FocusRequester() }
    val filtersFocus = remember { FocusRequester() }
    val shelvesFocus = remember { FocusRequester() }
    var genreListOpen by remember { mutableStateOf(false) }
    val profileFocus = remember { FocusRequester() }
    var sidebarFocused by remember { mutableStateOf(false) }
    var profileFocused by remember { mutableStateOf(false) }
    var exitArmedAt by remember { mutableLongStateOf(0L) }
    val activity = LocalActivity.current
    /*
     * Back never leaves the app by surprise:
     *  1. from any section, filter or genre → the main library (Home);
     *  2. on Home with focus in the rows or menu → the profile avatar at the top of the menu;
     *  3. on the avatar → "Press Back again to exit"; a second Back within 2.5 s closes the app.
     * An open show (EpisodeRow) handles Back itself first, returning to the rows.
     */
    BackHandler {
        val onMainView = rail == RailDestination.Home && selectedType == "all" && selectedGenre == null
        when {
            !onMainView -> {
                rail = RailDestination.Home
                selectedGenre = null
                selectedShow = null
                onExplorerFocus(null, null)
                onTypeSelected("all")
                runCatching { homeFocus.requestFocus() }
            }
            !profileFocused -> runCatching { profileFocus.requestFocus() }
            System.currentTimeMillis() - exitArmedAt < EXIT_CONFIRM_MS -> activity?.finish()
            else -> {
                exitArmedAt = System.currentTimeMillis()
                listNotice = exitHint
            }
        }
    }
    LaunchedEffect(listNotice) {
        val notice = listNotice ?: return@LaunchedEffect
        // The exit hint stays for the whole window in which a second Back exits.
        delay(if (notice == exitHint) EXIT_CONFIRM_MS else 1_600)
        listNotice = null
    }
    val genres = remember(videos) { videos.flatMap { it.genres }.distinct().sorted() }
    val shelves = remember(videos, selectedType, selectedGenre) {
        buildLibraryShelves(videos, selectedType, selectedGenre)
    }
    val catalogEntries = remember(shelves) { shelves.flatMap { it.entries }.distinctBy { it.id } }
    // Shelves hold filtered episode subsets (Continue Watching keeps only the
    // episode in progress); opening a show always lists every episode.
    val fullShows = remember(videos) {
        toLibraryEntries(videos).filterIsInstance<ShowEntry>().associate { it.id to it.show }
    }
    val restoredShow = remember(fullShows, restoredShowKey) {
        restoredShowKey?.let { key -> currentShow(fullShows, key, listOfNotNull(restoredFocusId)) }
    }
    LaunchedEffect(restoredShow?.id) {
        if (restoredShow != null) selectedShow = restoredShow
    }
    // [selectedShow] is the show as it was opened; the page follows the library, so an episode added meanwhile appears.
    val activeShow = remember(fullShows, selectedShow, restoredShow) {
        selectedShow?.let { opened -> currentShow(fullShows, opened.id, opened.episodes.map { it.id }) ?: opened } ?: restoredShow
    }
    LaunchedEffect(restoredFocusId, restoredShowKey) {
        if (restoredFocusId == null && restoredShowKey == null) {
            withFrameNanos { }
            runCatching { homeFocus.requestFocus() }
        }
    }

    val hero: LibraryEntry? = when {
        rail == RailDestination.Settings -> null
        // Resolve by id so the hero reflects refreshed data (My List, progress).
        activeShow != null -> focusedEntry?.id
            ?.let { id -> activeShow.episodes.firstOrNull { it.id == id } }?.let(::MovieEntry)
            ?: ShowEntry(activeShow)
        else -> focusedEntry?.id?.let { id -> catalogEntries.firstOrNull { it.id == id } } ?: catalogEntries.firstOrNull()
    }
    // Debounce the backdrop so scrolling along a row does not decode a
    // full-screen image for every poster the focus passes over.
    val backdropTarget = hero?.backdropUrl
    var backdrop by remember { mutableStateOf(backdropTarget) }
    LaunchedEffect(backdropTarget) {
        delay(220)
        backdrop = backdropTarget
    }

    Box(Modifier.fillMaxSize().background(InkDeep)) {
        AmbientBackdrop(url = backdrop, seed = hero?.title)
        Row(Modifier.fillMaxSize()) {
            CollapsedSidebar(
                destination = rail,
                profileName = profileName,
                profileAvatarUrl = profileAvatarUrl,
                homeFocusRequester = homeFocus,
                onHome = {
                    rail = RailDestination.Home
                    selectedShow = null
                    onExplorerFocus(null, null)
                    onTypeSelected("all")
                },
                onPlayer = {
                    rail = RailDestination.Player
                    selectedShow = null
                    onTypeSelected("watchlist")
                },
                onLibrary = {
                    rail = RailDestination.Library
                    selectedShow = null
                    onTypeSelected("mylist")
                },
                showTelegram = showTelegramSection,
                onTelegram = {
                    rail = RailDestination.Telegram
                    selectedShow = null
                },
                onSettings = {
                    rail = RailDestination.Settings
                    selectedShow = null
                },
                onSwitchProfile = onSwitchProfile,
                profileFocusRequester = profileFocus,
                onFocusChanged = { inSidebar, onProfile ->
                    sidebarFocused = inSidebar
                    profileFocused = onProfile
                },
            )
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    // Stop short of the overscan band many TVs crop, so captions under the last visible row stay on screen.
                    .padding(start = 36.dp, end = OVERSCAN_SIDE, top = OVERSCAN_TOP_BOTTOM, bottom = OVERSCAN_TOP_BOTTOM),
            ) {
                LibraryTopBar(
                    title = when (rail) {
                        RailDestination.Home -> ui.getString(R.string.ui_home_3a7869)
                        RailDestination.Player -> ui.getString(R.string.ui_continue_watching_81ebbe)
                        RailDestination.Library -> ui.getString(R.string.ui_my_list_e957f4)
                        RailDestination.Telegram -> "Telegram"
                        RailDestination.Settings -> ui.getString(R.string.ui_settings_74a883)
                    },
                    selectedType = selectedType,
                    selectedGenre = selectedGenre,
                    showFilters = rail == RailDestination.Home && activeShow == null,
                    menuFocus = homeFocus,
                    onTypeSelected = { type ->
                        rail = RailDestination.Home
                        // Pressing the pill opens the grid at its first poster; only coming back from a show restores a poster.
                        if (type == "titles") gridReturn = false
                        onTypeSelected(type)
                    },
                    filtersFocus = filtersFocus,
                    shelvesFocus = shelvesFocus.takeIf { shelves.isNotEmpty() && selectedType != "titles" },
                    onGenre = { if (genres.isNotEmpty()) genreListOpen = true },
                )
                if (rail == RailDestination.Telegram && telegramSectionContent != null) {
                    telegramSectionContent {
                        rail = RailDestination.Home
                        onTypeSelected("all")
                    }
                } else if (rail == RailDestination.Settings) {
                    AboutSettingsPanel(
                        isDemoMode = isDemoMode,
                        tvLanIp = tvLanIp,
                        telegramStatus = telegramStatus,
                        onTelegramPassword = onTelegramPassword,
                        onTelegramAskPhone = onTelegramAskPhone,
                        onTelegramCancelPasswordRequest = onTelegramCancelPasswordRequest,
                        telegramViaPhone = telegramViaPhone,
                        onTelegramViaPhone = onTelegramViaPhone,
                        onTelegramConnect = onTelegramConnect,
                        onTelegramSignInWithoutPassword = onTelegramSignInWithoutPassword,
                        onTelegramCancel = onTelegramCancel,
                        serverUrl = serverUrl,
                        onReturnToCablegram = onReturnToCablegram,
                    )
                    return@Column
                }
                if (telegramStatus is app.cablegram.TvTelegramStatus.NeedsPassword) {
                    Text(
                        ui.getString(R.string.ui_finish_signing_in_to_telegram_enter_your_telegram_pass_284439),
                        color = Aqua,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (!adHeadline.isNullOrBlank()) {
                    Text(adHeadline, color = Aqua, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                    if (!adBody.isNullOrBlank()) Text(adBody, color = Muted, fontSize = 12.sp)
                }
                if (activeShow != null) {
                    EpisodeRow(
                        show = activeShow,
                        hero = hero,
                        focusEpisodeId = restoredFocusId,
                        menuFocus = homeFocus,
                        onBack = {
                            val showId = activeShow.id
                            selectedShow = null
                            focusedEntry = null
                            onExplorerFocus(showId, null)
                        },
                        onPlay = onPlay,
                        onFocused = { video ->
                            focusedEntry = MovieEntry(video)
                            onExplorerFocus(video.id, activeShow.id)
                        },
                    )
                    return@Column
                }
                val selectShow: (TvShow) -> Unit = { show ->
                    val full = fullShows[show.id] ?: show
                    selectedShow = full
                    focusedEntry = null
                    onExplorerFocus(full.nextEpisode()?.id, full.id)
                }
                val toggleMyList: (LibraryEntry) -> Unit = { entry ->
                    val ids = entry.myListVideoIds()
                    val next = !entry.inMyList
                    onToggleMyList(ids, next)
                    listNotice = if (next) ui.getString(R.string.ui_added_to_my_list_c528ea) else ui.getString(R.string.ui_removed_from_my_list_570caa)
                }
                val entryFocused: (LibraryEntry) -> Unit = { entry ->
                    focusedEntry = entry
                    onExplorerFocus(entry.id, null)
                }
                if (selectedType == "titles" && rail == RailDestination.Home && videos.isNotEmpty()) {
                    TitlesGrid(
                        videos = videos,
                        filter = titlesFilter,
                        onFilter = { titlesFilter = it },
                        sort = titlesSort,
                        onSort = { titlesSort = it },
                        focusId = if (gridReturn) restoredFocusId else null,
                        menuFocus = homeFocus,
                        onPlay = onPlay,
                        onSelectShow = { show -> gridReturn = true; selectShow(show) },
                        onToggleMyList = toggleMyList,
                        onFocused = entryFocused,
                        modifier = Modifier.weight(1f),
                    )
                    return@Column
                }
                // Continue Watching above other rows is kept low, so the next row (Recently Added) shows without pressing Down.
                val compact = shelves.size > 1 && shelves.first().id == "continue"
                // An empty library says it all in its card. The header above it left too little height for "Check again".
                if (videos.isNotEmpty()) {
                    HeroHeader(
                        title = hero?.title ?: when (rail) {
                            RailDestination.Player -> ui.getString(R.string.ui_nothing_in_progress_44a3cc)
                            RailDestination.Library -> ui.getString(R.string.ui_your_list_is_empty_6a2cf9)
                            else -> ui.getString(R.string.ui_your_library_1ad842)
                        },
                        metadata = hero?.metadataParts(ui) ?: emptyList(),
                        overview = if (hero != null) hero.overview else when (rail) {
                            RailDestination.Library -> ui.getString(R.string.ui_hold_ok_on_any_title_to_save_it_here_8857f0)
                            else -> ui.getString(R.string.ui_movies_and_shows_from_your_phone_appear_here_db03ba)
                        },
                        hint = hero?.actionHint(ui),
                        progress = hero?.progress ?: 0f,
                        remaining = hero?.remainingLabel(ui),
                        compact = compact,
                    )
                }
                when {
                    videos.isEmpty() -> EmptyLibrary(onRefresh, Modifier.weight(1f))
                    shelves.isEmpty() -> EmptySearchResult(
                        message = when (rail) {
                            RailDestination.Player -> ui.getString(R.string.ui_titles_you_start_watching_show_up_here_5990dd)
                            RailDestination.Library -> ui.getString(R.string.ui_nothing_saved_yet_hold_ok_on_a_title_to_add_it_00ae6a)
                            else -> ui.getString(R.string.ui_no_titles_match_these_filters_a0f06f)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    else -> LibraryShelves(
                        modifier = Modifier.weight(1f),
                        shelves = shelves,
                        focusId = restoredFocusId,
                        menuFocus = homeFocus,
                        filtersFocus = filtersFocus.takeIf { rail == RailDestination.Home },
                        filterKey = "$selectedType/$selectedGenre",
                        shelvesFocus = shelvesFocus,
                        compactContinue = compact,
                        onPlay = onPlay,
                        onSelectShow = selectShow,
                        onToggleMyList = toggleMyList,
                        onFocused = entryFocused,
                    )
                }
            }
        }
        if (genreListOpen) {
            GenreListDialog(
                title = ui.getString(R.string.tv_choose_genre),
                allLabel = ui.getString(R.string.ui_all_a52ace),
                genres = genres,
                selected = selectedGenre,
                onSelect = { selectedGenre = it; genreListOpen = false },
                onDismiss = { genreListOpen = false },
            )
        }
        listNotice?.let { message ->
            Text(
                message,
                color = Ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 36.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Acid)
                    .padding(horizontal = 26.dp, vertical = 12.dp),
            )
        }
    }
}

/**
 * Full-screen artwork for the focused title, washed into the ink background
 * so text and posters stay legible. Titles without a backdrop get a soft tint
 * derived from the title instead of a flat black screen.
 */
@Composable
private fun AmbientBackdrop(url: String?, seed: String?) {
    Box(Modifier.fillMaxSize()) {
        Crossfade(targetState = url, animationSpec = tween(450), label = "ambient-backdrop") { target ->
            if (target != null) {
                AsyncImage(
                    model = target,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.62f },
                )
            } else if (seed != null) {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.linearGradient(
                            listOf(placeholderGradient(seed).first().copy(alpha = 0.55f), Color.Transparent),
                            start = Offset(Float.POSITIVE_INFINITY, 0f),
                            end = Offset(0f, Float.POSITIVE_INFINITY),
                        ),
                    ),
                )
            }
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    0f to InkDeep,
                    0.38f to InkDeep.copy(alpha = 0.86f),
                    0.72f to InkDeep.copy(alpha = 0.25f),
                    1f to Color.Transparent,
                ),
            ),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.34f to InkDeep.copy(alpha = 0.35f),
                    0.56f to InkDeep.copy(alpha = 0.92f),
                    1f to InkDeep,
                ),
            ),
        )
    }
}

@Composable
private fun Modifier.moveFocusToMenu(menuFocus: FocusRequester): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return focusProperties {
        if (rtl) {
            right = menuFocus
        } else {
            left = menuFocus
        }
    }
}

@Composable
private fun Modifier.rowStartMenuFocus(menuFocus: FocusRequester, index: Int): Modifier {
    if (index != 0) return this
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return focusProperties {
        if (rtl) right = menuFocus else left = menuFocus
    }
}

/** Up from a first-row poster goes to the filters above it; left to itself, focus lands on the side menu. */
private fun Modifier.upToFilters(filtersFocus: FocusRequester?): Modifier =
    if (filtersFocus == null) this else focusProperties { up = filtersFocus }

/** Every genre at once, opened on the current one. The texts are passed in: a dialog's own context has the TV's language. */
@Composable
private fun GenreListDialog(
    title: String,
    allLabel: String,
    genres: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = remember(genres) { listOf<String?>(null) + genres }
    val current = options.indexOf(selected).coerceAtLeast(0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (current - 2).coerceAtLeast(0))
    val currentFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        repeat(8) {
            withFrameNanos { }
            if (runCatching { currentFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .width(360.dp)
                .heightIn(max = 440.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Panel)
                .border(1.dp, Outline, RoundedCornerShape(20.dp))
                .padding(horizontal = 20.dp, vertical = 20.dp),
        ) {
            Text(title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, bottom = 12.dp))
            LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(options) { index, genre ->
                    GenreOption(
                        label = genre ?: allLabel,
                        selected = index == current,
                        modifier = if (index == current) Modifier.focusRequester(currentFocus) else Modifier,
                        onClick = { onSelect(genre) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GenreOption(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) Paper else Color.Transparent)
            .onFocusChanged { focused = it.hasFocus }
            .clickable(interactionSource = null, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (focused) Ink else if (selected) Cyan else Paper,
            fontSize = 17.sp,
            fontWeight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected) Text("✓", color = if (focused) Ink else Cyan, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LibraryTopBar(
    title: String,
    selectedType: String,
    selectedGenre: String?,
    showFilters: Boolean,
    menuFocus: FocusRequester,
    onTypeSelected: (String) -> Unit,
    filtersFocus: FocusRequester,
    /** Where Down from the filters goes; null when no rows show under them. */
    shelvesFocus: FocusRequester?,
    onGenre: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrandMark()
        Spacer(Modifier.width(28.dp))
        if (showFilters) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val toShelves = if (shelvesFocus != null) Modifier.focusProperties { down = shelvesFocus } else Modifier
                listOf(
                    "all" to R.string.ui_all_a52ace,
                    "movie" to R.string.ui_movies_dff924,
                    "tv" to R.string.ui_tv_shows_6adcc6,
                    "titles" to R.string.tv_all_titles,
                ).forEach { (type, label) ->
                    FilterPill(
                        ui.getString(label),
                        selected = selectedType == type,
                        menuFocus = menuFocus,
                        modifier = if (selectedType == type) toShelves.focusRequester(filtersFocus) else toShelves,
                    ) { onTypeSelected(type) }
                }
                FilterPill(
                    label = ui.getString(R.string.ui_genre_8dc737, selectedGenre ?: ui.getString(R.string.ui_all_a52ace)),
                    selected = selectedGenre != null,
                    outlined = true,
                    menuFocus = menuFocus,
                    modifier = toShelves,
                    onClick = onGenre,
                )
            }
        } else {
            Text(title, color = Paper, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.weight(1f))
        Clock()
    }
}

/** A glanceable wall clock, the way every living-room screen has one. */
@Composable
private fun Clock() {
    val context = LocalContext.current
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    var now by remember { mutableStateOf(LocalTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = LocalTime.now()
            delay(60_000L - System.currentTimeMillis() % 60_000L)
        }
    }
    val pattern = if (android.text.format.DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    Text(now.format(DateTimeFormatter.ofPattern(pattern, locale)), color = Paper.copy(alpha = 0.82f), fontSize = 18.sp, fontWeight = FontWeight.Medium)
}

/** The title and overview keep clear of the artwork; the hint line below them may need the whole width when translated. */
private const val HERO_TEXT_WIDTH = 0.64f

@Composable
private fun HeroHeader(
    title: String,
    metadata: List<String>,
    overview: String? = null,
    hint: String? = null,
    progress: Float = 0f,
    remaining: String? = null,
    /** A lower header with a one-line overview, for Home when Continue Watching has another row under it. */
    compact: Boolean = false,
) {
    val gap = if (compact) 6.dp else 10.dp
    // Fixed height: moving focus between titles must not shift the shelves.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 122.dp else 164.dp)
            .padding(top = gap),
        verticalArrangement = Arrangement.Bottom,
    ) {
        Text(
            title,
            color = Color.White,
            fontSize = if (compact) 30.sp else 36.sp,
            lineHeight = if (compact) 34.sp else 40.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.4).sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(HERO_TEXT_WIDTH),
        )
        if (metadata.isNotEmpty()) {
            Row(
                modifier = Modifier.padding(top = if (compact) 6.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                metadata.forEachIndexed { index, part ->
                    MetaChip(part, accent = index == 0)
                }
            }
        }
        overview?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                color = Paper.copy(alpha = 0.78f),
                fontSize = 15.sp,
                lineHeight = 21.sp,
                maxLines = if (compact) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(HERO_TEXT_WIDTH).padding(top = gap),
            )
        }
        if (remaining != null || hint != null) {
            Row(
                modifier = Modifier.padding(top = gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (remaining != null) {
                    Box(
                        Modifier
                            .width(120.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Outline),
                    ) {
                        Box(Modifier.fillMaxWidth(progress.coerceIn(0.04f, 1f)).fillMaxHeight().background(Cyan))
                    }
                    Text(remaining, color = Paper, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 10.dp, end = 18.dp))
                }
                hint?.let { Text(it, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
    Spacer(Modifier.height(if (compact) 14.dp else 6.dp))
}

@Composable
private fun MetaChip(label: String, accent: Boolean) {
    val shape = RoundedCornerShape(6.dp)
    Text(
        label,
        color = if (accent) Ink else Paper.copy(alpha = 0.86f),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .background(if (accent) Cyan else Color.White.copy(alpha = 0.1f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun CollapsedSidebar(
    destination: RailDestination,
    profileName: String,
    profileAvatarUrl: String?,
    homeFocusRequester: FocusRequester,
    onHome: () -> Unit,
    onPlayer: () -> Unit,
    onLibrary: () -> Unit,
    showTelegram: Boolean = false,
    onTelegram: () -> Unit = {},
    onSettings: () -> Unit,
    onSwitchProfile: () -> Unit,
    profileFocusRequester: FocusRequester,
    onFocusChanged: (inSidebar: Boolean, onProfile: Boolean) -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var avatarFocused by remember { mutableStateOf(false) }
    var sidebarHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(sidebarHasFocus, avatarFocused) { onFocusChanged(sidebarHasFocus, avatarFocused) }
    Column(
        modifier = Modifier
            .width(96.dp)
            .fillMaxHeight()
            .onFocusChanged { sidebarHasFocus = it.hasFocus }
            .background(Brush.horizontalGradient(listOf(Panel.copy(alpha = 0.96f), Panel.copy(alpha = 0.82f))))
            .focusRestorer(homeFocusRequester)
            .padding(vertical = OVERSCAN_TOP_BOTTOM),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SidebarAvatar(
            profileName = profileName,
            avatarUrl = profileAvatarUrl,
            onClick = onSwitchProfile,
            focusRequester = profileFocusRequester,
            onFocused = { avatarFocused = it },
        )
        Spacer(Modifier.height(28.dp))
        RailIconButton(RailIcon.Home, ui.getString(R.string.ui_home_3a7869), destination == RailDestination.Home, onHome, homeFocusRequester)
        RailIconButton(RailIcon.Player, ui.getString(R.string.ui_continue_31fbef), destination == RailDestination.Player, onPlayer)
        RailIconButton(RailIcon.Library, ui.getString(R.string.ui_my_list_e957f4), destination == RailDestination.Library, onLibrary)
        if (showTelegram) {
            RailIconButton(RailIcon.Telegram, "Telegram", destination == RailDestination.Telegram, onTelegram)
        }
        Spacer(Modifier.weight(1f))
        RailIconButton(RailIcon.Settings, ui.getString(R.string.ui_settings_74a883), selected = destination == RailDestination.Settings, onClick = onSettings)
    }
}

@Composable
private fun SidebarAvatar(
    profileName: String,
    avatarUrl: String?,
    onClick: () -> Unit,
    focusRequester: FocusRequester,
    onFocused: (Boolean) -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var focused by remember { mutableStateOf(false) }
    var imageFailed by remember(avatarUrl) { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.1f else 1f, tween(140), label = "avatar-scale")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .border(if (focused) 3.dp else 1.dp, if (focused) Cyan else Outline, CircleShape)
                .background(placeholderGradient(profileName).first())
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.hasFocus
                    onFocused(it.hasFocus)
                }
                .clickable(interactionSource = null, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarUrl != null && !imageFailed) {
                AsyncImage(
                    model = avatarUrl,
                    contentDescription = profileName,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    onError = { imageFailed = true },
                )
            } else {
                Text(
                    profileName.trim().firstOrNull()?.uppercase() ?: "C",
                    color = Color.White,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Text(
            if (focused) ui.getString(R.string.ui_switch_39921a) else profileName,
            color = if (focused) Cyan else Muted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp).width(84.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

private enum class RailIcon { Home, Player, Library, Telegram, Settings }

@Composable
private fun RailIconButton(
    icon: RailIcon,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .width(84.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { focused = it.hasFocus }
            .clickable(interactionSource = null, indication = null, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(36.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(
                    when {
                        focused -> Paper
                        selected -> Cyan
                        else -> Color.Transparent
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            LineIcon(icon, if (focused || selected) Ink else Muted)
        }
        Text(
            label,
            color = when {
                focused -> Paper
                selected -> Cyan
                else -> Muted
            },
            fontSize = 12.sp,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(top = 5.dp),
        )
    }
}

@Composable
private fun LineIcon(icon: RailIcon, tint: Color) {
    Box(
        Modifier
            .size(20.dp)
            .drawBehind {
                val stroke = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                when (icon) {
                    RailIcon.Home -> {
                        val w = size.width
                        val h = size.height
                        drawLine(tint, Offset(w * .12f, h * .48f), Offset(w * .5f, h * .14f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .5f, h * .14f), Offset(w * .88f, h * .48f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .22f, h * .42f), Offset(w * .22f, h * .86f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .78f, h * .42f), Offset(w * .78f, h * .86f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .22f, h * .86f), Offset(w * .78f, h * .86f), stroke.width, StrokeCap.Round)
                    }
                    RailIcon.Player -> {
                        drawCircle(tint, radius = size.minDimension / 2.1f, style = stroke)
                        val cx = size.width * .42f
                        drawLine(tint, Offset(cx, size.height * .32f), Offset(size.width * .72f, size.height * .5f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(size.width * .72f, size.height * .5f), Offset(cx, size.height * .68f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(cx, size.height * .68f), Offset(cx, size.height * .32f), stroke.width, StrokeCap.Round)
                    }
                    RailIcon.Library -> {
                        val w = size.width
                        val h = size.height
                        // Bookmark: My List.
                        drawLine(tint, Offset(w * .26f, h * .1f), Offset(w * .74f, h * .1f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .26f, h * .1f), Offset(w * .26f, h * .9f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .74f, h * .1f), Offset(w * .74f, h * .9f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .26f, h * .9f), Offset(w * .5f, h * .68f), stroke.width, StrokeCap.Round)
                        drawLine(tint, Offset(w * .74f, h * .9f), Offset(w * .5f, h * .68f), stroke.width, StrokeCap.Round)
                    }
                    RailIcon.Telegram -> {
                        drawCircle(tint, radius = size.minDimension * .38f, style = stroke)
                        drawLine(tint, Offset(size.width * .32f, size.height * .52f), Offset(size.width * .68f, size.height * .36f), stroke.width, StrokeCap.Round)
                    }
                    RailIcon.Settings -> {
                        drawCircle(tint, radius = size.minDimension * .16f, style = stroke)
                        drawCircle(tint, radius = size.minDimension * .42f, style = stroke)
                    }
                }
            },
    )
}

@Composable
private fun FilterPill(
    label: String,
    selected: Boolean,
    outlined: Boolean = false,
    menuFocus: FocusRequester? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .then(if (menuFocus != null) Modifier.moveFocusToMenu(menuFocus) else Modifier)
            .clip(shape)
            .background(
                when {
                    focused -> Paper
                    selected -> FocusFill
                    else -> Color.Transparent
                },
            )
            .border(
                width = if (outlined && !focused) 1.dp else 0.dp,
                color = if (outlined && !focused) Outline else Color.Transparent,
                shape = shape,
            )
            .onFocusChanged { focused = it.hasFocus }
            .clickable(interactionSource = null, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = when {
                focused -> Ink
                selected -> Paper
                else -> Muted
            },
            fontSize = 14.sp,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun LibraryShelves(
    shelves: List<LibraryShelf>,
    focusId: String?,
    menuFocus: FocusRequester,
    /** Where Up from the first row goes; null when no filters show. */
    filtersFocus: FocusRequester?,
    /** The current type and genre: a new one starts at the top again. */
    filterKey: String,
    shelvesFocus: FocusRequester,
    compactContinue: Boolean,
    onPlay: (Video) -> Unit,
    onSelectShow: (TvShow) -> Unit,
    onFocused: (LibraryEntry) -> Unit,
    onToggleMyList: (LibraryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var restoreItemId by remember { mutableStateOf<String?>(null) }
    var restoreShelfId by remember { mutableStateOf<String?>(null) }
    var restoreSettled by remember { mutableStateOf(false) }
    LaunchedEffect(focusId, shelves) {
        if (restoreSettled || shelves.isEmpty()) return@LaunchedEffect
        val id = focusId
        if (id != null) {
            restoreShelfId = shelves.firstOrNull { shelf -> shelf.entries.any { it.id == id } }?.id
            restoreItemId = id
        }
        restoreSettled = true
    }
    val listState = rememberLazyListState()
    var shownFilter by remember { mutableStateOf(filterKey) }
    LaunchedEffect(filterKey) {
        if (shownFilter == filterKey) return@LaunchedEffect
        shownFilter = filterKey
        listState.scrollToItem(0)
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth().focusRequester(shelvesFocus),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(bottom = 36.dp),
    ) {
        itemsIndexed(shelves, key = { _, shelf -> shelf.id }) { shelfIndex, shelf ->
            LabeledPosterRow(
                landscape = compactContinue && shelf.id == "continue",
                upFocus = filtersFocus.takeIf { shelfIndex == 0 },
                title = when (shelf.id) {
                    "continue" -> ui.getString(R.string.ui_continue_watching_81ebbe)
                    "recent" -> ui.getString(R.string.ui_recently_added_96ec5d)
                    "mylist" -> ui.getString(R.string.ui_my_list_e957f4)
                    else -> shelf.title
                },
                entries = shelf.entries,
                focusId = if (shelf.id == restoreShelfId) restoreItemId else null,
                menuFocus = menuFocus,
                onPlay = onPlay,
                onSelectShow = onSelectShow,
                onFocused = { entry ->
                    restoreItemId = null
                    restoreShelfId = null
                    onFocused(entry)
                },
                onToggleMyList = onToggleMyList,
            )
        }
    }
}

/**
 * Every title once, in a grid: type chips and a sort pill above it. Focus moves along the pills and down into the grid, back up
 * from its first row, and left from the first column to the menu; a show opened from here returns to the same poster.
 */
@Composable
private fun TitlesGrid(
    videos: List<Video>,
    filter: String,
    onFilter: (String) -> Unit,
    sort: TitlesSort,
    onSort: (TitlesSort) -> Unit,
    focusId: String?,
    menuFocus: FocusRequester,
    onPlay: (Video) -> Unit,
    onSelectShow: (TvShow) -> Unit,
    onToggleMyList: (LibraryEntry) -> Unit,
    onFocused: (LibraryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val entries = remember(videos, filter, sort) { allTitlesEntries(videos, filter, sort) }
    val gridState = rememberLazyGridState()
    LaunchedEffect(focusId, entries) {
        val index = entries.indexOfFirst { it.id == focusId }
        if (index >= 0) gridState.scrollToItem(index)
    }
    val sortLabel = when (sort) {
        TitlesSort.RecentlyAdded -> ui.getString(R.string.ui_recently_added_96ec5d)
        TitlesSort.TitleAZ -> ui.getString(R.string.tv_sort_title)
        TitlesSort.Year -> ui.getString(R.string.tv_sort_year)
    }
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(top = 16.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterPill(ui.getString(R.string.ui_all_a52ace), selected = filter == "all", menuFocus = menuFocus) { onFilter("all") }
            FilterPill(ui.getString(R.string.ui_movies_dff924), selected = filter == "movie", menuFocus = menuFocus) { onFilter("movie") }
            FilterPill(ui.getString(R.string.ui_tv_shows_6adcc6), selected = filter == "tv", menuFocus = menuFocus) { onFilter("tv") }
            Spacer(Modifier.width(16.dp))
            // OK steps through the orders: Recently added, Title A–Z, Year.
            FilterPill(
                label = ui.getString(R.string.tv_sort, sortLabel), selected = false, outlined = true, menuFocus = menuFocus,
                onClick = { onSort(TitlesSort.entries[(sort.ordinal + 1) % TitlesSort.entries.size]) },
            )
            Text("${entries.size}", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(start = 12.dp))
        }
        if (entries.isEmpty()) {
            EmptySearchResult(ui.getString(R.string.ui_no_titles_match_these_filters_a0f06f), Modifier.weight(1f))
            return@Column
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val gap = 20.dp
            val columns = ((maxWidth + gap) / (GRID_CARD_WIDTH + gap)).toInt().coerceAtLeast(1)
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                state = gridState,
                modifier = Modifier.fillMaxSize().focusRestorer(),
                contentPadding = PaddingValues(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                    // The first column goes Left to the menu, as the first poster of a row does.
                    val rowIndex = if (index % columns == 0) 0 else 1
                    when (entry) {
                        is MovieEntry -> PosterCard(
                            title = entry.title, caption = entry.title, poster = entry.video.posterModel(), fallbackPoster = entry.video.posterFallbackModel(), progress = entry.progress,
                            preparing = entry.video.tier == "ingesting", prepareProgress = entry.video.ingestProgress, inMyList = entry.inMyList,
                            sourceBadge = sourceBadge(entry.video.sourceKinds), unavailable = entry.video.unavailable, requestFocus = entry.id == focusId, menuFocus = menuFocus, rowIndex = rowIndex,
                            onFocused = { onFocused(entry) }, onClick = { onPlay(entry.video) }, onLongClick = { onToggleMyList(entry) },
                        )
                        is ShowEntry -> PosterCard(
                            title = entry.title, caption = entry.title, poster = entry.show.poster, fallbackPoster = entry.show.posterFallback, progress = entry.progress,
                            preparing = false, prepareProgress = null, inMyList = entry.inMyList,
                            badge = entry.show.episodes.singleOrNull()?.episodeBadge() ?: "${entry.show.episodes.size} EP",
                            sourceBadge = sourceBadge(entry.show.episodes.flatMap { it.sourceKinds }.toSet()), unavailable = entry.show.episodes.all { it.unavailable },
                            requestFocus = entry.id == focusId, menuFocus = menuFocus, rowIndex = rowIndex,
                            onFocused = { onFocused(entry) }, onClick = { onSelectShow(entry.show) }, onLongClick = { onToggleMyList(entry) },
                        )
                    }
                }
            }
        }
    }
}

/** A portrait poster's width, which the grid's columns are counted in. */
private val GRID_CARD_WIDTH = 128.dp

/** A wide Continue Watching card: 99 dp high, against 192 dp for a portrait poster. */
private val CONTINUE_CARD_WIDTH = 176.dp

@Composable
private fun LabeledPosterRow(
    landscape: Boolean,
    upFocus: FocusRequester?,
    title: String,
    entries: List<LibraryEntry>,
    focusId: String?,
    menuFocus: FocusRequester,
    onPlay: (Video) -> Unit,
    onSelectShow: (TvShow) -> Unit,
    onFocused: (LibraryEntry) -> Unit,
    onToggleMyList: (LibraryEntry) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(focusId, entries) {
        val index = entries.indexOfFirst { it.id == focusId }
        if (index >= 0) listState.scrollToItem(index)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                title,
                color = Color.White,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${entries.size}",
                color = Muted,
                fontSize = 13.sp,
                modifier = Modifier.padding(start = 10.dp, bottom = 2.dp),
            )
        }
        LazyRow(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .focusRestorer(),
            contentPadding = PaddingValues(start = 4.dp, end = 40.dp, top = 14.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.Top,
        ) {
            itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                when (entry) {
                    is MovieEntry -> PosterCard(
                        title = entry.title,
                        caption = entry.title,
                        poster = if (landscape) entry.video.landscapeModel() else entry.video.posterModel(),
                        fallbackPoster = if (landscape && entry.video.landscapeModel() != entry.video.posterModel()) entry.video.posterModel() else entry.video.posterFallbackModel(),
                        landscape = landscape,
                        cardWidth = if (landscape) CONTINUE_CARD_WIDTH else null,
                        upFocus = upFocus,
                        progress = entry.progress,
                        preparing = entry.video.tier == "ingesting",
                        prepareProgress = entry.video.ingestProgress,
                        inMyList = entry.inMyList,
                        sourceBadge = sourceBadge(entry.video.sourceKinds), unavailable = entry.video.unavailable,
                        requestFocus = entry.id == focusId,
                        menuFocus = menuFocus,
                        rowIndex = index,
                        onFocused = { onFocused(entry) },
                        onClick = { onPlay(entry.video) },
                        onLongClick = { onToggleMyList(entry) },
                    )
                    is ShowEntry -> PosterCard(
                        title = entry.title,
                        caption = entry.title,
                        poster = if (landscape) entry.show.landscapeArt else entry.show.poster,
                        fallbackPoster = if (landscape && entry.show.landscapeArt != entry.show.poster) entry.show.poster else entry.show.posterFallback,
                        landscape = landscape,
                        cardWidth = if (landscape) CONTINUE_CARD_WIDTH else null,
                        upFocus = upFocus,
                        progress = entry.progress,
                        preparing = false,
                        prepareProgress = null,
                        inMyList = entry.inMyList,
                        badge = entry.show.episodes.singleOrNull()?.episodeBadge() ?: "${entry.show.episodes.size} EP",
                        sourceBadge = sourceBadge(entry.show.episodes.flatMap { it.sourceKinds }.toSet()), unavailable = entry.show.episodes.all { it.unavailable },
                        requestFocus = entry.id == focusId,
                        menuFocus = menuFocus,
                        rowIndex = index,
                        onFocused = { onFocused(entry) },
                        onClick = { onSelectShow(entry.show) },
                        onLongClick = { onToggleMyList(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    show: TvShow,
    hero: LibraryEntry?,
    focusEpisodeId: String?,
    menuFocus: FocusRequester,
    onBack: () -> Unit,
    onPlay: (Video) -> Unit,
    onFocused: (Video) -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    BackHandler(onBack = onBack)
    val listState = rememberLazyListState()
    val targetId = focusEpisodeId?.takeIf { id -> show.episodes.any { it.id == id } }
        ?: show.nextEpisode()?.id
    LaunchedEffect(show.id, targetId) {
        val index = show.episodes.indexOfFirst { it.id == targetId }
        if (index >= 0) listState.scrollToItem(index)
    }
    val episode = (hero as? MovieEntry)?.video
    HeroHeader(
        title = show.title,
        metadata = episode?.metadataParts() ?: ShowEntry(show).metadataParts(ui),
        overview = episode?.let { listOfNotNull(it.episodeTitle, it.overview).joinToString(" — ").ifBlank { null } }
            ?: ShowEntry(show).overview,
        hint = ui.getString(R.string.ui_ok_to_play_back_for_all_titles_df524e),
        progress = hero?.progress ?: 0f,
        remaining = hero?.remainingLabel(ui),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilterPill(ui.getString(R.string.ui_all_titles_531868), selected = false, outlined = true, menuFocus = menuFocus, onClick = onBack)
        Text(
            show.seasonSummary(ui),
            color = Muted,
            fontSize = 14.sp,
            modifier = Modifier.padding(start = 16.dp),
        )
    }
    LazyRow(
        state = listState,
        modifier = Modifier.fillMaxWidth().focusRestorer(),
        contentPadding = PaddingValues(start = 4.dp, end = 48.dp, top = 16.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        itemsIndexed(show.episodes, key = { _, item -> item.id }) { index, item ->
            PosterCard(
                title = item.showTitle(),
                caption = item.episodeCaption(ui),
                poster = if (item.isPrivate) privateThumbnail(item.id) else item.backdropUrl ?: item.posterUrl ?: show.poster,
                fallbackPoster = if (item.isPrivate || item.backdropUrl != null) null else item.posterFallbackModel() ?: show.posterFallback,
                progress = item.progressFraction(),
                preparing = item.tier == "ingesting",
                prepareProgress = item.ingestProgress,
                landscape = true,
                badge = item.episodeBadge(),
                sourceBadge = sourceBadge(item.sourceKinds),
                unavailable = item.unavailable,
                requestFocus = item.id == targetId,
                menuFocus = menuFocus,
                rowIndex = index,
                onFocused = { onFocused(item) },
                onClick = { onPlay(item) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
/** The phone app's Unavailable red, for titles no source can play. */
private val UnavailableRed = Color(0xFFD93B3B)

@Composable
private fun PosterCard(
    title: String,
    caption: String?,
    /** A URL, or a drawable for a private title's stand-in. */
    poster: Any?,
    /** #245: drawn when [poster] can't be loaded. */
    fallbackPoster: Any? = null,
    progress: Float,
    preparing: Boolean,
    prepareProgress: Int? = null,
    landscape: Boolean = false,
    cardWidth: Dp? = null,
    /** Where Up goes, when it must not be left to the nearest item. */
    upFocus: FocusRequester? = null,
    badge: String? = null,
    /** Where the title plays from, top left under any episode badge. */
    sourceBadge: String? = null,
    /** No source can play it now: the art is dimmed and a red Unavailable badge replaces the source badge. */
    unavailable: Boolean = false,
    inMyList: Boolean = false,
    requestFocus: Boolean = false,
    menuFocus: FocusRequester? = null,
    rowIndex: Int = 0,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var focused by remember { mutableStateOf(false) }
    var imageFailed by remember(poster) { mutableStateOf(false) }
    var useFallback by remember(poster) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(requestFocus) {
        if (!requestFocus) return@LaunchedEffect
        repeat(8) {
            withFrameNanos { }
            val focusedNow = runCatching { focusRequester.requestFocus() }.getOrDefault(false)
            if (focusedNow) return@LaunchedEffect
        }
    }
    val scale by animateFloatAsState(if (focused) 1.08f else 1f, tween(140), label = "poster-scale")
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .width(cardWidth ?: if (landscape) 240.dp else 128.dp)
            .zIndex(if (focused) 1f else 0f)
            .then(if (menuFocus != null) Modifier.rowStartMenuFocus(menuFocus, rowIndex) else Modifier)
            .upToFilters(upFocus)
            .focusRequester(focusRequester)
            .onFocusChanged {
                // Track the whole card; focus lives on clickable's own focus target.
                val now = it.hasFocus
                if (now && !focused) onFocused()
                focused = now
            }
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(interactionSource = null, indication = null, onClick = onClick, onLongClick = onLongClick)
                } else {
                    Modifier.clickable(interactionSource = null, indication = null, onClick = onClick)
                },
            ),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(if (landscape) 16f / 9f else 2f / 3f)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .then(
                    if (focused) Modifier.drawBehind {
                        drawRoundRect(
                            color = Cyan.copy(alpha = 0.55f),
                            topLeft = Offset(-4.dp.toPx(), -4.dp.toPx()),
                            size = Size(size.width + 8.dp.toPx(), size.height + 8.dp.toPx()),
                            cornerRadius = CornerRadius(16.dp.toPx()),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    } else Modifier,
                )
                .clip(shape)
                .background(PanelRaised)
                .border(if (focused) 3.dp else 1.dp, if (focused) Paper else Color.White.copy(alpha = 0.06f), shape),
        ) {
            when {
                poster != null && !imageFailed -> AsyncImage(
                    model = if (useFallback) fallbackPoster else poster,
                    contentDescription = ui.getString(R.string.ui_poster_9ca171, title),
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    onError = { if (!useFallback && fallbackPoster != null) useFallback = true else imageFailed = true },
                )
                else -> PlaceholderArt(title, landscape)
            }
            if (unavailable) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
            // Top left, where poster art rarely puts its title: the episode badge, then where the title plays from.
            val placeBadge = if (unavailable) ui.getString(R.string.ui_badge_unavailable) else sourceBadge
            if (badge != null || placeBadge != null) {
                Column(Modifier.align(Alignment.TopStart)) {
                    badge?.let { CardBadge(it, Ink.copy(alpha = 0.78f), Paper) }
                    placeBadge?.let {
                        CardBadge(
                            it,
                            if (unavailable) UnavailableRed else Ink.copy(alpha = 0.78f),
                            Paper,
                            if (badge != null) Modifier.offset(y = (-8).dp) else Modifier,
                        )
                    }
                }
            }
            if (inMyList) {
                CardBadge("✓", Acid, Ink, Modifier.align(Alignment.TopEnd))
            }
            if (preparing) {
                PreparationProgressBar(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    progress = prepareProgress?.coerceIn(0, 100)?.div(100f),
                )
            } else if (progress > 0f) {
                Box(Modifier.fillMaxWidth().height(5.dp).align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.55f))) {
                    Box(Modifier.fillMaxWidth(progress.coerceIn(0.04f, 1f)).fillMaxHeight().background(Cyan))
                }
            }
        }
        if (caption != null) {
            Text(
                caption,
                color = if (focused) Paper else Muted,
                fontSize = 13.sp,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = if (focused) 12.dp else 8.dp, start = 2.dp, end = 2.dp),
            )
        }
    }
}

/** Artwork for titles without a poster: a per-title tint with a monogram. */
@Composable
private fun PlaceholderArt(title: String, landscape: Boolean) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.linearGradient(placeholderGradient(title))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            monogram(title),
            color = Color.White.copy(alpha = 0.9f),
            fontSize = if (landscape) 34.sp else 38.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
        )
    }
}

@Composable
private fun CardBadge(label: String, background: Color, color: Color, modifier: Modifier = Modifier) {
    Text(
        label,
        color = color,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .padding(8.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(background)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
internal fun PreparationProgressBar(modifier: Modifier = Modifier, progress: Float? = null) {
    val transition = rememberInfiniteTransition(label = "preparation-progress")
    val animated by transition.animateFloat(
        initialValue = .18f,
        targetValue = .82f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_100, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "preparation-progress-value",
    )
    val fraction = progress?.coerceIn(0.02f, 1f) ?: animated
    Box(modifier.fillMaxWidth().height(4.dp).background(Color.Black.copy(alpha = .45f))) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Cyan))
    }
}

@Composable
private fun EmptySearchResult(message: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(bottom = 48.dp), contentAlignment = Alignment.Center) {
        Text(message, color = Muted, fontSize = 18.sp)
    }
}

@Composable
private fun EmptyLibrary(onRefresh: () -> Unit, modifier: Modifier = Modifier) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    Box(modifier.fillMaxSize().padding(bottom = 40.dp), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(PanelSoft.copy(alpha = 0.9f))
                .border(1.dp, Outline, RoundedCornerShape(20.dp))
                .padding(horizontal = 44.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(ui.getString(R.string.ui_nothing_here_yet_49abaf), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(10.dp))
            Text(
                ui.getString(R.string.ui_on_your_phone_open_cablegram_and_tap_import_to_add_vid_f88e31),
                color = Muted,
                fontSize = 16.sp,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                ui.getString(R.string.ui_tip_connect_telegram_in_the_phone_app_import_connected_a039b5),
                color = Slate,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(22.dp))
            Button(onClick = onRefresh) { Text(ui.getString(R.string.ui_check_again_fb7099)) }
        }
    }
}

private data class LibraryShelf(
    val id: String,
    val title: String,
    val entries: List<LibraryEntry>,
)

internal data class LibraryShelfSummary(
    val id: String,
    val title: String,
    val entryIds: List<String>,
)

internal fun summarizeLibraryShelves(
    videos: List<Video>,
    selectedType: String = "all",
    selectedGenre: String? = null,
): List<LibraryShelfSummary> = buildLibraryShelves(videos, selectedType, selectedGenre).map { shelf ->
    LibraryShelfSummary(shelf.id, shelf.title, shelf.entries.map { it.id })
}

private fun buildLibraryShelves(
    videos: List<Video>,
    selectedType: String,
    selectedGenre: String?,
): List<LibraryShelf> {
    val typed = when (selectedType) {
        "tv" -> videos.filter { it.mediaType == "tv" }
        "movie" -> videos.filter { it.mediaType != "tv" }
        "mylist" -> videos.filter { it.inMyList }
        else -> videos
    }
    val scoped = selectedGenre?.let { genre -> typed.filter { genre in it.genres } } ?: typed
    val catalog = toLibraryEntries(scoped).sortedByDescending { it.addedAt }
    if (catalog.isEmpty()) return emptyList()

    val continueWatching = continueWatchingEntries(scoped)
    // The Continue and My List destinations are single lists; repeating the
    // Home shelves ("Recently Added", genres) inside them was confusing.
    when (selectedType) {
        "watchlist" -> return if (continueWatching.isEmpty()) emptyList() else listOf(LibraryShelf("continue", "Continue Watching", continueWatching))
        "mylist" -> return listOf(LibraryShelf("mylist", "My List", catalog))
    }
    val recentlyAdded = catalog.take(24)
    val shelves = mutableListOf<LibraryShelf>()
    if (continueWatching.isNotEmpty()) {
        shelves += LibraryShelf("continue", "Continue Watching", continueWatching)
    }
    if (recentlyAdded.isNotEmpty()) {
        shelves += LibraryShelf("recent", "Recently Added", recentlyAdded)
    }
    val myList = toLibraryEntries(scoped.filter { it.inMyList }).sortedByDescending { it.addedAt }
    if (myList.isNotEmpty()) {
        shelves += LibraryShelf("mylist", "My List", myList)
    }
    if (selectedGenre == null) {
        // The account's own collections (made on the phone), one row each, after My List.
        scoped.flatMap { it.collections }.distinctBy { it.id }.sortedBy { it.name.lowercase() }.forEach { collection ->
            val entries = toLibraryEntries(scoped.filter { video -> video.collections.any { it.id == collection.id } }).sortedByDescending { it.addedAt }
            if (entries.isNotEmpty()) shelves += LibraryShelf("collection:${collection.id}", collection.name, entries)
        }
        scoped.flatMap { it.genres }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().forEach { genre ->
            val genreEntries = toLibraryEntries(scoped.filter { genre in it.genres }).sortedByDescending { it.addedAt }
            if (genreEntries.isNotEmpty()) {
                shelves += LibraryShelf("genre:$genre", genre, genreEntries)
            }
        }
    }
    return shelves
}

/** How the "All titles" grid is ordered. */
internal enum class TitlesSort { RecentlyAdded, TitleAZ, Year }

/**
 * Every title once, as one poster each (a show's episodes together), narrowed to [type] ("all", "movie" or "tv") and sorted.
 * A show counts as its newest episode for "recently added" and as its earliest year for "year"; unknown years go last. Ties fall
 * back to the title, then the id, so the order never flickers.
 */
private fun allTitlesEntries(videos: List<Video>, type: String, sort: TitlesSort): List<LibraryEntry> {
    val typed = when (type) {
        "tv" -> videos.filter { it.mediaType == "tv" }
        "movie" -> videos.filter { it.mediaType != "tv" }
        else -> videos
    }
    fun LibraryEntry.year(): Int = when (this) {
        is MovieEntry -> video.releaseYear
        is ShowEntry -> show.episodes.mapNotNull { it.releaseYear }.minOrNull()
    } ?: Int.MIN_VALUE
    val order: Comparator<LibraryEntry> = when (sort) {
        TitlesSort.RecentlyAdded -> compareByDescending<LibraryEntry> { it.addedAt }
        TitlesSort.TitleAZ -> compareBy<LibraryEntry> { it.title.lowercase() }
        TitlesSort.Year -> compareByDescending<LibraryEntry> { it.year() }
    }
    return toLibraryEntries(typed).sortedWith(order.then(compareBy<LibraryEntry>({ it.title.lowercase() }, { it.id })))
}

/** The ids of the "All titles" grid in order (for tests). */
internal fun summarizeAllTitles(videos: List<Video>, type: String = "all", sort: TitlesSort = TitlesSort.RecentlyAdded): List<String> =
    allTitlesEntries(videos, type, sort).map { it.id }

private fun toLibraryEntries(videos: List<Video>): List<LibraryEntry> {
    val shows = videos.filter { it.mediaType == "tv" }
        .groupBy { it.tvShowKey() }
        .map { (key, episodes) -> ShowEntry(TvShow(key, episodes.sortedWith(episodeComparator))) }
    val movies = videos.filter { it.mediaType != "tv" }.map(::MovieEntry)
    return movies + shows
}

/** Films in progress, and each show at the episode to watch now ([TvShow.upNext]); the last watched comes first. */
private fun continueWatchingEntries(videos: List<Video>): List<LibraryEntry> =
    toLibraryEntries(videos).mapNotNull { entry ->
        when (entry) {
            is MovieEntry -> entry.takeIf { it.video.inProgress() }?.let { it to it.video.watchedAtMs }
            is ShowEntry -> entry.show.upNext()?.let { episode ->
                ShowEntry(TvShow(entry.id, listOf(episode))) to entry.show.lastWatched()?.watchedAtMs
            }
        }
    }.sortedWith(
        compareByDescending<Pair<LibraryEntry, Long?>> { it.second ?: 0L }.thenByDescending { (entry, _) ->
            when (entry) {
                is MovieEntry -> entry.video.resumePositionSeconds ?: 0
                is ShowEntry -> entry.show.episodes.first().resumePositionSeconds ?: 0
            }
        },
    ).map { it.first }

private fun Video.inProgress() = (resumePositionSeconds ?: 0) > 0

private sealed interface LibraryEntry {
    val id: String
    val title: String
    val addedAt: String
    val inMyList: Boolean
    val overview: String?
    val backdropUrl: String?
    /** Watched fraction shown on the card and hero (0 when not started). */
    val progress: Float
    fun metadataParts(ui: Resources): List<String>
    fun remainingLabel(ui: Resources): String?
    fun actionHint(ui: Resources): String
    fun myListVideoIds(): List<String>
}

private data class MovieEntry(val video: Video) : LibraryEntry {
    override val id = video.id
    override val title = video.heroTitle()
    override val addedAt = video.addedAtTimestamp
    override val inMyList = video.inMyList
    override val overview = video.overview
    override val backdropUrl = video.backdropUrl
    override val progress = video.progressFraction()
    override fun metadataParts(ui: Resources) = video.metadataParts()
    override fun remainingLabel(ui: Resources) = video.remainingLabel(ui)
    override fun actionHint(ui: Resources) = listOf(
        ui.getString(if ((video.resumePositionSeconds ?: 0) > 0) R.string.tv_hint_resume else R.string.tv_hint_play),
        ui.getString(if (inMyList) R.string.tv_hint_list_remove else R.string.tv_hint_list_add),
    ).joinToString("  ·  ")
    override fun myListVideoIds() = listOf(video.id)
}

private data class ShowEntry(val show: TvShow) : LibraryEntry {
    override val id = show.id
    override val title = show.title
    override val addedAt = show.addedAt
    override val inMyList = show.episodes.any { it.inMyList }
    override val overview = show.heroEpisode().overview
    override val backdropUrl = show.episodes.firstNotNullOfOrNull { it.backdropUrl }
    override val progress = show.heroEpisode().progressFraction()
    override fun metadataParts(ui: Resources) = listOfNotNull(
        ui.getString(R.string.tv_series),
        show.seasonSummary(ui),
        show.episodes.flatMap { it.genres }.distinct().take(2).joinToString(", ").ifBlank { null },
    )
    override fun remainingLabel(ui: Resources) = show.heroEpisode().takeIf { (it.resumePositionSeconds ?: 0) > 0 }?.let { episode ->
        listOfNotNull(episode.episodeBadge(), episode.remainingLabel(ui)).joinToString(" · ")
    }
    override fun actionHint(ui: Resources) = listOf(
        ui.getString(R.string.tv_hint_episodes),
        ui.getString(if (inMyList) R.string.tv_hint_list_remove else R.string.tv_hint_list_add),
    ).joinToString("  ·  ")
    override fun myListVideoIds() = show.episodes.map { it.id }
}

private data class TvShow(val id: String, val episodes: List<Video>) {
    val title: String = episodes.first().showTitle()
    private val withPoster: Video? = episodes.firstOrNull { !it.posterUrl.isNullOrBlank() }
    val posterUrl: String? = withPoster?.posterUrl
    /** The show's card: an episode's poster, else the private stand-in when an episode is private. */
    val poster: Any? = posterUrl ?: episodes.firstOrNull { it.isPrivate }?.let { privateThumbnail(id) }
    /** #245: that episode's fallback, when its poster (a channel photo on the phone) can't be loaded. */
    val posterFallback: Any? = withPoster?.posterFallbackModel()
    /** Wide artwork for a landscape card: a public episode's backdrop, else the poster. */
    val landscapeArt: Any? = episodes.firstOrNull { !it.isPrivate && !it.backdropUrl.isNullOrBlank() }?.backdropUrl ?: poster
    val addedAt: String = episodes.maxOf { it.addedAtTimestamp }

    /** The episode played last; without times (an older server), the one furthest in. */
    fun lastWatched(): Video? = episodes.filter { it.finished || it.inProgress() }
        .maxWithOrNull(compareBy<Video>({ it.watchedAtMs ?: 0L }, { it.resumePositionSeconds ?: 0 }))

    /**
     * The episode to watch now: the last one played, or once that is finished the next unfinished one after it. An earlier
     * episode left just before its end doesn't hold the show back. Null when not started, or when nothing newer is there yet.
     */
    fun upNext(): Video? {
        val last = lastWatched() ?: return null
        if (!last.finished) return last
        return episodes.drop(episodes.indexOf(last) + 1).firstOrNull { !it.finished }
    }

    fun heroEpisode(): Video = upNext() ?: lastWatched() ?: episodes.first()

    /** The episode to land on when the show opens. */
    fun nextEpisode(): Video? = heroEpisode()

    fun seasonSummary(ui: Resources): String {
        val seasons = episodes.mapNotNull { it.seasonNumber }.distinct().size
        val count = ui.getQuantityString(R.plurals.tv_episodes, episodes.size, episodes.size)
        return if (seasons > 1) "${ui.getQuantityString(R.plurals.tv_seasons, seasons, seasons)} · $count" else count
    }
}

/** The show under [key] now, or, when a correction gave it another key, the one that holds one of [episodeIds]. */
private fun currentShow(shows: Map<String, TvShow>, key: String, episodeIds: Collection<String>): TvShow? =
    shows[key] ?: shows.values.firstOrNull { show -> show.episodes.any { it.id in episodeIds } }

/** The badge of the episode a show stands at in Continue Watching, by show key (for tests). */
internal fun continueWatchingEpisodes(videos: List<Video>): Map<String, String?> =
    continueWatchingEntries(videos).filterIsInstance<ShowEntry>().associate { it.id to it.show.episodes.single().episodeBadge() }

/** The episodes an open show's page lists after the library changed from [before] to [now] (for tests). */
internal fun openShowEpisodeIds(before: List<Video>, now: List<Video>, key: String): List<String>? {
    fun shows(videos: List<Video>) = toLibraryEntries(videos).filterIsInstance<ShowEntry>().associate { it.id to it.show }
    val opened = shows(before)[key] ?: return null
    return currentShow(shows(now), key, opened.episodes.map { it.id })?.episodes?.map { it.id }
}

private val episodeComparator = compareBy<Video>(
    { it.seasonNumber ?: Int.MAX_VALUE },
    { it.episodeNumber ?: Int.MAX_VALUE },
    { it.addedAtTimestamp },
)

internal const val RECEIVING_TITLE = "Receiving..."

internal fun Video.displayTitle(): String {
    val base = showTitle()
    return if (mediaType == "tv" && seasonNumber != null && episodeNumber != null && !isCatalogPending()) {
        "$base · S${seasonNumber.toString().padStart(2, '0')}E${episodeNumber.toString().padStart(2, '0')}"
    } else base
}

internal fun Video.showTitle(): String {
    if (isCatalogPending()) return RECEIVING_TITLE
    val candidate = title?.trim()
    return candidate
        ?.takeIf { it.isNotBlank() && it != RECEIVING_TITLE && !it.looksLikeInternalIdentifier() }
        ?: "Personal video"
}

private fun String.looksLikeInternalIdentifier(): Boolean {
    if (length >= 12 && all { it.isDigit() || it == '_' || it == '-' }) return true
    val normalized = lowercase()
    return normalized.contains("webrip") || normalized.contains("bluray") ||
        normalized.contains("softsub") || normalized.contains("1080p") ||
        normalized.contains("2160p") || normalized.matches(Regex("^(hot|telegram|file)[ _-].*"))
}

internal fun Video.isCatalogPending(): Boolean {
    if (title == RECEIVING_TITLE) return true
    if (matchStatus != "pending") return false
    if (tier != "ingesting") return false
    val stage = ingestStage?.lowercase()
    return stage.isNullOrBlank() || stage == "catalog" || (ingestProgress ?: 0) < 10
}

internal fun Video.tvShowKey(): String = when {
    isCatalogPending() -> "pending:$id"
    else -> tmdbId?.let { "tmdb:$it" } ?: "title:${showTitle().trim().lowercase()}"
}

private fun Video.heroTitle(): String = showTitle()

internal fun Video.episodeBadge(): String? = when {
    seasonNumber != null && episodeNumber != null -> "S$seasonNumber · E$episodeNumber"
    episodeNumber != null -> "E$episodeNumber"
    else -> null
}

internal fun Video.episodeCaption(ui: Resources): String =
    episodeTitle?.takeIf { it.isNotBlank() } ?: episodeNumber?.let { ui.getString(R.string.tv_episode_number, it) } ?: displayTitle()

/** A landscape card's artwork: the backdrop, else the poster (a private title keeps its stand-in). */
private fun Video.landscapeModel(): Any? = if (isPrivate) posterModel() else backdropUrl?.takeIf { it.isNotBlank() } ?: posterModel()

/** "1h 52m" / "48m". */
internal fun formatRuntime(seconds: Int): String {
    val minutes = (seconds + 30) / 60
    return if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes.coerceAtLeast(1)}m"
}

internal fun Video.remainingLabel(ui: Resources): String? {
    val position = resumePositionSeconds ?: return null
    val duration = durationSeconds ?: return null
    if (position <= 0 || duration <= 0 || position >= duration) return null
    return ui.getString(R.string.tv_time_left, formatRuntime(duration - position))
}

private fun Video.progressFraction(): Float {
    val duration = durationSeconds ?: return if ((resumePositionSeconds ?: 0) > 0) 0.35f else 0f
    if (duration <= 0) return 0f
    return ((resumePositionSeconds ?: 0).toFloat() / duration.toFloat()).coerceIn(0f, 1f)
}

internal fun Video.metadataParts(): List<String> = listOfNotNull(
    if (mediaType == "tv") episodeBadge() else releaseYear?.toString(),
    durationSeconds?.takeIf { it > 0 }?.let(::formatRuntime),
    genres.take(2).joinToString(", ").ifBlank { null },
    resolution?.uppercase()?.replace('_', ' '),
)
