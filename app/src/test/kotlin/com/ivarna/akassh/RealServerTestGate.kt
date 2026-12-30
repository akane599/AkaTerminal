package com.ivarna.akassh

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Prerequisite gate for real-server integration tests (`sshd`, `sftp-server`, `mosh-server`).
 *
 * Fails hard with [AssertionError] when `CI=true` or `-Dakassh.requireRealServerTests=true`, and
 * skips via JUnit assumption on local developer machines when the prerequisite daemon is absent.
 */
object RealServerTestGate {
    const val REQUIRE_REAL_SERVER_PROP = "akassh.requireRealServerTests"

    fun require(available: Boolean, message: String) = require(
        available = available,
        message = message,
        ciEnv = System.getenv("CI"),
        requireProp = System.getProperty(REQUIRE_REAL_SERVER_PROP),
    )

    internal fun require(
        available: Boolean,
        message: String,
        ciEnv: String?,
        requireProp: String?,
    ) {
        val strict = ciEnv.equals("true", ignoreCase = true) ||
            requireProp.equals("true", ignoreCase = true)
        if (strict) {
            assertTrue(message, available)
        } else {
            assumeTrue(message, available)
        }
    }
}
