package io.greycode.vos.overlay

import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/** How far the pin moves per second with the stick pushed all the way. */
enum class WalkSpeed(val label: String, val metersPerSecond: Double) {
    Walk("Walk", 1.4),
    Run("Run", 3.3),
    Bike("Bike", 5.5),
    Drive("Drive", 14.0),
    ;

    fun next(): WalkSpeed = entries[(ordinal + 1) % entries.size]
}

/** Turns stick positions into map movement (north is up). */
object WalkMath {
    private const val METERS_PER_DEGREE = 111_320.0
    private const val DEAD_ZONE = 0.15f

    /** Moves a coordinate by meters; crossing the 180° line comes out on the other side. */
    fun move(lat: Double, lng: Double, northMeters: Double, eastMeters: Double): Pair<Double, Double> {
        val newLat = (lat + northMeters / METERS_PER_DEGREE).coerceIn(-85.0, 85.0)
        val lngScale = cos(Math.toRadians(lat)).coerceAtLeast(0.05)
        val rawLng = lng + eastMeters / (METERS_PER_DEGREE * lngScale)
        return newLat to ((rawLng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    }

    /** Finger offset from the center to a stick position: length 0..1, zero near the center. */
    fun stick(dx: Float, dy: Float, radius: Float): Offset {
        val distance = hypot(dx, dy)
        if (radius <= 0f || distance < radius * DEAD_ZONE) return Offset.Zero
        val scale = min(1f, distance / radius) / distance
        return Offset(dx * scale, dy * scale)
    }

    /** Where the pin is after [seconds] with the stick held at [stick] (screen axes: y points down). */
    fun step(lat: Double, lng: Double, stick: Offset, speed: WalkSpeed, seconds: Double): Pair<Double, Double> {
        val meters = speed.metersPerSecond * seconds
        return move(lat, lng, northMeters = -stick.y * meters, eastMeters = stick.x * meters)
    }
}

/**
 * The map joystick: hold the stick to walk the pin. The bar on top moves the window.
 * [onStick] gets the stick position while it is held and null when it is let go.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun JoystickPad(
    speed: WalkSpeed,
    note: String?,
    onSpeed: () -> Unit,
    onClose: () -> Unit,
    onMoveStart: () -> Unit,
    onMove: (dx: Float, dy: Float) -> Unit,
    onMoveEnd: () -> Unit,
    onStick: (Offset?) -> Unit,
) {
    val stickChanged by rememberUpdatedState(onStick)
    var thumb by remember { mutableStateOf(Offset.Zero) }
    val dragStart = remember { FloatArray(2) }

    Column(
        Modifier
            .width(148.dp)
            .clip(RoundedCornerShape(Nb.R24))
            .background(Color(0xD9151922))
            .border(1.dp, Nb.Surface3, RoundedCornerShape(Nb.R24))
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                speed.label,
                style = ui(Nb.T12, 600, Nb.Accent),
                modifier = Modifier.clip(RoundedCornerShape(Nb.RPill)).background(Nb.Surface2)
                    .clickable(onClick = onSpeed).padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Box(
                Modifier.weight(1f).height(32.dp)
                    .semantics { contentDescription = "Move joystick" }
                    .pointerInteropFilter { ev ->
                        // Raw screen positions: the window itself moves under the finger.
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                dragStart[0] = ev.rawX
                                dragStart[1] = ev.rawY
                                onMoveStart()
                            }
                            MotionEvent.ACTION_MOVE -> onMove(ev.rawX - dragStart[0], ev.rawY - dragStart[1])
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onMoveEnd()
                        }
                        true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(width = 26.dp, height = 4.dp).clip(CircleShape).background(Nb.Text4))
            }
            Box(
                Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onClose)
                    .semantics { contentDescription = "Turn off joystick" },
                contentAlignment = Alignment.Center,
            ) { NbIcon(NbIcons.Close, 18.dp, Nb.Text2) }
        }

        Box(
            Modifier
                .size(128.dp)
                .semantics { contentDescription = "Joystick" }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val radius = size.width * STICK_TRAVEL
                        fun follow(p: Offset) {
                            thumb = WalkMath.stick(p.x - size.width / 2f, p.y - size.height / 2f, radius)
                            stickChanged(thumb)
                        }
                        try {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            follow(down.position)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                change.consume()
                                follow(change.position)
                            }
                        } finally {
                            thumb = Offset.Zero
                            stickChanged(null)
                        }
                    }
                },
            contentAlignment = Alignment.TopCenter,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Nb.Surface2)
                drawCircle(Nb.Accent, radius = size.width * 0.19f, center = center + thumb * (size.width * STICK_TRAVEL))
            }
            Text("N", style = mono(Nb.T10_5, 500, Nb.Text3), modifier = Modifier.padding(top = 4.dp))
        }

        if (note != null) {
            Text(note, style = ui(Nb.T11, 400, Nb.Text2).copy(textAlign = TextAlign.Center), modifier = Modifier.fillMaxWidth())
        }
    }
}

private const val STICK_TRAVEL = 0.3f
