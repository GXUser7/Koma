@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.koma.reader.R
import app.koma.reader.ml.SpeechBubble
import app.koma.reader.ml.TranslatedPage
import coil3.compose.AsyncImage
import kotlin.math.max
import kotlin.math.min

/**
 * Docking strategy for «Режим фокуса»:
 * - [SIDE_AUTO]: Frames the manga panel + bubble on LEFT or RIGHT (~56% viewport) and glides
 *   the Russian dialogue card cleanly to the opposite side; wide centered bubbles automatically
 *   dodge vertically so the card never covers the speech bubble.
 * - [BOTTOM]: Cinema bottom-dock framing the bubble + surrounding character art in the upper ~64%
 *   while resting a wide Russian dialogue card under the thumb.
 */
enum class FocusLayoutMode {
    SIDE_AUTO,
    BOTTOM
}

enum class FocusDockSide {
    LEFT,
    RIGHT,
    BOTTOM,
    TOP,
    NONE
}

data class FocusRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

data class FocusCameraTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
    val dockSide: FocusDockSide,
    val artZone: FocusRect,
    val bubbleScreenRect: FocusRect?
)

/**
 * Pure, framework-free camera math for «Режим фокуса».
 * Coordinates match Compose `graphicsLayer` with `TransformOrigin.Center` over a
 * `ContentScale.Fit` centered page inside `[0..viewW] x [0..viewH]`.
 */
object FocusCameraMath {
    const val WIDE_BUBBLE_THRESHOLD = 0.52f
    const val MIN_ZOOM = 1.35f
    const val MAX_ZOOM = 2.50f
    const val BOTTOM_MIN_ZOOM = 1.55f
    const val BOTTOM_MAX_ZOOM = 2.30f
    const val SIDE_ART_FRACTION = 0.56f
    const val BOTTOM_ART_FRACTION = 0.64f

    fun basePageRect(pageW: Float, pageH: Float, viewW: Float, viewH: Float): FocusRect {
        val safeViewW = viewW.coerceAtLeast(0f)
        val safeViewH = viewH.coerceAtLeast(0f)
        if (pageW <= 0f || pageH <= 0f || safeViewW <= 0f || safeViewH <= 0f) {
            return FocusRect(0f, 0f, safeViewW, safeViewH)
        }
        val fit = min(safeViewW / pageW, safeViewH / pageH)
        val w = pageW * fit
        val h = pageH * fit
        val left = (safeViewW - w) * 0.5f
        val top = (safeViewH - h) * 0.5f
        return FocusRect(left, top, left + w, top + h)
    }

    fun bubbleScreenRect(
        bubble: SpeechBubble,
        pageW: Float,
        pageH: Float,
        viewW: Float,
        viewH: Float,
        scale: Float,
        offsetX: Float,
        offsetY: Float
    ): FocusRect {
        val base = basePageRect(pageW, pageH, viewW, viewH)
        val (l, t, r, b) = normalizedBounds(bubble)
        val cx = viewW * 0.5f
        val cy = viewH * 0.5f
        val scaledW = base.width * scale
        val scaledH = base.height * scale
        return FocusRect(
            left = cx + (l - 0.5f) * scaledW + offsetX,
            top = cy + (t - 0.5f) * scaledH + offsetY,
            right = cx + (r - 0.5f) * scaledW + offsetX,
            bottom = cy + (b - 0.5f) * scaledH + offsetY
        )
    }

    fun resolveDockSide(bubble: SpeechBubble, mode: FocusLayoutMode): FocusDockSide {
        val (l, t, r, b) = normalizedBounds(bubble)
        val bubbleW = (r - l).coerceAtLeast(0f)
        val centerX = (l + r) * 0.5f
        val centerY = (t + b) * 0.5f
        return when (mode) {
            FocusLayoutMode.BOTTOM -> FocusDockSide.BOTTOM
            FocusLayoutMode.SIDE_AUTO -> when {
                bubbleW > WIDE_BUBBLE_THRESHOLD ->
                    if (centerY >= 0.55f) FocusDockSide.TOP else FocusDockSide.BOTTOM
                centerX < 0.5f -> FocusDockSide.RIGHT
                else -> FocusDockSide.LEFT
            }
        }
    }

    fun compute(
        pageW: Float,
        pageH: Float,
        viewW: Float,
        viewH: Float,
        bubble: SpeechBubble?,
        mode: FocusLayoutMode,
        overview: Boolean = false,
        safeTopPx: Float = 0f,
        safeBottomPx: Float = 0f
    ): FocusCameraTransform {
        val safeViewW = viewW.coerceAtLeast(0f)
        val safeViewH = viewH.coerceAtLeast(0f)
        val fullViewport = FocusRect(0f, 0f, safeViewW, safeViewH)
        if (overview || bubble == null || safeViewW <= 0f || safeViewH <= 0f || pageW <= 0f || pageH <= 0f) {
            return FocusCameraTransform(
                scale = 1f,
                offsetX = 0f,
                offsetY = 0f,
                dockSide = FocusDockSide.NONE,
                artZone = fullViewport,
                bubbleScreenRect = bubble?.let {
                    bubbleScreenRect(it, pageW, pageH, safeViewW, safeViewH, 1f, 0f, 0f)
                }
            )
        }

        val (l, t, r, b) = normalizedBounds(bubble)
        val bw = (r - l).coerceAtLeast(0.02f)
        val bh = (b - t).coerceAtLeast(0.02f)
        val bubbleCenterX = (l + r) * 0.5f
        val bubbleCenterY = (t + b) * 0.5f

        val dockSide = resolveDockSide(bubble, mode)
        val topInset = safeTopPx.coerceIn(0f, safeViewH * 0.25f)
        val bottomInset = safeBottomPx.coerceIn(0f, safeViewH * 0.25f)
        val usableH = (safeViewH - topInset - bottomInset).coerceAtLeast(1f)

        val artZone = when (dockSide) {
            FocusDockSide.RIGHT -> FocusRect(
                left = 0f,
                top = topInset + usableH * 0.03f,
                right = safeViewW * SIDE_ART_FRACTION,
                bottom = safeViewH - bottomInset - usableH * 0.03f
            )
            FocusDockSide.LEFT -> FocusRect(
                left = safeViewW * (1f - SIDE_ART_FRACTION),
                top = topInset + usableH * 0.03f,
                right = safeViewW,
                bottom = safeViewH - bottomInset - usableH * 0.03f
            )
            FocusDockSide.BOTTOM -> FocusRect(
                left = 0f,
                top = topInset,
                right = safeViewW,
                bottom = topInset + usableH * BOTTOM_ART_FRACTION
            )
            FocusDockSide.TOP -> FocusRect(
                left = 0f,
                top = safeViewH - bottomInset - usableH * BOTTOM_ART_FRACTION,
                right = safeViewW,
                bottom = safeViewH - bottomInset
            )
            FocusDockSide.NONE -> fullViewport
        }

        val base = basePageRect(pageW, pageH, safeViewW, safeViewH)
        val bubbleBaseW = (bw * base.width).coerceAtLeast(1f)
        val bubbleBaseH = (bh * base.height).coerceAtLeast(1f)
        val maxFitScale = min(
            (artZone.width * 0.92f) / bubbleBaseW,
            (artZone.height * 0.88f) / bubbleBaseH
        )

        val scale = if (dockSide == FocusDockSide.LEFT || dockSide == FocusDockSide.RIGHT) {
            val contextW = max(bw * 1.70f, bw + 0.12f)
            val contextH = max(bh * 2.00f, bh + 0.20f)
            val contextScale = min(
                (artZone.width * 0.90f) / (contextW * base.width),
                (artZone.height * 0.86f) / (contextH * base.height)
            )
            min(contextScale.coerceIn(1.45f, 2.25f), maxFitScale).coerceIn(MIN_ZOOM, MAX_ZOOM)
        } else {
            val contextW = max(bw * 2.15f, bw + 0.20f)
            val contextH = max(bh * 2.10f, bh + 0.20f)
            val contextScale = min(
                (artZone.width * 0.92f) / (contextW * base.width),
                (artZone.height * 0.88f) / (contextH * base.height)
            )
            min(contextScale.coerceIn(BOTTOM_MIN_ZOOM, BOTTOM_MAX_ZOOM), maxFitScale)
                .coerceIn(MIN_ZOOM, MAX_ZOOM)
        }

        val scaledW = base.width * scale
        val scaledH = base.height * scale
        val offsetX = clampAxisOffset(
            bubbleCenter = bubbleCenterX,
            scaledPageSize = scaledW,
            viewCenter = safeViewW * 0.5f,
            artMin = artZone.left,
            artMax = artZone.right
        )
        val offsetY = clampAxisOffset(
            bubbleCenter = bubbleCenterY,
            scaledPageSize = scaledH,
            viewCenter = safeViewH * 0.5f,
            artMin = artZone.top,
            artMax = artZone.bottom
        )

        val projected = bubbleScreenRect(
            bubble = bubble,
            pageW = pageW,
            pageH = pageH,
            viewW = safeViewW,
            viewH = safeViewH,
            scale = scale,
            offsetX = offsetX,
            offsetY = offsetY
        )

        return FocusCameraTransform(
            scale = scale,
            offsetX = offsetX,
            offsetY = offsetY,
            dockSide = dockSide,
            artZone = artZone,
            bubbleScreenRect = projected
        )
    }

    /**
     * Pure step-navigation transition helper for bubble stepping & page boundaries.
     * Returns either the next bubble index on the current page, or signals page turn.
     */
    fun step(
        currentIndex: Int,
        bubbleCount: Int,
        pageIndex: Int,
        totalPages: Int,
        forward: Boolean
    ): FocusStepResult {
        if (bubbleCount <= 0) {
            return when {
                forward && pageIndex < totalPages - 1 -> FocusStepResult.NextPage
                !forward && pageIndex > 0 -> FocusStepResult.PrevPage
                else -> FocusStepResult.Stay
            }
        }
        val clamped = currentIndex.coerceIn(0, bubbleCount - 1)
        return if (forward) {
            if (clamped < bubbleCount - 1) FocusStepResult.Bubble(clamped + 1)
            else if (pageIndex < totalPages - 1) FocusStepResult.NextPage
            else FocusStepResult.Stay
        } else {
            if (clamped > 0) FocusStepResult.Bubble(clamped - 1)
            else if (pageIndex > 0) FocusStepResult.PrevPage
            else FocusStepResult.Stay
        }
    }

    private fun clampAxisOffset(
        bubbleCenter: Float,
        scaledPageSize: Float,
        viewCenter: Float,
        artMin: Float,
        artMax: Float
    ): Float {
        val artCenter = (artMin + artMax) * 0.5f
        val ideal = artCenter - viewCenter - (bubbleCenter - 0.5f) * scaledPageSize
        val maxOffset = artMin - viewCenter + scaledPageSize * 0.5f
        val minOffset = artMax - viewCenter - scaledPageSize * 0.5f
        return if (minOffset <= maxOffset) {
            ideal.coerceIn(minOffset, maxOffset)
        } else {
            ideal.coerceIn(maxOffset, minOffset)
        }
    }

    private data class NormalizedBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    private fun normalizedBounds(bubble: SpeechBubble): NormalizedBounds {
        val rawL = bubble.left.coerceIn(0f, 1f)
        val rawR = bubble.right.coerceIn(0f, 1f)
        val rawT = bubble.top.coerceIn(0f, 1f)
        val rawB = bubble.bottom.coerceIn(0f, 1f)
        return NormalizedBounds(
            left = min(rawL, rawR),
            top = min(rawT, rawB),
            right = max(rawL, rawR),
            bottom = max(rawT, rawB)
        )
    }
}

sealed interface FocusStepResult {
    data class Bubble(val index: Int) : FocusStepResult
    data object NextPage : FocusStepResult
    data object PrevPage : FocusStepResult
    data object Stay : FocusStepResult
}

/** Shared in-session layout preference so toggling Сбоку/Снизу stays consistent across page turns. */
private object FocusReaderSession {
    var layoutMode by mutableStateOf(FocusLayoutMode.SIDE_AUTO)
}

private val FocusSpatialSpring = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow
)

@Composable
fun FocusPageView(
    imageModel: Any?,
    pageIndex: Int,
    totalPages: Int,
    translation: TranslatedPage?,
    translationEnabled: Boolean,
    startAtLastBubble: Boolean,
    onToggleHud: () -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val readableBubbles = remember(translation, translationEnabled) {
        if (!translationEnabled) emptyList()
        else translation?.bubbles.orEmpty().filter { it.ru.isNotBlank() || it.original.isNotBlank() }
    }

    var bubbleIndex by remember(pageIndex, startAtLastBubble) {
        mutableIntStateOf(if (startAtLastBubble) Int.MAX_VALUE else 0)
    }
    var overview by remember(pageIndex) { mutableStateOf(false) }
    var showOriginal by remember(pageIndex) { mutableStateOf(false) }
    var decodedSize by remember(imageModel) { mutableStateOf<Pair<Float, Float>?>(null) }

    LaunchedEffect(pageIndex, startAtLastBubble, readableBubbles.size) {
        if (readableBubbles.isNotEmpty()) {
            bubbleIndex = when {
                bubbleIndex >= readableBubbles.size -> readableBubbles.lastIndex
                bubbleIndex < 0 -> 0
                else -> bubbleIndex
            }
        }
    }

    val safeIndex = if (readableBubbles.isEmpty()) -1 else bubbleIndex.coerceIn(0, readableBubbles.lastIndex)
    val activeBubble = if (safeIndex >= 0) readableBubbles[safeIndex] else null
    val layoutMode = FocusReaderSession.layoutMode

    fun navigate(forward: Boolean) {
        when (val result = FocusCameraMath.step(safeIndex, readableBubbles.size, pageIndex, totalPages, forward)) {
            is FocusStepResult.Bubble -> {
                bubbleIndex = result.index
                showOriginal = false
                overview = false
            }
            FocusStepResult.NextPage -> onNextPage()
            FocusStepResult.PrevPage -> onPrevPage()
            FocusStepResult.Stay -> Unit
        }
    }

    val pageW = decodedSize?.first ?: translation?.width?.takeIf { it > 0 }?.toFloat() ?: 700f
    val pageH = decodedSize?.second ?: translation?.height?.takeIf { it > 0 }?.toFloat() ?: 1000f

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xff090a0e))
            .clipToBounds()
    ) {
        val density = LocalDensity.current
        val viewW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val viewH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val statusBarPx = WindowInsets.statusBars.getTop(density).toFloat()
        val navBarPx = WindowInsets.navigationBars.getBottom(density).toFloat()
        val chromeMarginPx = with(density) { 10.dp.toPx() }

        val targetTransform = remember(
            pageW, pageH, viewW, viewH, activeBubble, layoutMode, overview, statusBarPx, navBarPx
        ) {
            FocusCameraMath.compute(
                pageW = pageW,
                pageH = pageH,
                viewW = viewW,
                viewH = viewH,
                bubble = activeBubble,
                mode = layoutMode,
                overview = overview,
                safeTopPx = statusBarPx + chromeMarginPx,
                safeBottomPx = navBarPx + chromeMarginPx
            )
        }

        val animScale by animateFloatAsState(
            targetValue = targetTransform.scale,
            animationSpec = FocusSpatialSpring,
            label = "focusScale"
        )
        val animOffsetX by animateFloatAsState(
            targetValue = targetTransform.offsetX,
            animationSpec = FocusSpatialSpring,
            label = "focusOffsetX"
        )
        val animOffsetY by animateFloatAsState(
            targetValue = targetTransform.offsetY,
            animationSpec = FocusSpatialSpring,
            label = "focusOffsetY"
        )
        val spotlightAlpha by animateFloatAsState(
            targetValue = if (activeBubble != null && !overview) 1f else 0f,
            animationSpec = spring(stiffness = Spring.StiffnessMedium),
            label = "focusSpotlightAlpha"
        )

        val latestNavigate by rememberUpdatedState(::navigate)
        val latestToggleHud by rememberUpdatedState(onToggleHud)
        val latestHasBubble by rememberUpdatedState(activeBubble != null)

        // Tap navigation surface across the unobstructed manga viewport
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (latestHasBubble) overview = !overview
                        },
                        onTap = { tapOffset ->
                            val fracX = tapOffset.x / size.width.coerceAtLeast(1)
                            when {
                                fracX < 0.30f -> latestNavigate(false)
                                fracX > 0.70f -> latestNavigate(true)
                                else -> latestToggleHud()
                            }
                        }
                    )
                }
        ) {
            // 100% clean, unobstructed manga art transformed smoothly by the smart camera
            AsyncImage(
                model = imageModel,
                contentDescription = "Страница ${pageIndex + 1}",
                contentScale = ContentScale.Fit,
                onSuccess = { state ->
                    val w = state.result.image.width
                    val h = state.result.image.height
                    if (w > 0 && h > 0) {
                        decodedSize = w.toFloat() to h.toFloat()
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = animScale
                        scaleY = animScale
                        translationX = animOffsetX
                        translationY = animOffsetY
                        transformOrigin = TransformOrigin.Center
                    }
            )

            // Subtle spotlight vignette + crisp M3E frame tracking the active bubble frame-by-frame
            val highlightColor = C.primary
            if (activeBubble != null && spotlightAlpha > 0.01f) {
                Canvas(Modifier.fillMaxSize()) {
                    val liveRect = FocusCameraMath.bubbleScreenRect(
                        bubble = activeBubble,
                        pageW = pageW,
                        pageH = pageH,
                        viewW = size.width,
                        viewH = size.height,
                        scale = animScale,
                        offsetX = animOffsetX,
                        offsetY = animOffsetY
                    )
                    if (liveRect.width < 2f || liveRect.height < 2f) return@Canvas

                    // Generous panel neighborhood cutout so character expressions around the bubble stay vivid
                    val panelPadX = max(28.dp.toPx(), liveRect.width * 0.34f)
                    val panelPadY = max(28.dp.toPx(), liveRect.height * 0.30f)
                    val spotlightRect = Rect(
                        left = (liveRect.left - panelPadX).coerceAtLeast(0f),
                        top = (liveRect.top - panelPadY).coerceAtLeast(0f),
                        right = (liveRect.right + panelPadX).coerceAtMost(size.width),
                        bottom = (liveRect.bottom + panelPadY).coerceAtMost(size.height)
                    )
                    val spotlightRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx())
                    val cutout = Path().apply {
                        addRoundRect(RoundRect(spotlightRect, spotlightRadius))
                    }
                    clipPath(cutout, clipOp = ClipOp.Difference) {
                        drawRect(color = Color.Black.copy(alpha = 0.38f * spotlightAlpha))
                    }

                    // Crisp active bubble highlight frame with soft M3E outer halo
                    val framePad = 4.dp.toPx()
                    val frameTopLeft = Offset(liveRect.left - framePad, liveRect.top - framePad)
                    val frameSize = Size(liveRect.width + framePad * 2f, liveRect.height + framePad * 2f)
                    val frameCorner = CornerRadius(12.dp.toPx(), 12.dp.toPx())

                    drawRoundRect(
                        color = highlightColor.copy(alpha = 0.22f * spotlightAlpha),
                        topLeft = frameTopLeft,
                        size = frameSize,
                        cornerRadius = frameCorner,
                        style = Stroke(width = 6.dp.toPx())
                    )
                    drawRoundRect(
                        color = highlightColor.copy(alpha = 0.92f * spotlightAlpha),
                        topLeft = frameTopLeft,
                        size = frameSize,
                        cornerRadius = frameCorner,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }
        }

        // Floating M3E Russian dialogue card that smoothly dodges opposite the active bubble
        if (activeBubble != null) {
            // Keep card dock stable during overview fade-out so it never jumps/widens mid-exit
            val dockSide = FocusCameraMath.resolveDockSide(activeBubble, layoutMode)
            val isSideDock = dockSide == FocusDockSide.LEFT || dockSide == FocusDockSide.RIGHT

            val targetBiasX = when (dockSide) {
                FocusDockSide.LEFT -> -1f
                FocusDockSide.RIGHT -> 1f
                FocusDockSide.BOTTOM, FocusDockSide.TOP, FocusDockSide.NONE -> 0f
            }
            val bubbleBiasY = targetTransform.bubbleScreenRect
                ?.let { ((it.centerY / viewH) * 2f - 1f).coerceIn(-0.55f, 0.65f) }
                ?: 0.15f
            val targetBiasY = when (dockSide) {
                FocusDockSide.BOTTOM -> 1f
                FocusDockSide.TOP -> -1f
                FocusDockSide.LEFT, FocusDockSide.RIGHT -> bubbleBiasY
                FocusDockSide.NONE -> 1f
            }

            val animBiasX by animateFloatAsState(targetBiasX, FocusSpatialSpring, label = "cardBiasX")
            val animBiasY by animateFloatAsState(targetBiasY, FocusSpatialSpring, label = "cardBiasY")

            val sideWidth = (maxWidth * 0.415f).coerceIn(148.dp, 280.dp)
            val wideWidth = (maxWidth - 20.dp).coerceAtMost(560.dp)
            val animCardWidth by animateDpAsState(
                targetValue = if (isSideDock) sideWidth else wideWidth,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                ),
                label = "cardWidth"
            )
            val maxCardHeight = if (isSideDock) (maxHeight * 0.56f).coerceIn(220.dp, 440.dp)
            else (maxHeight * 0.32f).coerceIn(176.dp, 300.dp)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp)
            ) {
                AnimatedVisibility(
                    visible = !overview,
                    modifier = Modifier.align(BiasAlignment(animBiasX, animBiasY)),
                    enter = fadeIn(spring(stiffness = Spring.StiffnessMedium)) +
                        scaleIn(spring(stiffness = Spring.StiffnessMediumLow), initialScale = 0.94f),
                    exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) +
                        scaleOut(spring(stiffness = Spring.StiffnessMedium), targetScale = 0.94f)
                ) {
                    FocusDialogueCard(
                        bubble = activeBubble,
                        stepIndex = safeIndex,
                        totalBubbles = readableBubbles.size,
                        pageIndex = pageIndex,
                        totalPages = totalPages,
                        dockSide = dockSide,
                        layoutMode = layoutMode,
                        showOriginal = showOriginal,
                        onToggleOriginal = { showOriginal = !showOriginal },
                        onToggleLayout = {
                            FocusReaderSession.layoutMode =
                                if (layoutMode == FocusLayoutMode.SIDE_AUTO) FocusLayoutMode.BOTTOM
                                else FocusLayoutMode.SIDE_AUTO
                        },
                        onToggleOverview = { overview = true },
                        onPrev = { navigate(forward = false) },
                        onNext = { navigate(forward = true) },
                        modifier = Modifier
                            .width(animCardWidth)
                            .heightIn(max = maxCardHeight)
                    )
                }

                // Clean single return action when user explicitly toggled Full-Page overview
                AnimatedVisibility(
                    visible = overview,
                    modifier = Modifier.align(Alignment.BottomEnd),
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 }
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = C.primaryContainer.copy(alpha = 0.96f),
                        shadowElevation = 6.dp
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable(role = Role.Button) { overview = false }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Symbol(R.drawable.ic_auto_awesome, null, 17, C.onPrimaryContainer)
                            Text(
                                text = "В фокус · ${safeIndex + 1}/${readableBubbles.size}",
                                style = MaterialTheme.typography.labelLarge,
                                color = C.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FocusDialogueCard(
    bubble: SpeechBubble,
    stepIndex: Int,
    totalBubbles: Int,
    pageIndex: Int,
    totalPages: Int,
    dockSide: FocusDockSide,
    layoutMode: FocusLayoutMode,
    showOriginal: Boolean,
    onToggleOriginal: () -> Unit,
    onToggleLayout: () -> Unit,
    onToggleOverview: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isSide = dockSide == FocusDockSide.LEFT || dockSide == FocusDockSide.RIGHT
    val isFirstOverall = pageIndex == 0 && stepIndex == 0
    val isLastBubbleOnPage = stepIndex >= totalBubbles - 1
    val isLastOverall = isLastBubbleOnPage && pageIndex >= totalPages - 1

    val displayText = remember(bubble.ru, bubble.original) {
        val raw = bubble.ru.ifBlank { bubble.original }.trim()
        raw.replace(Regex("^[–—-] +"), "—\u00a0")
    }
    val hasDistinctOriginal = bubble.original.isNotBlank() && bubble.original.trim() != displayText
    val progress by animateFloatAsState(
        targetValue = if (totalBubbles > 0) (stepIndex + 1f) / totalBubbles else 0f,
        animationSpec = FocusSpatialSpring,
        label = "focusProgress"
    )

    val scrollState = rememberScrollState()
    LaunchedEffect(bubble.id) { scrollState.scrollTo(0) }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = C.surfaceContainerHigh.copy(alpha = 0.96f),
        shadowElevation = 10.dp,
        modifier = modifier.pointerInput(Unit) {
            detectTapGestures { /* Absorb card chrome taps so background tap zones never misfire */ }
        }
    ) {
        Box {
            // Directional accent edge bar matching wrapped card bounds without stretching height
            Box(Modifier.matchParentSize()) {
                when (dockSide) {
                    FocusDockSide.RIGHT -> Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(vertical = 18.dp)
                            .width(3.5.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp))
                            .background(C.primary)
                    )
                    FocusDockSide.LEFT -> Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .padding(vertical = 18.dp)
                            .width(3.5.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp))
                            .background(C.primary)
                    )
                    FocusDockSide.BOTTOM -> Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(horizontal = 28.dp)
                            .height(3.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp))
                            .background(C.primary)
                    )
                    FocusDockSide.TOP -> Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 28.dp)
                            .height(3.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                            .background(C.primary)
                    )
                    FocusDockSide.NONE -> Unit
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (dockSide == FocusDockSide.RIGHT) 14.dp else 12.dp,
                        end = if (dockSide == FocusDockSide.LEFT) 14.dp else 12.dp,
                        top = 10.dp,
                        bottom = 10.dp
                    ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Compact header: flat tabular-nums step counter + 1-tap icon toggles (zero pill soup)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (isSide) "${stepIndex + 1}/$totalBubbles" else "${stepIndex + 1} / $totalBubbles",
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = C.onSurfaceVariant,
                        maxLines = 1
                    )
                    Spacer(Modifier.weight(1f))
                    if (hasDistinctOriginal) {
                        FocusToolButton(
                            icon = if (showOriginal) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                            description = if (showOriginal) "Скрыть оригинал" else "Показать оригинал",
                            active = showOriginal,
                            compact = isSide,
                            onClick = onToggleOriginal
                        )
                    }
                    FocusToolButton(
                        icon = if (layoutMode == FocusLayoutMode.SIDE_AUTO) R.drawable.ic_view_agenda else R.drawable.ic_grid_view,
                        description = if (layoutMode == FocusLayoutMode.SIDE_AUTO) "Снизу" else "Сбоку",
                        label = if (!isSide) {
                            if (layoutMode == FocusLayoutMode.SIDE_AUTO) "Снизу" else "Сбоку"
                        } else null,
                        active = false,
                        compact = isSide,
                        onClick = onToggleLayout
                    )
                    FocusToolButton(
                        icon = R.drawable.ic_menu_book,
                        description = "Вся стр.",
                        label = if (!isSide) "Вся стр." else null,
                        active = false,
                        compact = isSide,
                        onClick = onToggleOverview
                    )
                }

                // Thin M3E step progress bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(C.surfaceContainerHighest)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(2.dp))
                            .background(C.primary)
                    )
                }

                // Large, comfortable Russian dialogue typography with scrollable overflow guard
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AnimatedContent(
                        targetState = bubble.id to displayText,
                        transitionSpec = {
                            (fadeIn(spring(stiffness = Spring.StiffnessMedium)) +
                                slideInVertically { it / 6 }) togetherWith
                                fadeOut(spring(stiffness = Spring.StiffnessHigh))
                        },
                        label = "focusDialogueText"
                    ) { (_, line) ->
                        Text(
                            text = line,
                            style = TextStyle(
                                fontFamily = body,
                                fontWeight = FontWeight.Medium,
                                fontSize = if (isSide) 16.5.sp else 17.5.sp,
                                lineHeight = if (isSide) 22.5.sp else 24.sp,
                                color = C.onSurface
                            )
                        )
                    }

                    AnimatedVisibility(visible = showOriginal && hasDistinctOriginal) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(C.surfaceContainerHighest)
                            )
                            Text(
                                text = bubble.original.trim(),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp
                                ),
                                color = C.onSurfaceVariant
                            )
                        }
                    }
                }

                // Compact M3E Connected Button Group for effortless 1-hand ← / → stepping
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    FocusStepButton(
                        icon = R.drawable.ic_arrow_back,
                        description = if (stepIndex == 0) "Предыдущая страница" else "Предыдущая реплика",
                        label = if (!isSide && stepIndex == 0 && pageIndex > 0) "Стр." else null,
                        isLeading = true,
                        emphasized = false,
                        enabled = !isFirstOverall,
                        onClick = onPrev,
                        modifier = Modifier.weight(1f)
                    )
                    FocusStepButton(
                        icon = R.drawable.ic_arrow_forward,
                        description = if (isLastBubbleOnPage) "Следующая страница" else "Следующая реплика",
                        label = if (!isSide && isLastBubbleOnPage && pageIndex < totalPages - 1) "Стр." else null,
                        isLeading = false,
                        emphasized = !isLastOverall,
                        enabled = !isLastOverall,
                        onClick = onNext,
                        modifier = Modifier.weight(if (isSide) 1.35f else 1.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun FocusToolButton(
    icon: Int,
    description: String,
    active: Boolean,
    compact: Boolean,
    label: String? = null,
    onClick: () -> Unit
) {
    val bg by animateColorAsState(
        targetValue = if (active) C.primaryContainer else C.surfaceContainerHighest,
        label = "toolBg"
    )
    val fg = if (active) C.onPrimaryContainer else C.onSurfaceVariant
    val buttonHeight = if (compact) 30.dp else 32.dp
    Row(
        modifier = Modifier
            .height(buttonHeight)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = if (label != null) 9.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Symbol(icon, if (label == null) description else null, size = 16, color = fg)
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun FocusStepButton(
    icon: Int,
    description: String,
    label: String?,
    isLeading: Boolean,
    emphasized: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) 0.95f else 1f, spring(stiffness = 650f), label = "stepScale")
    val shape = if (isLeading) {
        RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp, topEnd = 4.dp, bottomEnd = 4.dp)
    } else {
        RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 14.dp, bottomEnd = 14.dp)
    }
    val bg = if (emphasized) C.primaryContainer else C.surfaceContainerHighest
    val fg = if (emphasized) C.onPrimaryContainer else C.onSurface

    Row(
        modifier = modifier
            .scale(scale)
            .alpha(if (enabled) 1f else 0.38f)
            .height(38.dp)
            .clip(shape)
            .background(bg)
            .clickable(
                interactionSource = src,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (isLeading) {
            Symbol(icon, if (label == null) description else null, size = 18, color = fg)
            if (label != null) {
                Spacer(Modifier.width(4.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
            }
        } else {
            if (label != null) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
                Spacer(Modifier.width(4.dp))
            }
            Symbol(icon, if (label == null) description else null, size = 18, color = fg)
        }
    }
}
