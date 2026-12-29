package dev.mirutime.feature.reader.ui.manga

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/** A horizontal swipe must cover this share of the page width before it turns the page. */
internal const val MANGA_SWIPE_WIDTH_FRACTION = 0.18f

/** Horizontal travel must exceed vertical travel by this factor. */
internal const val MANGA_SWIPE_SLOPE = 1.4f

internal fun mangaTapFraction(x: Float, width: Int): Float =
    if (width > 0) x / width else 0.5f

internal fun isWithinTapSlop(dx: Float, dy: Float, touchSlop: Float): Boolean =
    abs(dx) <= touchSlop && abs(dy) <= touchSlop

internal fun isSecondTapWithinTimeout(
    pointerCount: Int,
    lastTapUpTime: Long,
    eventTime: Long,
    doubleTapTimeout: Long,
): Boolean = pointerCount == 1 &&
    lastTapUpTime > 0L &&
    eventTime - lastTapUpTime < doubleTapTimeout

/**
 * Same swipe rule as the tiled view: 1 for a forward swipe (finger moved left),
 * -1 for backward, null when zoomed, multi-touch, or below the threshold.
 */
internal fun mangaSwipeDirection(
    dx: Float,
    dy: Float,
    width: Int,
    zoomed: Boolean,
    multiTouch: Boolean,
): Int? {
    if (multiTouch || zoomed || width <= 0) return null
    if (abs(dx) <= width * MANGA_SWIPE_WIDTH_FRACTION) return null
    if (abs(dx) <= abs(dy) * MANGA_SWIPE_SLOPE) return null
    return if (dx < 0f) 1 else -1
}

/**
 * Compose-side counterpart of the tiled view's touch model for animated pages:
 * taps and double taps via the standard detector, swipes via a parallel observer
 * that cancels the tap once the gesture turns into a drag. The caller only
 * attaches this in paged mode so the webtoon list keeps its vertical scroll.
 */
@Composable
internal fun Modifier.mangaPagedGestures(
    onTap: ((Float) -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
    onSwipe: ((Int) -> Unit)? = null,
): Modifier {
    if (onTap == null && onDoubleTap == null && onSwipe == null) return this
    // Callbacks change identity on every recomposition; keep stable pointer
    // keys and read the current callback through state instead of restarting
    // the gesture detector mid-touch.
    val currentTap by rememberUpdatedState(onTap)
    val currentDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentSwipe by rememberUpdatedState(onSwipe)
    val hasDoubleTap = onDoubleTap != null
    var modifier = this.pointerInput(hasDoubleTap) {
        detectTapGestures(
            onTap = { offset -> currentTap?.invoke(mangaTapFraction(offset.x, size.width)) },
            onDoubleTap = if (hasDoubleTap) {
                { currentDoubleTap?.invoke() }
            } else {
                null
            },
        )
    }
    if (onSwipe != null) {
        modifier = modifier.pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val startX = down.position.x
                val startY = down.position.y
                var multiTouch = false
                var dragging = false
                var up: PointerInputChange? = null
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.id != down.id && it.pressed }) multiTouch = true
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    if (!isWithinTapSlop(dx, dy, touchSlop)) dragging = true
                    if (!change.pressed) {
                        if (dragging || multiTouch) change.consume()
                        up = change
                        break
                    }
                    if (dragging || multiTouch) change.consume()
                }
                val released = up ?: return@awaitEachGesture
                val dx = released.position.x - startX
                val dy = released.position.y - startY
                val swipe = currentSwipe ?: return@awaitEachGesture
                mangaSwipeDirection(
                    dx = dx,
                    dy = dy,
                    width = size.width,
                    zoomed = false,
                    multiTouch = multiTouch,
                )?.let(swipe)
            }
        }
    }
    return modifier
}
