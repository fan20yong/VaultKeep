package com.vaultkeep.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.vaultkeep.app.DesktopWindowBounds
import com.vaultkeep.app.theme.VaultDesignTokens
import org.jetbrains.compose.resources.painterResource
import vaultkeep.composeapp.generated.resources.Res
import vaultkeep.composeapp.generated.resources.vault_alice
import java.awt.event.MouseEvent

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FrameWindowScope.DesktopTitleBar(info: VaultWindowHeader?, state: WindowState, close: () -> Unit) {
    fun toggle() {
        state.placement = if (state.placement == WindowPlacement.Maximized) {
            WindowPlacement.Floating
        } else {
            // Undecorated AWT frames otherwise cover the Windows taskbar.
            window.maximizedBounds = DesktopWindowBounds.workArea(window.graphicsConfiguration)
            WindowPlacement.Maximized
        }
    }
    TitleRow(info, state.placement == WindowPlacement.Maximized, { state.isMinimized = true }, ::toggle, close) {
        // Behind the controls, so their clicks never start a drag or toggle the window.
        WindowDraggableArea(Modifier.matchParentSize().pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val mouse = event.awtEventOrNull
                    if (event.type == PointerEventType.Press && mouse?.button == MouseEvent.BUTTON1 &&
                        mouse.clickCount == 2) toggle()
                }
            }
        }) {}
    }
}

@Composable
internal fun TitleRow(
    info: VaultWindowHeader?,
    maximized: Boolean,
    minimize: () -> Unit,
    toggle: () -> Unit,
    close: () -> Unit,
    dragArea: @Composable BoxScope.() -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val background = if (info == null) Color.Transparent else colors.surface
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (info == null) 36.dp else 50.dp).background(background)) {
        val compact = maxWidth < 700.dp
        dragArea()
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (info == null) {
                Spacer(Modifier.weight(1f))
            } else {
                Spacer(Modifier.width(if (compact) 10.dp else 16.dp))
                Image(painterResource(Res.drawable.vault_alice), null,
                    Modifier.size(if (compact) 26.dp else 30.dp).clip(RoundedCornerShape(9.dp)))
                Spacer(Modifier.width(10.dp))
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(info.title, Modifier.weight(1f, fill = false), color = colors.onSurface,
                        fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(10.dp))
                    Row(
                        Modifier.clip(RoundedCornerShape(12.dp)).background(colors.primaryContainer)
                            .clickable(role = Role.Button, onClickLabel = "同步诊断", onClick = info.onStatus)
                            .padding(horizontal = 9.dp).height(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(6.dp).background(info.statusColor, RoundedCornerShape(50)))
                        if (this@BoxWithConstraints.maxWidth >= 800.dp && info.profile != info.title) {
                            Text(info.profile, Modifier.padding(start = 5.dp).widthIn(max = 150.dp),
                                color = colors.onPrimaryContainer, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text(" ·", color = colors.onPrimaryContainer, fontSize = 12.sp)
                        }
                        Text(info.status, Modifier.padding(start = 5.dp), color = colors.onPrimaryContainer,
                            fontSize = 12.sp, maxLines = 1)
                    }
                }
                Spacer(Modifier.width(12.dp))
                if (info.conflicts > 0) {
                    HeaderAction("冲突 ${info.conflicts}", compact, info.onConflicts, colors.error) {
                        Icon(Icons.Default.Warning, null, Modifier.size(17.dp), colors.error)
                    }
                }
                HeaderAction("多库 (${info.vaultCount})", compact, info.onVaults, colors.onSurface) {
                    Icon(Icons.Default.FolderCopy, null, Modifier.size(17.dp), colors.primary)
                }
                HeaderAction("锁定密码库", true, info.onLock, colors.onSurface) {
                    Icon(Icons.Default.Lock, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                }
                Box(Modifier.padding(horizontal = 5.dp).size(1.dp, 18.dp).background(VaultDesignTokens.cardBorderColor()))
            }
            CaptionButton("最小化", compact, minimize) { color ->
                drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
            }
            CaptionButton(if (maximized) "还原" else "最大化", compact, toggle) { color ->
                val stroke = 1.dp.toPx()
                val inset = stroke / 2
                val step = if (maximized) 2.dp.toPx() else 0f
                val side = size.width - stroke - step
                drawRect(color, Offset(inset, inset + step), Size(side, side), style = Stroke(stroke))
                if (maximized) {
                    val end = size.width - inset
                    drawLine(color, Offset(step + inset, step + inset), Offset(step + inset, inset), stroke)
                    drawLine(color, Offset(step, inset), Offset(size.width, inset), stroke)
                    drawLine(color, Offset(end, inset), Offset(end, end - step), stroke)
                    drawLine(color, Offset(end, end - step), Offset(end - step, end - step), stroke)
                }
            }
            CaptionButton("关闭", compact, close, danger = true) { color ->
                drawLine(color, Offset.Zero, Offset(size.width, size.height), 1.dp.toPx())
                drawLine(color, Offset(0f, size.height), Offset(size.width, 0f), 1.dp.toPx())
            }
        }
        if (info != null) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(1.dp).background(VaultDesignTokens.cardBorderColor()))
        }
    }
}

@Composable
private fun HeaderAction(label: String, iconOnly: Boolean, action: () -> Unit, color: Color, icon: @Composable () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(8.dp)).semantics { if (iconOnly) contentDescription = label }
        .clickable(role = Role.Button, onClickLabel = label, onClick = action)
        .height(34.dp).padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        icon()
        if (!iconOnly) Text(label, Modifier.padding(start = 5.dp), color, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun CaptionButton(
    label: String,
    compact: Boolean,
    action: () -> Unit,
    danger: Boolean = false,
    draw: androidx.compose.ui.graphics.drawscope.DrawScope.(Color) -> Unit
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val foreground = MaterialTheme.colorScheme.onSurface
    val fill = when {
        !hovered -> Color.Transparent
        danger -> Color(0xFFC42B1C)
        else -> foreground.copy(alpha = 0.08f)
    }
    Box(Modifier.width(if (compact) 38.dp else 46.dp).fillMaxHeight().background(fill).semantics { contentDescription = label }
        .clickable(source, indication = null, role = Role.Button, onClickLabel = label, onClick = action),
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(11.dp)) { draw(if (danger && hovered) Color.White else foreground) }
    }
}
