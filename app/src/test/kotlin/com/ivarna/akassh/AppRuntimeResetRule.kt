package com.ivarna.akassh

import com.ivarna.akassh.core.runtime.AppRuntime
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * JUnit rule that tears down the process-wide [AppRuntime] singleton after every Robolectric test
 * so leaked `Application` references, receivers, coroutines, tunnels, SSH pools, SFTP transfers,
 * wake locks, and service state never bleed into subsequent tests.
 */
class AppRuntimeResetRule(
    private val beforeReset: () -> Unit = {},
    private val afterReset: () -> Unit = {},
) : TestWatcher() {

    override fun finished(description: Description) {
        try {
            beforeReset()
        } finally {
            try {
                AppRuntime.resetForTest()
            } finally {
                afterReset()
            }
        }
    }
}
