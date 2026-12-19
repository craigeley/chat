package com.craigeley.chat.ui

import android.view.KeyEvent
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow

/*
 * The Light Phone III's scroll wheel (LP3-51). Self-contained so the
 * sibling apps can copy this file as is; trimmed from gi-os/BrightCommon's
 * `hw/LightKeys.kt` + `hw/Wheel.kt`.
 *
 * Light patched `Generic.kl` so each wheel notch arrives as an ordinary key to
 * the focused window: `WHEEL_CCW` (up, scancode 19) and `WHEEL_CW` (down,
 * scancode 20) from the `Pixart pat9126ja` optical sensor. Wiring:
 *
 *   1. Activity: `val wheel = WheelBus()`; in `dispatchKeyEvent`,
 *      `if (wheel.dispatch(event)) return true`.
 *   2. Root: `CompositionLocalProvider(LocalWheelBus provides wheel) { … }`.
 *   3. Each scroller: `WheelScroll(listState)` (LazyListState or ScrollState),
 *      with `reversed = true` for a `reverseLayout` list.
 *
 * If BrightControl/LightControl is installed, its accessibility service eats
 * bare turns for brightness unless the package is on its passthrough list.
 */

/** Notches from the Activity to whichever screen is listening. +1 = wheel up. */
class WheelBus {
    private val notches = MutableSharedFlow<Int>(extraBufferCapacity = 64)

    /**
     * Call first thing in `Activity.dispatchKeyEvent` (it runs before any view,
     * so it beats a focused text field). True = a wheel turn something on
     * screen took; false = not the wheel, or nothing bound, so carry on.
     */
    fun dispatch(event: KeyEvent): Boolean {
        val notch = notchOf(event) ?: return false
        if (notches.subscriptionCount.value == 0) return false
        if (event.action == KeyEvent.ACTION_DOWN) notches.tryEmit(notch)
        return true
    }

    internal suspend fun collect(onNotch: (Int) -> Unit): Nothing = notches.collect { onNotch(it) }
}

val LocalWheelBus = staticCompositionLocalOf<WheelBus?> { null }

/**
 * Point the wheel at a Compose scroller while this is composed. Set [reversed] for a
 * `reverseLayout` list, where scrolling forward moves up the screen instead of down.
 */
@Composable
fun WheelScroll(state: ScrollableState, reversed: Boolean = false) {
    val bus = LocalWheelBus.current ?: return
    val step = with(LocalDensity.current) { NOTCH.toPx() } * if (reversed) -1 else 1
    // Not Compose state: nothing composes from it, and a recomposition mustn't restart the glide.
    val debt = remember { FloatArray(1) }
    val wake = remember { Channel<Unit>(Channel.CONFLATED) }

    LaunchedEffect(bus, step) {
        // Stray-brush guard: after a pause the first notch is held, and only a
        // second one within IDLE_MS releases both.
        var armed = false
        var held = 0
        var last = 0L
        bus.collect { notch ->
            val now = System.nanoTime() / 1_000_000
            if (now - last > IDLE_MS) { armed = false; held = 0 }
            last = now
            held += notch
            if (!armed && abs(held) < ARM_NOTCHES && held != 0) return@collect
            armed = true
            debt[0] += (if (held != 0) held else notch.sign) * step * DIRECTION
            held = 0
            wake.trySend(Unit)
        }
    }

    LaunchedEffect(state) {
        debt[0] = 0f // a new list doesn't inherit the last one's glide
        while (true) {
            wake.receive()
            // One scroll session per glide. A finger on the screen (or a jump to a
            // row) cancels it by throwing here: drop the rest and keep listening,
            // or the wheel would stay dead until the screen is reopened.
            try {
                state.scroll {
                    while (abs(debt[0]) > 0.5f) {
                        withFrameNanos { }
                        val wanted = (debt[0] * SMOOTHING).let { if (abs(it) < 1f) debt[0] else it }
                        debt[0] -= wanted
                        // At an end the rest is unpayable; drop it so turning back responds at once.
                        if (abs(scrollBy(wanted)) < abs(wanted) - 0.5f) debt[0] = 0f
                    }
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                debt[0] = 0f
            }
        }
    }
}

/** About half a song row; eleven or so notches to an LP3 screenful. */
private val NOTCH = 36.dp

/** Roll's convention: wheel up drags the page like a finger flick, moving you down. -1 flips it. */
private const val DIRECTION = 1

/** Share of the remaining distance paid per frame, so a spin glides instead of jumping. */
private const val SMOOTHING = 0.16f

private const val ARM_NOTCHES = 2
private const val IDLE_MS = 1_500L

private const val SCAN_WHEEL_UP = 19 // KEY_R on a keyboard
private const val SCAN_WHEEL_DOWN = 20 // KEY_T on a keyboard
private const val WHEEL_DEVICE = "Pixart pat9126ja"

// Light's own keycodes (not AOSP), so resolved by label at runtime.
private val KEY_WHEEL_UP = keyCode("WHEEL_CCW")
private val KEY_WHEEL_DOWN = keyCode("WHEEL_CW")

private fun keyCode(label: String): Int =
    runCatching { KeyEvent.keyCodeFromString(label) }.getOrDefault(KeyEvent.KEYCODE_UNKNOWN)

/** +1 up / -1 down for a wheel notch, else null. */
private fun notchOf(event: KeyEvent): Int? {
    val code = event.keyCode
    if (code != KeyEvent.KEYCODE_UNKNOWN) {
        if (code == KEY_WHEEL_UP) return 1
        if (code == KEY_WHEEL_DOWN) return -1
    }
    // Labels missing on this build: trust the scancode, but only from the
    // wheel's sensor, so a Bluetooth keyboard's R and T stay letters.
    if (event.device?.name != WHEEL_DEVICE) return null
    return when (event.scanCode) {
        SCAN_WHEEL_UP -> 1
        SCAN_WHEEL_DOWN -> -1
        else -> null
    }
}
