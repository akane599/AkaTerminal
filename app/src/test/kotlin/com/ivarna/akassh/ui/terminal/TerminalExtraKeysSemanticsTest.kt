package com.ivarna.akassh.ui.terminal

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.ivarna.akassh.ui.theme.AkaSshTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** What a screen reader can say about the keys that stay on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w600dp-h900dp")
class TerminalExtraKeysSemanticsTest {

    private val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(
        object : ExternalResource() {
            override fun before() {
                val app = ApplicationProvider.getApplicationContext<Application>()
                Shadows.shadowOf(app.packageManager)
                    .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            }
        },
    ).around(compose)

    private val modState = TerminalModifierState()
    private var composeOpen by mutableStateOf(false)

    private fun setKeys() = compose.setContent {
        AkaSshTheme {
            TerminalExtraKeys(
                modState = modState,
                terminalView = { null },
                onOpenDrawer = {},
                onPaste = {},
                composeOpen = composeOpen,
                onToggleCompose = { composeOpen = !composeOpen },
            )
        }
    }

    private val SemanticsNodeInteraction.state: String?
        get() = fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    @Test
    fun modifierState_isInTheSemantics() {
        setKeys()
        val ctrl = compose.onNodeWithText("CTRL")
        assertEquals("Off", ctrl.state)
        ctrl.performClick()
        assertEquals("On", ctrl.state)
        compose.runOnUiThread { modState.lockCtrl() }
        compose.waitForIdle()
        assertEquals("Locked", ctrl.state)

        val config = ctrl.fetchSemanticsNode().config
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        assertEquals("Lock", config.getOrNull(SemanticsActions.OnLongClick)?.label)
        assertEquals("Off", compose.onNodeWithText("ALT").state)
    }

    @Test
    fun fnAndComposeToggle_haveAStateToo() {
        setKeys()
        val fn = compose.onNodeWithText(TerminalExtraKeysLayout.label(TerminalExtraKeysLayout.FN))
        val bar = compose.onNodeWithContentDescription("Command input bar")
        assertEquals("Off", fn.state)
        assertEquals("Off", bar.state)
        fn.performScrollTo().performClick()
        bar.performClick()
        assertEquals("On", fn.state)
        assertEquals("On", bar.state)
        // A key that only sends something has no state.
        assertEquals(null, compose.onNodeWithText("HOME").state)
    }
}
