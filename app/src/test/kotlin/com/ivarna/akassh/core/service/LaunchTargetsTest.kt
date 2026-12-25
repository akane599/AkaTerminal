package com.ivarna.akassh.core.service

import com.ivarna.akassh.core.service.LaunchTargets.Page
import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchTargetsTest {

    @Test
    fun `known pages are opened`() {
        assertEquals(Page.TERMINAL, LaunchTargets.pageFor(LaunchTargets.PAGE_TERMINAL))
        assertEquals(Page.HOSTS, LaunchTargets.pageFor(LaunchTargets.PAGE_HOSTS))
        assertEquals(Page.TUNNELS, LaunchTargets.pageFor(LaunchTargets.PAGE_TUNNELS))
    }

    @Test
    fun `a plain launch and unknown pages go nowhere`() {
        for (page in listOf(null, "", "settings", "TERMINAL")) assertEquals(Page.NONE, LaunchTargets.pageFor(page))
    }
}
