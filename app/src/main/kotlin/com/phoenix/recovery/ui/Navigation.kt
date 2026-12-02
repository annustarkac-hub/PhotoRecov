package com.phoenix.recovery.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.phoenix.recovery.AppGraph
import com.phoenix.recovery.PhoenixApp
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.ui.screens.AboutScreen
import com.phoenix.recovery.ui.screens.BackupScreen
import com.phoenix.recovery.ui.screens.DashboardScreen
import com.phoenix.recovery.ui.screens.GalleryScreen
import com.phoenix.recovery.ui.screens.HistoryScreen
import com.phoenix.recovery.ui.screens.PreviewScreen
import com.phoenix.recovery.ui.screens.ProgressScreen
import com.phoenix.recovery.ui.screens.ReportScreen
import com.phoenix.recovery.ui.screens.ScanLaunchScreen
import com.phoenix.recovery.ui.screens.SdCardScreen

object Routes {
    const val DASHBOARD = "dashboard"
    const val LAUNCH = "launch/{type}"
    const val SDCARD = "sdcard"
    const val BACKUP = "backup"
    const val PROGRESS = "progress/{id}"
    const val GALLERY = "gallery/{id}"   // id = -1: all sessions
    const val PREVIEW = "preview/{id}"
    const val HISTORY = "history"
    const val REPORT = "report/{id}"
    const val ABOUT = "about"
    fun launch(t: ScanType) = "launch/${t.name}"
    fun progress(id: Long) = "progress/$id"
    fun gallery(id: Long) = "gallery/$id"
    fun preview(id: Long) = "preview/$id"
    fun report(id: Long) = "report/$id"
}

@Composable
fun appGraph(): AppGraph = (LocalContext.current.applicationContext as PhoenixApp).graph

@Composable
fun PhoenixNavHost() {
    val nav = rememberNavController()
    val back: () -> Unit = { nav.popBackStack() }
    val idArg = listOf(navArgument("id") { type = NavType.LongType })
    NavHost(nav, startDestination = Routes.DASHBOARD, modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
        composable(Routes.DASHBOARD) {
            DashboardScreen(
                onLaunch = { t ->
                    when (t) {
                        ScanType.IMAGE -> nav.navigate(Routes.SDCARD)
                        ScanType.BACKUP -> nav.navigate(Routes.BACKUP)
                        else -> nav.navigate(Routes.launch(t))
                    }
                },
                onGallery = { nav.navigate(Routes.gallery(-1)) },
                onHistory = { nav.navigate(Routes.HISTORY) },
                onAbout = { nav.navigate(Routes.ABOUT) },
                onSession = { nav.navigate(Routes.progress(it)) },
            )
        }
        composable(Routes.LAUNCH, listOf(navArgument("type") { type = NavType.StringType })) { e ->
            val t = ScanType.valueOf(e.arguments!!.getString("type")!!)
            ScanLaunchScreen(t, onBack = back, onStarted = { id -> nav.navigate(Routes.progress(id)) { popUpTo(Routes.DASHBOARD) } })
        }
        composable(Routes.SDCARD) { SdCardScreen(onBack = back, onStarted = { nav.navigate(Routes.progress(it)) { popUpTo(Routes.DASHBOARD) } }) }
        composable(Routes.BACKUP) { BackupScreen(onBack = back, onStarted = { nav.navigate(Routes.progress(it)) { popUpTo(Routes.DASHBOARD) } }) }
        composable(Routes.PROGRESS, idArg) { e ->
            val id = e.arguments!!.getLong("id")
            ProgressScreen(id, onBack = back, onResults = { nav.navigate(Routes.gallery(id)) }, onReport = { nav.navigate(Routes.report(id)) })
        }
        composable(Routes.GALLERY, idArg) { e ->
            GalleryScreen(e.arguments!!.getLong("id"), onBack = back, onOpen = { nav.navigate(Routes.preview(it)) })
        }
        composable(Routes.PREVIEW, idArg) { e -> PreviewScreen(e.arguments!!.getLong("id"), onBack = back) }
        composable(Routes.HISTORY) {
            HistoryScreen(onBack = back, onOpen = { nav.navigate(Routes.progress(it)) }, onReport = { nav.navigate(Routes.report(it)) })
        }
        composable(Routes.REPORT, idArg) { e -> ReportScreen(e.arguments!!.getLong("id"), onBack = back, onResults = { nav.navigate(Routes.gallery(it)) }) }
        composable(Routes.ABOUT) { AboutScreen(onBack = back) }
    }
}
