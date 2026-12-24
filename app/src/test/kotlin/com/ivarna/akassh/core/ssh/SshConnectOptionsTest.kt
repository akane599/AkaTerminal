package com.ivarna.akassh.core.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

class SshConnectOptionsTest {

    @Test
    fun defaults_keepAliveOnlyInTheForeground() {
        assertEquals(45, SshConnectOptions().effectiveKeepAliveSeconds(null))
        assertEquals(0, SshConnectOptions(isInBackground = true).effectiveKeepAliveSeconds(null))
    }

    @Test
    fun hostOverride_winsInTheForeground() {
        val options = SshConnectOptions(foregroundKeepAliveSeconds = 30)

        assertEquals(10, options.effectiveKeepAliveSeconds(10))
        assertEquals(0, options.effectiveKeepAliveSeconds(0))
        assertEquals(30, options.effectiveKeepAliveSeconds(null))
    }

    @Test
    fun hostOverride_doesNotCostBatteryInTheBackground() {
        assertEquals(0, SshConnectOptions(isInBackground = true).effectiveKeepAliveSeconds(10))
        assertEquals(
            300,
            SshConnectOptions(isInBackground = true, backgroundKeepAliveSeconds = 300).effectiveKeepAliveSeconds(10),
        )
    }

    @Test
    fun negativeValues_turnItOff() {
        assertEquals(0, SshConnectOptions(foregroundKeepAliveSeconds = -1).effectiveKeepAliveSeconds(null))
        assertEquals(0, SshConnectOptions().effectiveKeepAliveSeconds(-5))
        assertEquals(
            0,
            SshConnectOptions(isInBackground = true, backgroundKeepAliveSeconds = -1).effectiveKeepAliveSeconds(null),
        )
    }
}
