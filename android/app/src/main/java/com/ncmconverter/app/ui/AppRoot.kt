package com.ncmconverter.app.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ncmconverter.app.AppScreen
import com.ncmconverter.app.AppViewModel
import com.ncmconverter.app.OutputTarget

/**
 * Root composable: theme + system-bar appearance, screen switching, sheet/toast overlays and
 * system back handling. Content draws edge-to-edge; each screen applies its own status-bar inset
 * and the footer/sheets apply the navigation-bar inset.
 */
@Composable
fun AppRoot(
    vm: AppViewModel,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onPickOutputTree: (OutputTarget, String?) -> Unit,
    onPickLyricsTree: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val colors = if (state.dark) DarkColors else LightColors
    val view = LocalView.current
    val context = LocalContext.current

    SideEffect {
        val window = (context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !state.dark
        controller.isAppearanceLightNavigationBars = !state.dark
    }

    BackHandler(
        enabled = state.sheet != null || state.screen != AppScreen.HOME || state.managing ||
            state.job != null || state.lyrics.running || state.importing,
    ) {
        vm.handleBack()
    }

    // The ViewModel asks for the lyrics destination picker by bumping this tick.
    LaunchedEffect(state.lyricsPickRequest) {
        if (state.lyricsPickRequest > 0) onPickLyricsTree()
    }

    CompositionLocalProvider(LocalAppColors provides colors) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.bg)
                .imePadding(),
        ) {
            when (state.screen) {
                AppScreen.HOME -> HomeScreen(state = state, vm = vm, onPickFiles = onPickFiles, onPickFolder = onPickFolder)
                AppScreen.SETTINGS -> SettingsScreen(state = state, vm = vm)
                AppScreen.HISTORY -> HistoryScreen(state = state, vm = vm)
            }
            SheetHost(state = state, vm = vm, onPickOutputTree = onPickOutputTree, onPickLyricsTree = onPickLyricsTree)
            ToastHost(toast = state.toast, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}
