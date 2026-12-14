@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)
package app.koma.reader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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

@Composable
private fun Koma(model: KomaModel) {
    val nav = rememberNavController()
    val tabs = listOf("discover", "library", "updates", "offline")
    val entry by nav.currentBackStackEntryAsState()
    val current = tabs.indexOf(entry?.destination?.route)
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
                NavHost(navController = nav, startDestination = tabs.first()) {
                    composable(tabs[0]) { Discover() }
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
                        if (current != i) nav.navigate(tabs[i]) {
                            popUpTo(tabs[0]) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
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

