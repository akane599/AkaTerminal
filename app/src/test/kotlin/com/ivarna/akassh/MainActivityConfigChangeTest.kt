package com.ivarna.akassh

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** A new activity would drop the selection, the scrollback position and the open dialogs of the terminal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityConfigChangeTest {

    @get:Rule
    val runtimeReset = AppRuntimeResetRule(afterReset = { ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS) })

    private fun assertKeepsTheActivity(change: Configuration.() -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val before = controller.get()
            controller.configurationChange(Configuration(app.resources.configuration).apply(change))
            ShadowLooper.idleMainLooper()
            assertSame("The activity was recreated", before, controller.get())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun rotation_keepsTheActivity() = assertKeepsTheActivity {
        orientation = Configuration.ORIENTATION_LANDSCAPE
    }

    @Test
    fun keyboardAttach_keepsTheActivity() = assertKeepsTheActivity {
        keyboard = Configuration.KEYBOARD_QWERTY
        hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO
    }

    @Test
    fun trackballAttach_keepsTheActivity() = assertKeepsTheActivity {
        navigation = Configuration.NAVIGATION_TRACKBALL
    }

    @Test
    fun nightMode_keepsTheActivity() = assertKeepsTheActivity {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
    }
}
