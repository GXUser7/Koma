@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)
package app.koma.reader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.*
import app.koma.reader.core.SearchFilter
import app.koma.reader.ui.*
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<KomaModel> {
        viewModelFactory { initializer { KomaModel(application as KomaApp) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) intent.data?.let(model::login)
        setContent { KomaTheme { Koma(model) } }
    }

    override fun onResume() {
        super.onResume()
        (application as KomaApp).onActivityResumed()
    }

    override fun onPause() {
        (application as KomaApp).onActivityPaused(isChangingConfigurations)
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            (application as KomaApp).onActivityStopped()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(model::login)
    }
}

private const val ROUTE_TABS = "tabs"
private val screenMotion = tween<IntOffset>(240)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.slideOffset(
    entering: Boolean, pop: Boolean
): (Int) -> Int {
    // The foreground screen covers the previous one, which moves a quarter of the way.
    return if (entering != pop) { width -> width } else { width -> -width / 4 }
}

@Composable
private fun Koma(model: KomaModel) {
    val nav = rememberNavController()
    val scope = rememberCoroutineScope()
    val tabPager = rememberPagerState(initialPage = 0, pageCount = { 4 })
    val entry by nav.currentBackStackEntryAsState()
    val currentRoute = entry?.destination?.route
    val showDock = currentRoute == ROUTE_TABS || currentRoute == "search"
    val activeTab = if (currentRoute == "search") 0 else tabPager.targetPage
    val snackbarBottom by animateDpAsState(if (showDock) 82.dp else 12.dp, label = "snackbarBottom")
    val books by model.books.collectAsStateWithLifecycle()
    val busy by model.resolving.collectAsStateWithLifecycle()
    val challenge by model.challenge.collectAsStateWithLifecycle()
    val messages = remember { SnackbarHostState() }
    var settings by remember { mutableStateOf(false) }
    var offlineImportTrigger by remember { mutableIntStateOf(0) }
    val ops = remember {
        Actions(open = { manga -> model.open(manga) { nav.navigate("details") { launchSingleTop = true } } },
            read = { book -> model.reading.value = book; nav.navigate("reader") { launchSingleTop = true } },
            back = { nav.popBackStack() }, settings = { settings = true })
    }
    val openSearchScreen: (SearchFilter) -> Unit = { filter ->
        model.searchStart = filter
        nav.navigate("search") { launchSingleTop = true }
    }
    val lastReadingBook = remember(books) {
        books.firstOrNull { it.inLibrary && it.chapterKey.isNotBlank() }
    }
    val dockFab = remember(currentRoute, activeTab, lastReadingBook) {
        when {
            currentRoute == "search" -> null
            activeTab == 0 -> DockFabAction(R.drawable.ic_search, "Поиск") {
                openSearchScreen(SearchFilter())
            }
            activeTab == 1 -> if (lastReadingBook != null) {
                DockFabAction(R.drawable.ic_play_arrow, "Продолжить чтение") {
                    model.action {
                        val ch = model.dao.chapter(lastReadingBook.chapterKey)
                        if (ch != null) {
                            ops.read(
                                Reading(
                                    lastReadingBook.manga,
                                    ch.copy(page = lastReadingBook.page),
                                    effectiveAutoRu(lastReadingBook.autoRu, ch.chapter.language)
                                )
                            )
                        } else {
                            ops.open(lastReadingBook.manga)
                        }
                    }
                }
            } else {
                DockFabAction(R.drawable.ic_search, "Найти мангу") {
                    openSearchScreen(SearchFilter())
                }
            }
            activeTab == 2 -> DockFabAction(R.drawable.ic_refresh, "Проверить обновления") {
                model.storage.checkNow()
            }
            activeTab == 3 -> DockFabAction(R.drawable.ic_file_open, "Импорт CBZ / PDF") {
                offlineImportTrigger++
            }
            else -> null
        }
    }
    BackHandler(enabled = currentRoute == ROUTE_TABS && tabPager.currentPage != 0) {
        scope.launch { tabPager.animateScrollToPage(0) }
    }
    LaunchedEffect(model) { for (message in model.messages) messages.showSnackbar(message) }
    CompositionLocalProvider(Model provides model, actions provides ops) {
        Surface(Modifier.fillMaxSize(), color = C.surface) {
            Box {
                NavHost(
                    navController = nav,
                    startDestination = ROUTE_TABS,
                    enterTransition = { slideInHorizontally(screenMotion, slideOffset(entering = true, pop = false)) },
                    exitTransition = { slideOutHorizontally(screenMotion, slideOffset(entering = false, pop = false)) },
                    popEnterTransition = { slideInHorizontally(screenMotion, slideOffset(entering = true, pop = true)) },
                    popExitTransition = { slideOutHorizontally(screenMotion, slideOffset(entering = false, pop = true)) }
                ) {
                    composable(ROUTE_TABS) {
                        HorizontalPager(
                            state = tabPager,
                            modifier = Modifier.fillMaxSize().background(C.surface),
                            beyondViewportPageCount = 1
                        ) { page ->
                            when (page) {
                                0 -> Box(Modifier.fillMaxSize().background(C.surface)) { Discover(openSearchScreen) }
                                1 -> Box(Modifier.fillMaxSize().background(C.surface)) { Library() }
                                2 -> Box(Modifier.fillMaxSize().background(C.surface)) { Updates() }
                                else -> Box(Modifier.fillMaxSize().background(C.surface)) { Offline(offlineImportTrigger) }
                            }
                        }
                    }
                    composable("search") {
                        Surface(Modifier.fillMaxSize(), color = C.surface) {
                            DiscoverSearchScreen(model.searchStart) { nav.popBackStack() }
                        }
                    }
                    composable("details") {
                        val m by model.details.collectAsStateWithLifecycle()
                        if (m == null) LaunchedEffect(Unit) { nav.popBackStack() }
                        else Details(m!!)
                    }
                    composable("reader") {
                        val reading by model.reading.collectAsStateWithLifecycle()
                        if (reading == null) LaunchedEffect(Unit) { nav.popBackStack() }
                        else key(reading!!.item.key) { Reader(reading!!) }
                    }
                }
                ReaderOverlay(
                    visible = showDock,
                    edge = FocusDockSide.BOTTOM,
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Dock(activeTab, books.sumOf { it.unread }, fab = dockFab) { i ->
                        if (currentRoute == "search") {
                            nav.popBackStack()
                            if (i != 0) scope.launch { tabPager.scrollToPage(i) }
                        } else if (tabPager.currentPage != i) {
                            scope.launch { tabPager.animateScrollToPage(i) }
                        }
                    }
                }
                if (busy) LoadingIndicator(Modifier.align(Alignment.Center))
                SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding()
                    .padding(bottom = snackbarBottom))
            }
        }
        if (settings) Settings { settings = false }
        challenge?.let { Verify(it) { model.challenge.value = null } }
    }
}

