package com.vaultkeep.app

import android.view.Window
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.vaultColorScheme

@Composable
internal fun AndroidWindowFrame(
    window: Window,
    preference: ThemePreference,
    unlockScreen: Boolean,
    content: @Composable () -> Unit
) {
    val colors = vaultColorScheme(preference)
    // The unlock screen starts with a translucent gradient over the scaffold.
    val top = if (unlockScreen) colors.primaryContainer.copy(alpha = 0.55f).compositeOver(colors.background)
        else colors.surface
    val bottom = if (unlockScreen) colors.background else colors.surface
    SideEffect {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = top.luminance() > 0.5f
        bars.isAppearanceLightNavigationBars = bottom.luminance() > 0.5f
    }

    // Paint behind the system bars. Consume the safe area once, including camera
    // cutouts and the IME, so TopAppBar and Scaffold don't add a second inset.
    Box(
        Modifier.fillMaxSize()
            .background(top)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .background(bottom)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
    ) {
        content()
    }
}
