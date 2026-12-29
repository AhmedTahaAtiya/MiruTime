package dev.mirutime.feature.reader.ui.manga

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.decoder.CompatDecoderFactory
import com.davemorrissey.labs.subscaleview.decoder.SkiaImageRegionDecoder
import dev.mirutime.core.log.MiruLog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "MangaTiled"

private const val MaxScale = 4f
private const val ZoomEpsilon = 0.01f

/**
 * Zoom handle for one page. Pinch and pan belong to the tiled view; the pager
 * only needs to know whether the visible page is zoomed.
 */
internal class MangaZoomState {
    internal var view: SubsamplingScaleImageView? = null
    var zoomed by mutableStateOf(false)
        internal set

    fun reset() {
        val target = view ?: return
        if (target.isReady) target.setScaleAndCenter(target.minScale, target.center)
    }
}

/**
 * One manga page decoded from a local file with tile/region decoding.
 *
 * Gestures live inside the tiled view (NoveLA parity): SSIV consumes every
 * touch, so a Compose detector above it never sees taps. A [GestureDetector]
 * reports taps, the second tap of a double tap is suppressed so it can never
 * trigger SSIV's built-in double-tap zoom (zoom is pinch-only), and webtoon
 * pages return false from `onTouchEvent` so the vertical list keeps scrolling.
 */
/**
 * The placeholder is decoded at up to this many pixels (~1.2 MB as RGB_565). A fixed 1/8 was
 * blurry enough to read as "the page is not loaded yet"; 2x-4x is a few milliseconds and looks
 * like the page, so the swap to sharp tiles is no longer a visible pop.
 */
private const val PREVIEW_TARGET_PIXELS = 600_000L

@Volatile private var cachedLowRam: Boolean? = null

private fun isLowRamDevice(context: Context): Boolean {
    cachedLowRam?.let { return it }
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memoryInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
    return dev.mirutime.feature.reader.MangaReaderLimits.isLowRam(memoryInfo.totalMem)
        .also { cachedLowRam = it }
}

@Composable
internal fun MangaTiledImage(
    file: File?,
    contentDescription: String,
    paged: Boolean,
    revision: Int = 0,
    attempt: Int = 0,
    zoomState: MangaZoomState? = null,
    onTap: ((Float) -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
    onSwipe: ((Int) -> Unit)? = null,
    onZoomChanged: (Boolean) -> Unit = {},
    onRatio: ((Float) -> Unit)? = null,
    onError: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // ImageSource.uri() checks the file on disk while building the source, so
    // it must not run on the main thread.
    var imageSource by remember(file, revision, attempt) { mutableStateOf<ImageSource?>(null) }
    // The tiled decoder needs ~100 ms; until it draws, the page area was black ("the page
    // blinks"). A sampled bitmap decoded from the same file covers that gap with the page itself.
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var previewPath by remember { mutableStateOf<String?>(null) }
    // Unkeyed so AndroidView(factory)'s OnImageEventListener never closes over
    // a stale MutableState instance after file/revision/attempt changes.
    var ready by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            preview = null
            previewPath = null
        }
    }

    LaunchedEffect(file, revision, attempt) {
        ready = false
        val current = file
        if (current == null) {
            preview = null
            previewPath = null
            return@LaunchedEffect
        }
        if (previewPath != current.absolutePath) {
            preview = null
            previewPath = current.absolutePath
        }
        val loaded = withContext(Dispatchers.IO) {
            val source = ImageSource.uri(Uri.fromFile(current))
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(current.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth > 0 && bounds.outHeight > 0 &&
                bounds.outWidth.toLong() * bounds.outHeight > PREVIEW_TARGET_PIXELS * sample * sample
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                // The webtoon decodes its tiles as RGB_565; the placeholder does the same, which
                // halves the memory the comment above quotes.
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bitmap = runCatching { BitmapFactory.decodeFile(current.absolutePath, options) }.getOrNull()
            source to bitmap
        }
        imageSource = loaded.first
        preview = loaded.second
    }
    Box(modifier.background(Color.Black)) {
        if (file == null) return@Box
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                MangaScaleImageView(ctx, interactive = paged).apply {
                    // A pooled decoder keeps up to four tiles per view. Cap each tile only on a
                    // device that really is short: 1024 px tiles visibly soften zoomed pages.
                    // Physical RAM, not the heap class or free memory: a 4 GB AVD reports
                    // memoryClass 192 and free memory dips while the engine works, either of which
                    // would decode every page at half resolution.
                    val lowRam = isLowRamDevice(ctx)
                    setRegionDecoderFactory(
                        CompatDecoderFactory(
                            SkiaImageRegionDecoder::class.java,
                            if (paged) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565,
                        ),
                    )
                    setMaxTileSize(if (lowRam) 1024 else 2048)
                    setMinimumTileDpi(if (lowRam) 120 else 180)
                    setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
                    setMinimumScaleType(SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE)
                    setMaxScale(MaxScale)
                    // Double-tap zoom is suppressed in onTouchEvent; quick
                    // scale would reintroduce it, so it stays off.
                    setQuickScaleEnabled(false)
                    onTapFraction = onTap
                    onDoubleTapAction = onDoubleTap
                    onSwipeDirection = onSwipe
                    onRatioAction = onRatio
                    onErrorAction = onError
                    onZoomChangedAction = onZoomChanged
                    zoomStateRef = if (paged) zoomState else null
                    setOnImageEventListener(object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onReady() {
                            ready = true
                            preview = null
                            val ratio = if (sWidth > 0) sHeight.toFloat() / sWidth else 0f
                            if (ratio > 0f) onRatioAction?.invoke(ratio)
                            val pending = pendingScale
                            if (pending != null) {
                                pendingScale = null
                                setScaleAndCenter(
                                    pending.coerceIn(minScale, maxScale),
                                    pendingCenter ?: center,
                                )
                                pendingCenter = null
                            }
                        }

                        override fun onImageLoadError(e: Exception) {
                            preview = null
                            previewPath = null
                            onErrorAction?.invoke()
                        }
                    })
                    setOnStateChangedListener(
                        object : SubsamplingScaleImageView.DefaultOnStateChangedListener() {
                            override fun onScaleChanged(newScale: Float, origin: Int) {
                                val zoomed = newScale > minScale + ZoomEpsilon
                                zoomStateRef?.zoomed = zoomed
                                onZoomChangedAction?.invoke(zoomed)
                            }

                            override fun onCenterChanged(newCenter: PointF, origin: Int) = Unit
                        },
                    )
                    this.contentDescription = contentDescription
                    if (paged) zoomState?.view = this
                }
            },
            update = { view ->
                // The path is stable when a page is rewritten; revision and attempt make the view
                // drop its old decode and load the new bytes.
                val path = "${file.absolutePath}#$revision#$attempt"
                val source = imageSource
                if (source != null && view.tag != path) {
                    val oldScale = view.scale
                    val oldCenter = view.center
                    val zoomed = oldScale > view.minScale + ZoomEpsilon
                    MiruLog.event(
                        TAG, "tiled-image",
                        "revision" to revision, "attempt" to attempt, "paged" to paged, "zoomed" to zoomed,
                        "ratio" to if (view.sWidth > 0) view.sHeight.toFloat() / view.sWidth else 0f,
                    )
                    if (paged && zoomed) {
                        view.pendingScale = oldScale
                        view.pendingCenter = oldCenter
                    }
                    view.tag = path
                    view.recycle()
                    view.setImage(source)
                }
                view.contentDescription = contentDescription
                view.onTapFraction = onTap
                view.onDoubleTapAction = onDoubleTap
                view.onSwipeDirection = onSwipe
                view.onRatioAction = onRatio
                view.onErrorAction = onError
                view.onZoomChangedAction = onZoomChanged
                view.zoomStateRef = if (paged) zoomState else null
                if (paged) zoomState?.view = view
            },
            onRelease = { view ->
                if (view.zoomStateRef?.view === view) {
                    view.zoomStateRef?.view = null
                    view.zoomStateRef?.zoomed = false
                }
                view.zoomStateRef = null
                view.onTapFraction = null
                view.onDoubleTapAction = null
                view.onSwipeDirection = null
                view.onRatioAction = null
                view.onErrorAction = null
                view.onZoomChangedAction = null
                view.recycle()
            },
        )
        val placeholder = preview
        if (!ready && placeholder != null) {
            // Drawn above the still-empty tiled view; it takes no input, so gestures reach SSIV.
            Image(
                bitmap = placeholder.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * NoveLA's touch model: SSIV 3.10 consumes every event and cannot disable its
 * own double-tap zoom, so the view reports taps itself and swallows the second
 * tap of a pair. Webtoon pages additionally return false so the list scrolls.
 */
private class MangaScaleImageView(
    context: Context,
    private val interactive: Boolean,
) : SubsamplingScaleImageView(context) {

    var onTapFraction: ((Float) -> Unit)? = null
    var onDoubleTapAction: (() -> Unit)? = null
    var onSwipeDirection: ((Int) -> Unit)? = null
    var onRatioAction: ((Float) -> Unit)? = null
    var onErrorAction: (() -> Unit)? = null
    var onZoomChangedAction: ((Boolean) -> Unit)? = null
    var zoomStateRef: MangaZoomState? = null

    /** Zoom to restore after a translated page replaces the original (setImage resets it). */
    var pendingScale: Float? = null
    var pendingCenter: PointF? = null

    private var lastTapUpTime = 0L
    private var pendingTapFraction: Float? = null
    private var suppressGesture = false
    private var multiTouch = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val detector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (onDoubleTapAction == null && !suppressGesture) {
                    pendingTapFraction = mangaTapFraction(e.x, width)
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (onDoubleTapAction != null) {
                    pendingTapFraction = mangaTapFraction(e.x, width)
                    performClick()
                    return true
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onDoubleTapAction?.invoke()
                return true
            }
        },
    )

    override fun performClick(): Boolean {
        val fraction = pendingTapFraction ?: return false
        pendingTapFraction = null
        super.performClick()
        onTapFraction?.invoke(fraction)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive && onTapFraction == null && onDoubleTapAction == null && onSwipeDirection == null) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pendingTapFraction = null
                downX = event.x
                downY = event.y
                multiTouch = false
                val isSecondTap = isSecondTapWithinTimeout(
                    pointerCount = event.pointerCount,
                    lastTapUpTime = lastTapUpTime,
                    eventTime = event.eventTime,
                    doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong(),
                )
                if (isSecondTap) {
                    lastTapUpTime = 0L
                    suppressGesture = true
                    if (onDoubleTapAction != null) {
                        detector.onTouchEvent(event)
                    }
                    return true
                }
                detector.onTouchEvent(event)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // A pinch is never a double tap or a single-finger swipe.
                multiTouch = true
                suppressGesture = false
                detector.onTouchEvent(event)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                suppressGesture = false
                detector.onTouchEvent(event)
            }

            MotionEvent.ACTION_UP -> {
                if (suppressGesture) {
                    if (onDoubleTapAction != null) {
                        detector.onTouchEvent(event)
                    } else if (!multiTouch &&
                        isWithinTapSlop(event.x - downX, event.y - downY, touchSlop.toFloat())
                    ) {
                        // Rapid second tap with double-tap menu disabled: turn page without
                        // forwarding the event to SSIV's built-in double-tap zoom.
                        pendingTapFraction = mangaTapFraction(event.x, width)
                        performClick()
                    }
                    suppressGesture = false
                    lastTapUpTime = 0L
                    return true
                }
                detector.onTouchEvent(event)
                if (pendingTapFraction != null) performClick()
                if (event.pointerCount == 1 && !multiTouch) lastTapUpTime = event.eventTime
                val dx = event.x - downX
                val dy = event.y - downY
                val zoomed = isReady && scale > minScale + ZoomEpsilon
                mangaSwipeDirection(
                    dx = dx,
                    dy = dy,
                    width = width,
                    zoomed = zoomed,
                    multiTouch = multiTouch,
                )?.let { direction -> onSwipeDirection?.invoke(direction) }
            }

            MotionEvent.ACTION_CANCEL -> {
                detector.onTouchEvent(event)
                pendingTapFraction = null
                suppressGesture = false
                lastTapUpTime = 0L
            }

            else -> {
                if (suppressGesture) return true
                detector.onTouchEvent(event)
            }
        }
        if (!interactive) return false
        return super.onTouchEvent(event)
    }
}

/**
 * Applies a manga colour filter to whatever the page draws. saveLayer keeps it
 * working on every API level (RenderEffect needs 31+).
 */
internal fun Modifier.mangaColorFilter(filter: ColorFilter?): Modifier =
    if (filter == null) {
        this
    } else {
        drawWithCache {
            val paint = Paint().apply {
                colorFilter = filter.asAndroidColorFilter()
            }
            onDrawWithContent {
                val canvas = drawContext.canvas.nativeCanvas
                val checkpoint = canvas.saveLayer(null, paint)
                drawContent()
                canvas.restoreToCount(checkpoint)
            }
        }
    }
