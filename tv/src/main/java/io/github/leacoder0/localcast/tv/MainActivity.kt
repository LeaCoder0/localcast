package io.github.leacoder0.localcast.tv

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import io.github.leacoder0.localcast.tv.data.RemoteLaunch
import io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.ui.prepareRemotePlay
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.tv.material3.MaterialTheme
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.PlayLink
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.ui.AddServerRoute
import io.github.leacoder0.localcast.tv.ui.AddServerScreen
import io.github.leacoder0.localcast.tv.ui.BrowseRoute
import io.github.leacoder0.localcast.tv.ui.BrowseScreen
import io.github.leacoder0.localcast.tv.ui.HomeRoute
import io.github.leacoder0.localcast.tv.ui.HomeScreen
import io.github.leacoder0.localcast.tv.ui.LocalcastTheme
import io.github.leacoder0.localcast.tv.ui.PhotoRoute
import io.github.leacoder0.localcast.tv.ui.PhotoViewerScreen
import io.github.leacoder0.localcast.tv.ui.PlayerRoute
import io.github.leacoder0.localcast.tv.ui.PlayerScreen
import io.github.leacoder0.localcast.tv.ui.SearchRoute
import io.github.leacoder0.localcast.tv.ui.SearchScreen
import io.github.leacoder0.localcast.tv.ui.prepareFolderPlay

class MainActivity : ComponentActivity() {
    private val app get() = application as LocalcastApp
    /** Set once the NavHost exists; plays requested before that wait for it. */
    private var nav: NavHostController? = null

    /**
     * Open the player for a deep link or a phone request. Runs in the activity scope (not a composition effect), so it
     * also works while the activity is paused/stopped and isn't cancelled by recomposition. A video already playing
     * saves its position first; the new player replaces it.
     */
    private fun openPlay(what: String, prepare: suspend () -> PlayerRoute) {
        lifecycleScope.launch {
            val route = prepare()
            while (nav == null) delay(50)
            app.savePlayer?.invoke()
            Log.i("LocalcastLink", "opening $what: ${route.title}")
            nav?.navigate(route) { popUpTo(HomeRoute) }
            // A phone request may arrive while another app is in front. With "Display over other apps" Android allows
            // the background start; without it the start would be blocked, so the player just waits (paused) — it
            // starts on ON_START when the user opens the app.
            val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            when (RemoteLaunchLogic.decide(visible, Settings.canDrawOverlays(this@MainActivity))) {
                RemoteLaunch.IN_PLACE -> Unit
                RemoteLaunch.LOAD_PAUSED -> Log.i("LocalcastLink", "app in background without overlay permission: loaded paused")
                RemoteLaunch.BRING_TO_FRONT -> runCatching {
                    Log.i("LocalcastLink", "bringing the app to the front")
                    startActivity(Intent(this@MainActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }.onFailure { Log.w("LocalcastLink", "couldn't bring the app to the front: $it") }
            }
        }
    }

    private fun takeLink(intent: Intent?) {
        val link = PlayLink.parse(intent?.dataString) ?: return
        Log.i("LocalcastLink", "deep link: ${link.name} on ${link.server} (${link.host}:${link.port})")
        openPlay("deep link") {
            // The remembered source's current address wins if it moved.
            val hp = app.sources.byName(link.server)?.hp ?: HostPort(link.host, link.port)
            app.prepareFolderPlay(
                hp, link.server, QueueItem(link.videoId, link.name, link.size, link.durationMs),
                link.folderId, app.history[ResumePolicy.key(link.server, link.videoId, link.size)]?.folderName,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) takeLink(intent)
        // Phone-as-remote endpoint: up while this activity exists (resumed or not), down in onDestroy.
        app.remoteServer.start()
        lifecycleScope.launch {
            app.remoteRequests.collect { req -> openPlay("phone request") { app.prepareRemotePlay(req) } }
        }
        setContent {
            LocalcastTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    val nav = rememberNavController()
                    SideEffect { this@MainActivity.nav = nav }
                    NavHost(nav, startDestination = HomeRoute) {
                        composable<HomeRoute> {
                            HomeScreen(
                                onBrowse = { nav.navigate(it) },
                                onAdd = { nav.navigate(AddServerRoute) },
                                onSearch = { nav.navigate(SearchRoute) },
                                onPlay = { nav.navigate(it) },
                            )
                        }
                        composable<AddServerRoute> { AddServerScreen(onDone = { nav.popBackStack() }) }
                        composable<SearchRoute> { SearchScreen(onPlay = { nav.navigate(it) }) }
                        composable<BrowseRoute> { entry ->
                            BrowseScreen(
                                route = entry.toRoute(),
                                onOpenDir = { nav.navigate(it) },
                                onPlay = { nav.navigate(it) },
                                onPhoto = { nav.navigate(it) },
                                onBack = { nav.popBackStack() },
                            )
                        }
                        composable<PhotoRoute> { entry -> PhotoViewerScreen(entry.toRoute(), onExit = { nav.popBackStack() }) }
                        composable<PlayerRoute> { entry ->
                            PlayerScreen(route = entry.toRoute(), onExit = { nav.popBackStack() })
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        nav = null
        // A configuration change recreates the activity immediately; keep the endpoint (and its NSD record) up.
        if (!isChangingConfigurations) app.remoteServer.stop()
        super.onDestroy()
    }
}
