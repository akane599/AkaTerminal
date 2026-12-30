package com.ivarna.akassh.core.power

import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.utils.MoshBackgroundMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerAndNetworkMonitorTest {

    private val calls = mutableListOf<String>()
    private var mode = MoshBackgroundMode.ECO
    private var isWakeLockHeld = false
    private val monitor = PowerAndNetworkMonitor(
        { mode },
        { isWakeLockHeld },
        object : PowerAndNetworkMonitor.Listener {
            override fun onPolicyChanged(isInBackground: Boolean, moshPowerState: MoshPowerState) {
                calls += "$moshPowerState background=$isInBackground"
            }

            override fun onForegroundReturn() {
                calls += "return"
            }

            override fun onNetworkChanged() = error("Not driven here")
            override fun onNetworkLost() = error("Not driven here")
        },
    )

    private fun takeCalls() = calls.toList().also { calls.clear() }

    @Test
    fun `turning the screen off over the visible app and on again is a trip to the background`() {
        monitor.setAppForeground(true)
        assertEquals(listOf("FOREGROUND background=false", "return"), takeCalls())
        assertTrue(monitor.isEffectivelyForeground.value)

        monitor.setScreenOn(false)
        assertEquals(listOf("BACKGROUND_ECO background=true"), takeCalls())
        assertFalse(monitor.isEffectivelyForeground.value)

        // The activity stops a moment later, which changes nothing any more.
        monitor.setAppForeground(false)
        monitor.setScreenOn(true)
        assertEquals(emptyList<String>(), takeCalls())

        monitor.setAppForeground(true)
        assertEquals(listOf("FOREGROUND background=false", "return"), takeCalls())
    }

    @Test
    fun `changed preferences are applied at once, without counting as a return`() {
        monitor.setAppForeground(false)
        takeCalls()

        mode = MoshBackgroundMode.ALWAYS_ACTIVE
        monitor.reapplyPreferences()
        assertEquals(listOf("BACKGROUND_ALWAYS background=true"), takeCalls())

        monitor.setAppForeground(true)
        takeCalls()
        // The Mosh state stays the same, but the SSH keepalive may have changed.
        monitor.reapplyPreferences()
        assertEquals(listOf("FOREGROUND background=false"), takeCalls())
    }

    @Test
    fun `a held wake lock is taken into account on the way to the background`() {
        monitor.setAppForeground(true)
        takeCalls()

        isWakeLockHeld = true
        monitor.setScreenOn(false)
        assertEquals(listOf("BACKGROUND_ALWAYS background=true"), takeCalls())
    }

    @Test
    fun `the first network and its first addresses are the baseline`() {
        val tracker = DefaultNetworkTracker()
        assertFalse(tracker.onAvailable("wifi"))
        assertFalse(tracker.onLinkChanged("wifi", "10.0.0.2"))
        assertFalse(tracker.onLinkChanged("wifi", "10.0.0.2"))
    }

    @Test
    fun `another network or another address is one change each`() {
        val tracker = DefaultNetworkTracker()
        tracker.onAvailable("wifi")
        tracker.onLinkChanged("wifi", "10.0.0.2")

        assertTrue(tracker.onLinkChanged("wifi", "10.0.0.3"))
        assertTrue(tracker.onAvailable("mobile"))
        assertFalse(tracker.onLinkChanged("mobile", "100.64.0.1"))
        // Late news of the network that was left.
        assertFalse(tracker.onLinkChanged("wifi", "10.0.0.4"))
        assertFalse(tracker.onLost("wifi"))
    }

    @Test
    fun `losing the network and getting it back are changes`() {
        val tracker = DefaultNetworkTracker()
        tracker.onAvailable("wifi")
        assertTrue(tracker.onLost("wifi"))
        assertFalse(tracker.onLost("wifi"))
        assertTrue(tracker.onAvailable("wifi"))
    }
}
