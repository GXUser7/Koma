@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)
package app.koma.reader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.*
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
import app.koma.reader.ui.*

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

private val tabs = listOf("discover", "library", "updates", "offline")
private fun tabIndex(route: String?) = if (route == "search") 0 else tabs.indexOf(route)
private val screenMotion = tween<IntOffset>(240)

private fun AnimatedContentTransitionScope<NavBackStackEntry>.slideOffset(
    entering: Boolean, pop: Boolean
): (Int) -> Int {
    val from = tabIndex(initialState.destination.route)
    val to = tabIndex(targetState.destination.route)
    if (from >= 0 && to >= 0 && from != to) {
        val direction = if (entering) to.compareTo(from) else from.compareTo(to)
        return { width -> direction * width }
    }
    // The foreground screen covers the previous one, which moves a quarter of the way.
    return if (entering != pop) { width -> width } else { width -> -width / 4 }
}

@Composable
private fun Koma(model: KomaModel) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val current = tabIndex(entry?.destination?.route)
    val books by model.books.collectAsStateWithLifecycle()
    val busy by model.resolving.collectAsStateWithLifecycle()
    val challenge by model.challenge.collectAsStateWithLifecycle()
    val messages = remember { SnackbarHostState() }
    var settings by remember { mutableStateOf(false) }
    val ops = remember {
        Actions(open = { manga -> model.open(manga) { nav.navigate("details") { launchSingleTop = true } } },
            read = { book -> model.reading.value = book; nav.navigate("reader") { launchSingleTop = true } },
            back = { nav.popBackStack() }, settings = { settings = true })
    }
    LaunchedEffect(model) { for (message in model.messages) messages.showSnackbar(message) }
    CompositionLocalProvider(Model provides model, actions provides ops) {
        Surface(Modifier.fillMaxSize(), color = C.surface) {
            Box {
                NavHost(
                    navController = nav,
                    startDestination = tabs.first(),
                    enterTransition = { slideInHorizontally(screenMotion, slideOffset(entering = true, pop = false)) },
                    exitTransition = { slideOutHorizontally(screenMotion, slideOffset(entering = false, pop = false)) },
                    popEnterTransition = { slideInHorizontally(screenMotion, slideOffset(entering = true, pop = true)) },
                    popExitTransition = { slideOutHorizontally(screenMotion, slideOffset(entering = false, pop = true)) }
                ) {
                    composable(tabs[0]) {
                        Discover { filter ->
                            model.searchStart = filter
                            nav.navigate("search") { launchSingleTop = true }
                        }
                    }
                    composable("search") {
                        Surface(Modifier.fillMaxSize(), color = C.surface) {
                            DiscoverSearchScreen(model.searchStart) { nav.popBackStack() }
                        }
                    }
                    composable(tabs[1]) { Library() }
                    composable(tabs[2]) { Updates() }
                    composable(tabs[3]) { Offline() }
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
                if (current >= 0) Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Dock(current, books.sumOf { it.unread }) { i ->
                        // Leave the active Discover destination (home or search) on the stack.
                        if (current != i) {
                            if (i == 0) nav.popBackStack(tabs[current], inclusive = true, saveState = true)
                            else nav.navigate(tabs[i]) {
                                if (current != 0) popUpTo(tabs[current]) { inclusive = true; saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    }
                }
                if (busy) LoadingIndicator(Modifier.align(Alignment.Center))
                SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding()
                    .padding(bottom = if (current >= 0) 82.dp else 12.dp))
            }
        }
        if (settings) Settings { settings = false }
        challenge?.let { Verify(it) { model.challenge.value = null } }
    }
}

