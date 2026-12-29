package com.ivarna.akassh.ui

import com.ivarna.akassh.ui.screens.shouldOpenDrawerFromEdgeSwipe
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DrawerEdgeZoneTest {

    @Test
    fun drawerEdgeZone_usesRtlAwareSwipeDirection() {
        val src = File("src/main/kotlin/com/ivarna/akassh/ui/screens/TerminalScreen.kt").readText()
        val edgeZone = src.substringAfter("private fun DrawerEdgeZone(").substringBefore("internal fun TerminalDrawerSheet(")
        assertFalse(
            "DrawerEdgeZone must not hardcode LTR swipe direction (last.position.x - down.position.x)",
            edgeZone.contains("last.position.x - down.position.x > EDGE_OPEN_DISTANCE.toPx()"),
        )
        assertTrue(
            "DrawerEdgeZone must accept and key pointerInput on rtl",
            edgeZone.contains("rtl: Boolean") && edgeZone.contains("pointerInput(drawerState, rtl)"),
        )
    }

    @Test
    fun ltrEdgeSwipe_opensOnRightwardDragPastThreshold() {
        assertTrue(shouldOpenDrawerFromEdgeSwipe(downX = 10f, lastX = 120f, thresholdPx = 96f, rtl = false))
        assertFalse(shouldOpenDrawerFromEdgeSwipe(downX = 10f, lastX = 106f, thresholdPx = 96f, rtl = false))
        assertFalse(shouldOpenDrawerFromEdgeSwipe(downX = 120f, lastX = 10f, thresholdPx = 96f, rtl = false))
    }

    @Test
    fun rtlEdgeSwipe_opensOnLeftwardDragPastThreshold() {
        assertTrue(shouldOpenDrawerFromEdgeSwipe(downX = 120f, lastX = 10f, thresholdPx = 96f, rtl = true))
        assertFalse(shouldOpenDrawerFromEdgeSwipe(downX = 120f, lastX = 24f, thresholdPx = 96f, rtl = true))
        assertFalse(shouldOpenDrawerFromEdgeSwipe(downX = 10f, lastX = 120f, thresholdPx = 96f, rtl = true))
    }
}
