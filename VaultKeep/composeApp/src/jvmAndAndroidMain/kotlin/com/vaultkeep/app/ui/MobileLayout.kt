package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.theme.VaultDesignTokens

private val LocalMobile = staticCompositionLocalOf { false }

internal val mobileLayout: Boolean
    @Composable get() = LocalMobile.current

/** Limit compact spacing to phone tabs. The top bar and modal editors keep their own sizing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TabLayout(mobile: Boolean, content: @Composable () -> Unit) {
    if (mobile) {
        CompositionLocalProvider(
            LocalMobile provides true,
            LocalMinimumInteractiveComponentSize provides 36.dp,
            content = content
        )
    } else content()
}

/**
 * VaultKeep 3.0 统一紧凑圆角输入框：
 * 取代默认 56dp 高的 OutlinedTextField，视觉精致且与相邻按钮（38~40dp）严格等高对齐。
 */
@Composable
internal fun CompactInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    singleLine: Boolean = true,
    minHeight: Dp = if (mobileLayout) 38.dp else 40.dp,
    enabled: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val shape = VaultDesignTokens.InputShape
    var focused by remember { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = if (focused) colors.primary else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            visualTransformation = visualTransformation,
            cursorBrush = SolidColor(colors.primary),
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.5.sp,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant
            ),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label ?: placeholder }
                .background(
                    if (enabled) colors.surface else VaultDesignTokens.softWellColor(),
                    shape
                )
                .border(
                    width = if (focused) 1.5.dp else 1.dp,
                    color = if (focused) colors.primary else VaultDesignTokens.cardBorderColor(),
                    shape = shape
                ),
            decorationBox = { innerTextField ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = minHeight)
                        .padding(
                            start = if (leadingIcon != null) 8.dp else 11.dp,
                            end = if (trailingIcon != null) 4.dp else 11.dp,
                            top = if (singleLine) 0.dp else 7.dp,
                            bottom = if (singleLine) 0.dp else 7.dp
                        ),
                    verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top
                ) {
                    if (leadingIcon != null) {
                        Box(Modifier.padding(end = 6.dp), contentAlignment = Alignment.Center) {
                            leadingIcon()
                        }
                    }
                    Box(
                        modifier = Modifier.weight(1f).padding(vertical = if (singleLine) 4.dp else 0.dp),
                        contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
                    ) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.bodyMedium,
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                                maxLines = if (singleLine) 1 else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        innerTextField()
                    }
                    if (trailingIcon != null) {
                        Box(Modifier.padding(start = 4.dp), contentAlignment = Alignment.Center) {
                            trailingIcon()
                        }
                    }
                }
            }
        )
    }
}

@Composable
internal fun MobileSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    CompactInputField(
        value = value,
        onValueChange = onValueChange,
        placeholder = hint,
        minHeight = if (mobileLayout) 38.dp else 40.dp,
        modifier = modifier,
        leadingIcon = {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(17.dp), tint = colors.onSurfaceVariant)
        },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onValueChange("") }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "清除搜索", modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
        } else null
    )
}

/**
 * VaultKeep 3.0 单行均分分段条：将 2~5 个短选项紧凑地收敛在同一行内，彻底杜绝孤行折行。
 */
@Composable
internal fun <T> CompactSegmentBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = VaultDesignTokens.softWellColor(),
        shape = VaultDesignTokens.InputShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            options.forEach { (value, label) ->
                val active = value == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 30.dp)
                        .clip(VaultDesignTokens.CompactChipShape)
                        .background(if (active) colors.primaryContainer else Color.Transparent)
                        .then(
                            if (active) Modifier.border(1.dp, colors.primary.copy(alpha = 0.35f), VaultDesignTokens.CompactChipShape)
                            else Modifier
                        )
                        .clickable { onSelect(value) }
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * VaultKeep 3.0 紧凑型单选胶囊（用于定时同步与自定义输入框同排、分类筛选条等场景）。
 */
@Composable
internal fun CompactPillToggle(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = VaultDesignTokens.CompactChipShape,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(
            1.dp,
            if (selected) colors.primary.copy(alpha = 0.45f) else VaultDesignTokens.cardBorderColor()
        ),
        modifier = modifier.heightIn(min = 32.dp)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * VaultKeep 3.0 桌面端单行 / 窄屏自动换行容器：
 * 当容器宽度 >= breakWidth 时，左侧信息与右侧操作按钮水平居中并排在同一行；
 * 窗口变窄或手机端放不下时，自动优雅换行到第二行右对齐。
 */
@Composable
internal fun AdaptiveSingleRow(
    breakWidth: Dp = 540.dp,
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 12.dp,
    verticalSpacing: Dp = 6.dp,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        if (maxWidth >= breakWidth) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(horizontalSpacing)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    leading()
                }
                Box(contentAlignment = Alignment.CenterEnd) {
                    trailing()
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(verticalSpacing)
            ) {
                leading()
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    trailing()
                }
            }
        }
    }
}

@Composable
internal fun PageAction(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    shape: Shape = VaultDesignTokens.InputShape,
    contentPadding: PaddingValues? = null,
    content: @Composable RowScope.() -> Unit
) {
    val mobile = mobileLayout
    val padding = contentPadding ?: if (mobile) {
        PaddingValues(horizontal = 11.dp, vertical = 6.dp)
    } else {
        PaddingValues(horizontal = 14.dp, vertical = 7.dp)
    }
    val size = modifier.heightIn(min = if (mobile) 36.dp else 38.dp)
    val label: @Composable RowScope.() -> Unit = {
        val scope = this
        ProvideTextStyle(
            MaterialTheme.typography.labelLarge.copy(
                fontSize = if (mobile) 12.5.sp else 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        ) {
            scope.content()
        }
    }
    if (primary) {
        Button(onClick, size, enabled = enabled, shape = shape, contentPadding = padding, content = label)
    } else {
        OutlinedButton(
            onClick,
            size,
            enabled = enabled,
            shape = shape,
            border = VaultDesignTokens.cardBorderStroke(),
            contentPadding = padding,
            content = label
        )
    }
}
