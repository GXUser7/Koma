package app.koma.reader.ui

import app.koma.reader.ml.SpeechBubble
import org.junit.Assert.*
import org.junit.Test

class FocusCameraTest {
    private val phoneW = 1080f
    private val phoneH = 2400f
    private val pageW = 1000f
    private val pageH = 1430f

    private fun bubble(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        id: Int = 0
    ) = SpeechBubble(
        id = id,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        color = -1,
        original = "テスト",
        ru = "Привет!"
    )

    private fun assertBubbleInsideArtZone(transform: FocusCameraTransform, tolerancePx: Float = 1.5f) {
        val rect = transform.bubbleScreenRect
        assertNotNull("Expected projected bubble rect", rect)
        rect!!
        val zone = transform.artZone
        assertTrue(
            "Bubble left (${rect.left}) must stay >= artZone.left (${zone.left})",
            rect.left >= zone.left - tolerancePx
        )
        assertTrue(
            "Bubble right (${rect.right}) must stay <= artZone.right (${zone.right})",
            rect.right <= zone.right + tolerancePx
        )
        assertTrue(
            "Bubble top (${rect.top}) must stay >= artZone.top (${zone.top})",
            rect.top >= zone.top - tolerancePx
        )
        assertTrue(
            "Bubble bottom (${rect.bottom}) must stay <= artZone.bottom (${zone.bottom})",
            rect.bottom <= zone.bottom + tolerancePx
        )
    }

    @Test
    fun leftBubbleDocksCardOnRightAndFramesInsideLeftArtZone() {
        val leftBubble = bubble(left = 0.08f, top = 0.18f, right = 0.30f, bottom = 0.38f)
        val t = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, leftBubble, FocusLayoutMode.SIDE_AUTO)

        assertEquals(FocusDockSide.RIGHT, t.dockSide)
        assertEquals(0f, t.artZone.left, 0.5f)
        assertEquals(phoneW * FocusCameraMath.SIDE_ART_FRACTION, t.artZone.right, 0.5f)
        assertTrue("Scale ${t.scale} out of bounds", t.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
        assertBubbleInsideArtZone(t)
    }

    @Test
    fun rightBubbleDocksCardOnLeftAndFramesInsideRightArtZone() {
        val rightBubble = bubble(left = 0.70f, top = 0.22f, right = 0.92f, bottom = 0.44f)
        val t = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, rightBubble, FocusLayoutMode.SIDE_AUTO)

        assertEquals(FocusDockSide.LEFT, t.dockSide)
        assertEquals(phoneW * (1f - FocusCameraMath.SIDE_ART_FRACTION), t.artZone.left, 0.5f)
        assertEquals(phoneW, t.artZone.right, 0.5f)
        assertTrue("Scale ${t.scale} out of bounds", t.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
        assertBubbleInsideArtZone(t)
    }

    @Test
    fun edgeHuggingBubblesClampPageCleanlyWithoutBlackGaps() {
        val farLeft = bubble(left = 0.01f, top = 0.04f, right = 0.14f, bottom = 0.18f)
        val leftTransform = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, farLeft, FocusLayoutMode.SIDE_AUTO)
        assertEquals(FocusDockSide.RIGHT, leftTransform.dockSide)
        assertBubbleInsideArtZone(leftTransform)
        val base = FocusCameraMath.basePageRect(pageW, pageH, phoneW, phoneH)
        val pageLeftOnScreen = phoneW * 0.5f - (base.width * leftTransform.scale) * 0.5f + leftTransform.offsetX
        assertTrue("Page left ($pageLeftOnScreen) must not float right of artZone.left", pageLeftOnScreen <= 0.5f)

        val farRight = bubble(left = 0.86f, top = 0.78f, right = 0.99f, bottom = 0.95f)
        val rightTransform = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, farRight, FocusLayoutMode.SIDE_AUTO)
        assertEquals(FocusDockSide.LEFT, rightTransform.dockSide)
        assertBubbleInsideArtZone(rightTransform)
        val pageRightOnScreen = phoneW * 0.5f + (base.width * rightTransform.scale) * 0.5f + rightTransform.offsetX
        assertTrue("Page right ($pageRightOnScreen) must not pull left of viewport right", pageRightOnScreen >= phoneW - 0.5f)
    }

    @Test
    fun wideCenteredBubbleDodgesVerticallyInSideAuto() {
        val wideUpper = bubble(left = 0.16f, top = 0.15f, right = 0.84f, bottom = 0.34f)
        val upperTransform = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, wideUpper, FocusLayoutMode.SIDE_AUTO)
        assertEquals(FocusDockSide.BOTTOM, upperTransform.dockSide)
        assertTrue(upperTransform.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
        assertBubbleInsideArtZone(upperTransform)

        val wideLower = bubble(left = 0.18f, top = 0.68f, right = 0.82f, bottom = 0.86f)
        val lowerTransform = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, wideLower, FocusLayoutMode.SIDE_AUTO)
        assertEquals(FocusDockSide.TOP, lowerTransform.dockSide)
        assertTrue(lowerTransform.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
        assertBubbleInsideArtZone(lowerTransform)
    }

    @Test
    fun bottomModeFramesInUpperZoneWithAdaptiveZoom() {
        val smallBubble = bubble(left = 0.76f, top = 0.12f, right = 0.88f, bottom = 0.24f)
        val largeBubble = bubble(left = 0.12f, top = 0.52f, right = 0.52f, bottom = 0.78f)

        val smallT = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, smallBubble, FocusLayoutMode.BOTTOM)
        val largeT = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, largeBubble, FocusLayoutMode.BOTTOM)

        assertEquals(FocusDockSide.BOTTOM, smallT.dockSide)
        assertEquals(FocusDockSide.BOTTOM, largeT.dockSide)
        assertEquals(phoneH * FocusCameraMath.BOTTOM_ART_FRACTION, smallT.artZone.bottom, 0.5f)
        assertTrue("Small bubble zoom (${smallT.scale}) should be within Cinema range", smallT.scale in 1.55f..2.30f)
        assertTrue("Large bubble zoom (${largeT.scale}) should be within Cinema range", largeT.scale in 1.55f..2.30f)
        assertTrue("Smaller bubble (${smallT.scale}) should zoom closer than larger bubble (${largeT.scale})", smallT.scale > largeT.scale)
        assertBubbleInsideArtZone(smallT)
        assertBubbleInsideArtZone(largeT)
    }

    @Test
    fun zoomRemainsBoundedAcrossExtremeBubblesAndViewports() {
        val cases = listOf(
            Triple(bubble(0.45f, 0.45f, 0.47f, 0.47f), phoneW, phoneH), // tiny bubble on phone
            Triple(bubble(0.05f, 0.10f, 0.95f, 0.85f), phoneW, phoneH), // massive full-panel bubble
            Triple(bubble(0.10f, 0.20f, 0.30f, 0.40f), 2200f, 1200f),   // landscape tablet
            Triple(bubble(0.70f, 0.60f, 0.92f, 0.88f), 2600f, 1200f)    // ultra-wide tablet
        )
        for (mode in FocusLayoutMode.entries) {
            for ((b, vw, vh) in cases) {
                val t = FocusCameraMath.compute(pageW, pageH, vw, vh, b, mode)
                assertTrue("Scale ${t.scale} out of 1.35..2.50", t.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
                assertTrue("offsetX must be finite", t.offsetX.isFinite())
                assertTrue("offsetY must be finite", t.offsetY.isFinite())
                assertNotEquals(FocusDockSide.NONE, t.dockSide)
            }
        }
    }

    @Test
    fun emptyPageAndOverviewReturnCleanFullPageScaleOne() {
        val noBubble = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, null, FocusLayoutMode.SIDE_AUTO)
        assertEquals(1f, noBubble.scale, 1e-4f)
        assertEquals(0f, noBubble.offsetX, 1e-4f)
        assertEquals(0f, noBubble.offsetY, 1e-4f)
        assertEquals(FocusDockSide.NONE, noBubble.dockSide)
        assertNull(noBubble.bubbleScreenRect)

        val b = bubble(0.70f, 0.20f, 0.90f, 0.40f)
        val overview = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, b, FocusLayoutMode.SIDE_AUTO, overview = true)
        assertEquals(1f, overview.scale, 1e-4f)
        assertEquals(0f, overview.offsetX, 1e-4f)
        assertEquals(0f, overview.offsetY, 1e-4f)
        assertEquals(FocusDockSide.NONE, overview.dockSide)
        assertNotNull(overview.bubbleScreenRect)
    }

    @Test
    fun malformedDimensionsAndReversedBubbleCoordsDoNotCrash() {
        val inverted = bubble(left = 1.2f, top = 0.9f, right = -0.1f, bottom = 0.1f)
        val t = FocusCameraMath.compute(pageW, pageH, phoneW, phoneH, inverted, FocusLayoutMode.SIDE_AUTO)
        assertTrue(t.scale in FocusCameraMath.MIN_ZOOM..FocusCameraMath.MAX_ZOOM)
        assertTrue(t.offsetX.isFinite() && t.offsetY.isFinite())

        val zeroView = FocusCameraMath.compute(pageW, pageH, 0f, 0f, inverted, FocusLayoutMode.SIDE_AUTO)
        assertEquals(1f, zeroView.scale, 1e-4f)
        assertEquals(FocusDockSide.NONE, zeroView.dockSide)
    }

    @Test
    fun stepNavigationHandlesBubbleAndPageBoundaries() {
        // Normal bubble stepping on middle page (page 1 of 3, 3 bubbles)
        assertEquals(FocusStepResult.Bubble(1), FocusCameraMath.step(0, 3, 1, 3, forward = true))
        assertEquals(FocusStepResult.Bubble(2), FocusCameraMath.step(1, 3, 1, 3, forward = true))
        assertEquals(FocusStepResult.NextPage, FocusCameraMath.step(2, 3, 1, 3, forward = true))
        assertEquals(FocusStepResult.Bubble(1), FocusCameraMath.step(2, 3, 1, 3, forward = false))
        assertEquals(FocusStepResult.PrevPage, FocusCameraMath.step(0, 3, 1, 3, forward = false))

        // Hard chapter ends
        assertEquals(FocusStepResult.Stay, FocusCameraMath.step(0, 3, 0, 3, forward = false))
        assertEquals(FocusStepResult.Stay, FocusCameraMath.step(2, 3, 2, 3, forward = true))

        // 0-bubble art page jumps directly between pages
        assertEquals(FocusStepResult.NextPage, FocusCameraMath.step(-1, 0, 0, 3, forward = true))
        assertEquals(FocusStepResult.Stay, FocusCameraMath.step(-1, 0, 0, 3, forward = false))
        assertEquals(FocusStepResult.PrevPage, FocusCameraMath.step(-1, 0, 2, 3, forward = false))
        assertEquals(FocusStepResult.Stay, FocusCameraMath.step(-1, 0, 2, 3, forward = true))
    }
}
