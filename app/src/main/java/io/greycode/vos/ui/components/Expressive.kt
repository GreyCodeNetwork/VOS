package io.greycode.vos.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.greycode.vos.host.Telemetry
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.Health
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Material 3 Expressive & Droidmony-inspired reusable UI building blocks for VOS:
 * - [DeviceFrame]: metallic phone bezel framing a machine's screenshot (desaturated when off).
 * - [SegmentedGroup] / [SegmentedRow]: tight 2.5dp gap grouped list rows with rounded outer corners.
 * - [IconBadge]: circular tinted icon badge.
 * - [SparklineCard]: filled area chart for live CPU / RAM / Net / Temp curves.
 * - [EmptyStateCard]: rounded 32dp empty state card.
 * - [PerfHud]: draggable, tap-to-collapse live performance pill overlay for full-screen guests.
 */

@Composable
fun IconBadge(
    icon: ImageVector,
    active: Boolean = false,
    size: Dp = 42.dp,
    bg: Color? = null,
    tint: Color? = null,
) {
    val back by animateColorAsState(
        bg ?: if (active) Nb.Accent else Nb.AccentContainer,
        tween(200),
        label = "badgeBg",
    )
    val fg by animateColorAsState(
        tint ?: if (active) Nb.OnAccent else Nb.Accent,
        tween(200),
        label = "badgeFg",
    )
    Box(
        Modifier.size(size).clip(CircleShape).background(back),
        contentAlignment = Alignment.Center,
    ) {
        NbIcon(icon, size * 0.5f, fg)
    }
}

/**
 * Hand-drawn sleek phone frame around a machine's last captured screenshot, inspired by Droidmony's
 * DeviceFrame. Transitions smoothly between vibrant color (running) and muted grayscale (off).
 */
@Composable
fun DeviceFrame(
    bitmap: ImageBitmap?,
    running: Boolean,
    width: Dp = 56.dp,
    height: Dp = 96.dp,
    modifier: Modifier = Modifier,
) {
    val saturation by animateFloatAsState(if (running) 1f else 0.12f, tween(350), label = "sat")
    val brightness by animateFloatAsState(if (running) 1f else 0.62f, tween(350), label = "bri")
    val metal = remember { listOf(Color(0xFFD5DAE3), Color(0xFF7B8290), Color(0xFFB3B9C5), Color(0xFF5D636F)) }
    val innerPad = 3.dp
    val outerCorner = 12.dp
    val innerCorner = 9.5.dp

    if (bitmap == null) {
        Box(modifier.size(width, height), contentAlignment = Alignment.Center) {
            IconBadge(NbIcons.Phone, active = running, size = width.coerceAtMost(58.dp))
        }
        return
    }

    val filter = remember(saturation, brightness) {
        val cm = ColorMatrix().apply {
            setToSaturation(saturation)
            for (y in 0..2) {
                for (x in 0..2) this[y, x] *= brightness
            }
        }
        ColorFilter.colorMatrix(cm)
    }

    Box(modifier.size(width + 2.dp, height)) {
        // Metallic chassis + side keys
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width - 2.dp.toPx()
            val h = size.height
            val keyW = 2.dp.toPx()
            // Side buttons (volume + power)
            drawRoundRect(
                color = Color(0xFF6E7583),
                topLeft = Offset(w - 0.5.dp.toPx(), h * 0.22f),
                size = Size(keyW + 0.5.dp.toPx(), h * 0.13f),
                cornerRadius = CornerRadius(keyW, keyW),
            )
            drawRoundRect(
                color = Color(0xFF6E7583),
                topLeft = Offset(w - 0.5.dp.toPx(), h * 0.39f),
                size = Size(keyW + 0.5.dp.toPx(), h * 0.075f),
                cornerRadius = CornerRadius(keyW, keyW),
            )
            // Outer rim gradient
            drawRoundRect(
                brush = Brush.linearGradient(metal, Offset.Zero, Offset(w, h)),
                topLeft = Offset.Zero,
                size = Size(w, h),
                cornerRadius = CornerRadius(outerCorner.toPx(), outerCorner.toPx()),
            )
            // Black bezel
            val rim = 1.2.dp.toPx()
            drawRoundRect(
                color = Color(0xFF0A0B0E),
                topLeft = Offset(rim, rim),
                size = Size(w - rim * 2, h - rim * 2),
                cornerRadius = CornerRadius((outerCorner - 1.dp).toPx(), (outerCorner - 1.dp).toPx()),
            )
        }
        // Screen screenshot
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            colorFilter = filter,
            modifier = Modifier
                .fillMaxSize()
                .padding(start = innerPad, end = innerPad + 2.dp, top = innerPad, bottom = innerPad)
                .clip(RoundedCornerShape(innerCorner)),
        )
        // Camera punch-hole
        Canvas(Modifier.fillMaxSize()) {
            val cx = (size.width - 2.dp.toPx()) / 2f
            val cy = innerPad.toPx() + 3.8.dp.toPx()
            drawCircle(Color(0xFF0A0B0E), 1.6.dp.toPx(), Offset(cx, cy))
            drawCircle(Color(0xFF283755), 0.65.dp.toPx(), Offset(cx, cy))
        }
    }
}

/** Returns Material 3 Expressive segmented corners for index [index] of [count]. */
fun segmentedShape(index: Int, count: Int): RoundedCornerShape {
    val big = Nb.R24
    val small = Nb.R6
    return when {
        count <= 1 -> RoundedCornerShape(big)
        index == 0 -> RoundedCornerShape(topStart = big, topEnd = big, bottomStart = small, bottomEnd = small)
        index == count - 1 -> RoundedCornerShape(topStart = small, topEnd = small, bottomStart = big, bottomEnd = big)
        else -> RoundedCornerShape(small)
    }
}

/**
 * Droidmony-style segmented list group with a primary-accent section heading, tight gap between
 * items, and optional footer note.
 */
@Composable
fun <T> SegmentedGroup(
    items: List<T>,
    title: String? = null,
    note: String? = null,
    content: @Composable (item: T, shape: RoundedCornerShape) -> Unit,
) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        if (title != null) {
            Text(
                text = title,
                style = ui(Nb.T13, 600, Nb.Accent),
                modifier = Modifier.padding(start = 10.dp, bottom = 8.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(Nb.SegGap)) {
            items.forEachIndexed { idx, item ->
                content(item, segmentedShape(idx, items.size))
            }
        }
        if (note != null) {
            Text(
                text = note,
                style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.4),
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SegmentedRow(
    shape: RoundedCornerShape,
    leading: (@Composable () -> Unit)? = null,
    title: String,
    subtitle: String? = null,
    titleColor: Color = Nb.Text,
    titleWeight: Int = 500,
    subMono: Boolean = false,
    padV: Dp = 14.dp,
    containerColor: Color = Nb.SegRowBg,
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val click = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(onClick = onClick ?: {}, onLongClick = onLongClick)
    } else Modifier
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(containerColor)
            .then(click)
            .padding(horizontal = 16.dp, vertical = padV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = ui(Nb.T15, titleWeight, titleColor), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    subtitle,
                    style = if (subMono) mono(Nb.T11_5, 400, Nb.Text3) else ui(Nb.T12_5, 400, Nb.Text3).copy(lineHeight = Nb.T12_5 * 1.35),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

@Composable
fun SegmentedPageRow(
    shape: RoundedCornerShape,
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeActive: Boolean = false,
    onClick: () -> Unit,
) = SegmentedRow(
    shape = shape,
    leading = { IconBadge(icon, active = badgeActive, size = 40.dp) },
    title = title,
    subtitle = subtitle,
    padV = 12.dp,
    onClick = onClick,
    trailing = { NbIcon(NbIcons.ChevronRight, 20.dp, Nb.Text3) },
)

@Composable
fun SegmentedInfoRow(
    shape: RoundedCornerShape,
    icon: ImageVector?,
    title: String,
    value: String,
    iconTint: Color = Nb.Text3,
    onClick: (() -> Unit)? = null,
) = SegmentedRow(
    shape = shape,
    leading = icon?.let { { NbIcon(it, 20.dp, iconTint) } },
    title = title,
    titleWeight = 400,
    padV = 14.dp,
    onClick = onClick,
    trailing = { Text(value, style = mono(Nb.T12_5, 500, Nb.Text2)) },
)

@Composable
fun SegmentedSwitchRow(
    shape: RoundedCornerShape,
    icon: ImageVector?,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onToggle: () -> Unit,
) = SegmentedRow(
    shape = shape,
    leading = icon?.let { { NbIcon(it, 20.dp, if (checked) Nb.Accent else Nb.Text3) } },
    title = title,
    subtitle = subtitle,
    onClick = onToggle,
    trailing = { NbToggle(checked) },
)

/**
 * Droidmony-inspired filled area sparkline card for real-time telemetry curves.
 */
@Composable
fun SparklineCard(
    title: String,
    valueText: String,
    values: List<Float>,
    minMax: Float,
    color: Color = Nb.Accent,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R28))
            .background(Nb.Surface)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.fillMaxWidth()) {
            Text(title, style = ui(Nb.T13, 500, Nb.Text3), modifier = Modifier.weight(1f))
            Text(valueText, style = mono(Nb.T24, 600, Nb.Text))
        }
        Canvas(Modifier.fillMaxWidth().height(72.dp)) {
            val grid = Nb.Divider
            val maxVal = maxOf(minMax, (values.maxOrNull() ?: 0f) * 1.15f).coerceAtLeast(1f)
            for (k in 0..2) {
                val y = size.height * k / 2f
                drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
            }
            if (values.size > 1) {
                val slots = 59
                val line = Path()
                val startSlot = (slots - (values.size - 1)).coerceAtLeast(0)
                values.forEachIndexed { idx, v ->
                    val x = size.width * (startSlot + idx) / slots.toFloat()
                    val y = size.height * (1f - (v / maxVal).coerceIn(0f, 1f))
                    if (idx == 0) line.moveTo(x, y) else line.lineTo(x, y)
                }
                val area = Path().apply {
                    addPath(line)
                    val endX = size.width * (startSlot + values.lastIndex) / slots.toFloat()
                    val beginX = size.width * startSlot / slots.toFloat()
                    lineTo(endX, size.height)
                    lineTo(beginX, size.height)
                    close()
                }
                drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.28f), color.copy(alpha = 0.02f))))
                drawPath(line, color, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** Rounded 32dp empty state card modeled after Droidmony's `Nothing`. */
@Composable
fun EmptyStateCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R36))
            .background(Nb.Surface)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            IconBadge(icon, active = false, size = 58.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = ui(Nb.T16, 600))
                Text(subtitle, style = ui(Nb.T13, 400, Nb.Text3).copy(lineHeight = Nb.T13 * 1.4))
            }
        }
        if (actionLabel != null && onAction != null) {
            PrimaryButton(actionLabel, icon = NbIcons.Add, onClick = onAction)
        }
    }
}

/**
 * Draggable, tap-to-collapse live performance HUD pill shown over full-screen guests when enabled
 * (inspired by Droidmony's `Overlay.kt`).
 */
@Composable
fun PerfHud(
    health: Health?,
    cpuHistory: List<Float>,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(true) }
    var offX by remember { mutableFloatStateOf(16f) }
    var offY by remember { mutableFloatStateOf(120f) }

    val cpu = health?.cpuPct?.takeIf { it >= 0f }?.toInt()
    val fps = health?.fps?.takeIf { it > 0 }
    val headline = when {
        fps != null -> "$fps FPS"
        cpu != null -> "$cpu% CPU"
        else -> "LIVE"
    }

    Column(
        modifier = modifier
            .offset { IntOffset(offX.roundToInt(), offY.roundToInt()) }
            .pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    offX = (offX + drag.x).coerceAtLeast(0f)
                    offY = (offY + drag.y).coerceAtLeast(0f)
                }
            }
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xCC111318))
            .clickable { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusDot(Nb.Accent, size = 6.dp)
            Text(headline, style = mono(Nb.T12, 600, Nb.Text))
        }
        if (expanded) {
            if (cpuHistory.size > 1) {
                Canvas(Modifier.width(120.dp).height(18.dp)) {
                    val p = Path()
                    val maxV = maxOf(50f, cpuHistory.maxOrNull() ?: 0f)
                    cpuHistory.forEachIndexed { i, v ->
                        val x = size.width * i / (cpuHistory.size - 1).coerceAtLeast(1)
                        val y = size.height * (1f - (v / maxV).coerceIn(0f, 1f))
                        if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                    }
                    drawPath(p, Nb.Accent, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
            val ram = health?.let { String.format(Locale.US, "%.1f GB", it.ramBytes / 1e9) } ?: "—"
            Text("CPU ${cpu?.let { "$it%" } ?: "—"} · $ram", style = mono(Nb.T10_5, 400, Nb.Text2))
            val temp = health?.let { if (it.socTempC > 0) "SoC ${it.socTempC}°C" else "${it.tempC}°C" } ?: "—"
            val pwr = when {
                health == null -> "—"
                health.watts < 0f -> "Plugged"
                health.watts > 0f -> String.format(Locale.US, "%.1f W", health.watts)
                else -> "—"
            }
            Text("$temp · $pwr", style = mono(Nb.T10_5, 400, Nb.Text2))
            val down = Telemetry.formatRate(health?.downBps ?: 0L)
            val up = Telemetry.formatRate(health?.upBps ?: 0L)
            Text("↓$down ↑$up", style = mono(Nb.T10_5, 400, Nb.Text3))
        }
    }
}

/**
 * Droidmony-inspired draggable quick-menu button (`Knob.kt`) for phones where three-finger swipe
 * triggers the phone's screenshot gesture. Stays translucent at rest, remembers its dragged position,
 * and opens a compact menu with Minimize, Back, Home, Recents, HUD toggle, and Power off.
 */
@Composable
fun FloatingMenuKnob(
    hudEnabled: Boolean,
    onMinimize: () -> Unit,
    onBack: () -> Unit,
    onHome: () -> Unit,
    onRecents: () -> Unit,
    onToggleHud: () -> Unit,
    onPowerOff: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    var offX by remember { mutableFloatStateOf(0f) }
    var offY by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .offset { IntOffset(offX.roundToInt(), offY.roundToInt()) }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, drag ->
                    change.consume()
                    offX += drag.x
                    offY += drag.y
                }
            },
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (open) {
            Column(
                Modifier
                    .width(178.dp)
                    .clip(RoundedCornerShape(Nb.R20))
                    .background(Color(0xEB161A22))
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                KnobMenuItem(NbIcons.Back, "Minimize VM", Nb.Accent) { open = false; onMinimize() }
                KnobMenuItem(NbIcons.NavBack, "Back") { open = false; onBack() }
                KnobMenuItem(NbIcons.Home, "Home") { open = false; onHome() }
                KnobMenuItem(NbIcons.NavRecents, "Recents") { open = false; onRecents() }
                KnobMenuItem(NbIcons.Speed, if (hudEnabled) "Hide HUD" else "Show HUD") { open = false; onToggleHud() }
                KnobMenuItem(NbIcons.Power, "Power off", Nb.Red) { open = false; onPowerOff() }
            }
        }
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(if (open || dragging) Nb.Accent else Nb.Accent.copy(alpha = 0.72f))
                .clickable { open = !open },
            contentAlignment = Alignment.Center,
        ) {
            NbIcon(if (open) NbIcons.Close else NbIcons.Widgets, 22.dp, Nb.OnAccent)
        }
    }
}

@Composable
private fun KnobMenuItem(
    icon: ImageVector,
    label: String,
    tint: Color = Nb.Text,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R12))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        NbIcon(icon, 18.dp, tint)
        Text(label, style = ui(Nb.T13, 500, tint))
    }
}
