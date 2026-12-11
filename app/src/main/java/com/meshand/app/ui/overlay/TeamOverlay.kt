package com.meshand.app.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.meshand.app.R
import com.meshand.app.domain.Geo
import com.meshand.app.domain.TrailOrder
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.TrailPoint
import com.meshand.app.ui.common.ColorDot
import com.meshand.app.ui.theme.MeshAndTheme
import com.meshand.app.ui.theme.warning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val TAG = "MeshAnd"

/**
 * The floating team list: a small window drawn over every app (Android's "Display over other
 * apps"), listing teammates in trail order (see [TrailOrder]): riders ahead, a bar for you, then
 * riders behind. Drag the header to move it; tap the header to fold it.
 *
 * Shown while [wanted] is true and Android allows the overlay ([refresh] re-checks, e.g. after the
 * user returns from the permission screen). Lives in [com.meshand.app.AppGraph]; the foreground
 * service keeps the process alive while a radio is connected.
 */
class TeamOverlay(
    private val context: Context,
    private val nodes: StateFlow<List<MeshNode>>,
    private val trails: StateFlow<Map<Long, List<TrailPoint>>>,
    /** Seconds without any packet before a rider gets the out-of-coverage icon. */
    private val outOfCoverageSeconds: StateFlow<Int>,
    /** Speeds at or below this many km/h are shown in red. */
    private val stoppedAtKmh: StateFlow<Int>,
    wanted: Flow<Boolean>,
    scope: CoroutineScope,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val _canDraw = MutableStateFlow(Settings.canDrawOverlays(context))

    /** Whether Android lets MeshAnd draw over other apps. */
    val canDraw: StateFlow<Boolean> = _canDraw.asStateFlow()

    private var view: ComposeView? = null
    private var owner: OverlayOwner? = null
    private var collapsed by mutableStateOf(false)

    // Window position (px from the top-left), kept while the app runs.
    private val density = context.resources.displayMetrics.density
    private var posX = (12 * density).toInt()
    private var posY = (160 * density).toInt()

    // Header drag state.
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var downPosX = 0
    private var downPosY = 0
    private var dragging = false

    init {
        scope.launch {
            combine(wanted, _canDraw) { want, allowed -> want && allowed }
                .distinctUntilChanged()
                .collect { if (it) show() else hide() }
        }
    }

    /** Re-reads the overlay permission (Android has no callback for it). */
    fun refresh() {
        _canDraw.value = Settings.canDrawOverlays(context)
    }

    private fun show() {
        if (view != null) return
        val lifecycleOwner = OverlayOwner().also { it.start() }
        val compose = ComposeView(context).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setContent {
                MeshAndTheme {
                    val all by nodes.collectAsState()
                    val paths by trails.collectAsState()
                    // Re-evaluated every 30 s too, so speeds of riders gone quiet disappear.
                    val tick by produceState(0L) {
                        while (true) {
                            delay(30_000)
                            value++
                        }
                    }
                    val order = remember(all, paths, tick) { TrailOrder.order(all, paths, Instant.now()) }
                    // A finer clock for the out-of-coverage icon, whose threshold can be 30 s.
                    val now by produceState(Instant.now()) {
                        while (true) {
                            delay(5_000)
                            value = Instant.now()
                        }
                    }
                    val coverageSeconds by outOfCoverageSeconds.collectAsState()
                    val stoppedAt by stoppedAtKmh.collectAsState()
                    val coverage = Coverage(now, Duration.ofSeconds(coverageSeconds.toLong()), stoppedAt)
                    OverlayCard(order, coverage, collapsed, ::onHeaderTouch)
                }
            }
        }
        try {
            windowManager.addView(compose, layoutParams())
            view = compose
            owner = lifecycleOwner
            Log.i(TAG, "Floating team list shown")
        } catch (e: Exception) {
            // Permission revoked between the check and now, or the window type was refused.
            Log.w(TAG, "Could not show the floating team list", e)
            lifecycleOwner.stop()
            refresh()
        }
    }

    private fun hide() {
        val current = view ?: return
        try {
            windowManager.removeView(current)
        } catch (e: Exception) {
            Log.w(TAG, "Removing the floating team list failed", e)
        }
        owner?.stop()
        view = null
        owner = null
        Log.i(TAG, "Floating team list hidden")
    }

    private fun layoutParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        },
        // Never takes the keyboard, and touches outside the card go to the app below.
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = posX
        y = posY
    }

    /** Drag moves the window (screen coordinates, so it doesn't fight its own movement); a tap folds it. */
    private fun onHeaderTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downPosX = posX
                downPosY = posY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && hypot(dx, dy) > touchSlop) dragging = true
                if (dragging) {
                    posX = (downPosX + dx).toInt().coerceAtLeast(0)
                    posY = (downPosY + dy).toInt().coerceAtLeast(0)
                    view?.let { v ->
                        try {
                            windowManager.updateViewLayout(v, layoutParams())
                        } catch (e: IllegalArgumentException) {
                            Log.w(TAG, "Moving the floating team list failed", e)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> if (!dragging) collapsed = !collapsed
        }
        return true
    }
}

/**
 * Per-row warning settings: the current time, how long a rider may stay silent before counting as
 * out of coverage, and the speed (km/h) at or below which they count as stopped.
 */
private data class Coverage(val now: Instant, val threshold: Duration, val stoppedAtKmh: Int)

/** A Compose window outside any activity needs its own lifecycle and saved-state owners. */
private class OverlayOwner : SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = savedState.savedStateRegistry

    fun start() {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun stop() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

@SuppressLint("ClickableViewAccessibility")
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun OverlayCard(
    order: TrailOrder.Result,
    coverage: Coverage,
    collapsed: Boolean,
    onHeaderTouch: (MotionEvent) -> Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surface.copy(alpha = 0.92f),
        // Must be explicit: the see-through background isn't an exact theme colour, so Material
        // can't pick the matching text colour and falls back to black (unreadable in dark mode).
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 4.dp,
    ) {
        Column(Modifier.width(if (collapsed) 120.dp else 240.dp).padding(8.dp)) {
            Row(
                Modifier.fillMaxWidth().pointerInteropFilter(onTouchEvent = onHeaderTouch),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(painterResource(R.drawable.ic_group), contentDescription = null, Modifier.size(18.dp), tint = colors.primary)
                Text("Team", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(if (collapsed) "▸" else "▾", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            }
            if (!collapsed) {
                Column(
                    Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (order.isEmpty) {
                        Text("No teammates heard yet", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    } else {
                        val heading = order.headingDegrees
                        order.ahead.forEach { RiderRow(it, heading, coverage) }
                        YouBar(directionKnown = heading != null)
                        order.behind.forEach { RiderRow(it, heading, coverage) }
                        if (order.unplaced.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(vertical = 2.dp), color = colors.outlineVariant)
                            Text("Not placed", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                            order.unplaced.forEach { RiderRow(it, heading, coverage) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A small arrow towards a teammate: up is your direction of travel (north when unknown).
 * Blank space when their direction is unknown, so names stay aligned.
 */
@Composable
private fun DirectionArrow(degrees: Double?) {
    val color = MaterialTheme.colorScheme.onSurface
    val description = degrees?.let { "Direction ${it.roundToInt()} degrees" }
    Canvas(
        Modifier
            .size(14.dp)
            .rotate(degrees?.toFloat() ?: 0f)
            .semantics { if (description != null) contentDescription = description },
    ) {
        if (degrees == null) return@Canvas
        val w = size.width
        val h = size.height
        // Navigation-style arrowhead with a notched tail, pointing up before rotation.
        val arrow = Path().apply {
            moveTo(w / 2, 0f)
            lineTo(w * 0.9f, h)
            lineTo(w / 2, h * 0.72f)
            lineTo(w * 0.1f, h)
            close()
        }
        drawPath(arrow, color)
    }
}

/** Small km/h text; a stopped (or nearly stopped) rider gets a red pill so they stand out. */
@Composable
private fun SpeedText(speed: Double, stopped: Boolean) {
    val colors = MaterialTheme.colorScheme
    val text = "${speed.roundToInt()} km/h"
    if (stopped) {
        Text(
            text,
            modifier = Modifier
                .background(colors.error, RoundedCornerShape(50))
                .padding(horizontal = 6.dp, vertical = 1.dp)
                .semantics { contentDescription = "Stopped, $text" },
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = colors.onError,
            maxLines = 1,
        )
    } else {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** The wide bar marking your own place in the line. */
@Composable
private fun YouBar(directionKnown: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .background(colors.primary, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("You", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = colors.onPrimary)
        Spacer(Modifier.weight(1f))
        if (!directionKnown) {
            Text("direction unknown · arrows north-up", style = MaterialTheme.typography.labelSmall, color = colors.onPrimary)
        }
    }
}

@Composable
private fun RiderRow(rider: TrailOrder.Rider, headingDegrees: Double?, coverage: Coverage) {
    val node = rider.node
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DirectionArrow(rider.arrowDegrees(headingDegrees))
        ColorDot(node)
        Text(
            node.longName ?: node.shortName ?: node.nodeIdHex,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (rider.isOutOfCoverage(coverage.now, coverage.threshold)) {
            Icon(
                painterResource(R.drawable.ic_signal_off),
                contentDescription = "Out of coverage",
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.warning,
            )
        }
        rider.speedKmh?.let { speed -> SpeedText(speed, rider.isStopped(coverage.stoppedAtKmh)) }
        Text(
            rider.distanceMeters?.let(Geo::formatDistance) ?: "—",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
