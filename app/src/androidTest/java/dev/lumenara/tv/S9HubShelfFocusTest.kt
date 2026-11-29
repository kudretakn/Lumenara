package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import dev.lumenara.design.LumenaraTheme
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class S9HubShelfFocusTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun mountedClickDoesNotRestoreButSavedReturnDoesAndFocusBoundsStayFixed() {
        lateinit var home: MutableState<Boolean>
        val clicks = AtomicInteger()
        try {
            screen.runOnUiThread {
                home = mutableStateOf(true)
                screen.activity.setContent {
                    LumenaraTheme {
                        val saved = rememberSaveableStateHolder()
                        if (home.value) saved.SaveableStateProvider("s9-home") {
                            Row {
                                HubShelfTile(Wp17PosterCard("first", "First", "", ""),
                                    { clicks.incrementAndGet(); Unit }, {},
                                    Modifier.width(150.dp).testTag("s9-first")) { Text("First") }
                                HubShelfTile(Wp17PosterCard("second", "Second", "", ""), {}, {},
                                    Modifier.width(150.dp).testTag("s9-second")) { Text("Second") }
                            }
                        } else Text("Away")
                    }
                }
            }
            val bounds = screen.onNodeWithTag("s9-first").fetchSemanticsNode().boundsInRoot
            screen.onNodeWithTag("s9-first").performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus("s9-first")
            screen.waitForIdle()
            assertEquals(bounds, screen.onNodeWithTag("s9-first").fetchSemanticsNode().boundsInRoot)
            screen.ok()
            screen.runOnIdle { assertEquals(1, clicks.get()) }
            screen.onNodeWithTag("s9-second").performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus("s9-second")
            screen.waitForIdle()
            screen.onNodeWithTag("s9-second").assertIsFocused()
            assertEquals(bounds, screen.onNodeWithTag("s9-first").fetchSemanticsNode().boundsInRoot)

            screen.runOnIdle { home.value = false }
            screen.onNodeWithText("Away").assertExists()
            screen.runOnIdle { home.value = true }
            awaitFocus("s9-first")
            screen.waitForIdle()
            assertEquals(bounds, screen.onNodeWithTag("s9-first").fetchSemanticsNode().boundsInRoot)
            assertEquals(1, clicks.get())
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
    }

    private fun awaitFocus(tag: String) {
        screen.waitUntil(5_000) {
            screen.onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
