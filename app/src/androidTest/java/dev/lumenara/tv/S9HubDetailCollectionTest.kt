package dev.lumenara.tv

import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.tv.material3.Text
import dev.lumenara.design.LumenaraTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class S9HubDetailCollectionTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun closedGateDoesNoWorkAndQueryChangesRetainDetailsUntilTheirReplacement() {
        val factories = AtomicInteger()
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val first = MutableSharedFlow<String>(replay = 1)
        val second = MutableSharedFlow<String>(replay = 1)
        lateinit var enabled: MutableState<Boolean>
        lateinit var query: MutableIntState
        try {
            screen.runOnUiThread {
                enabled = mutableStateOf(false)
                query = mutableIntStateOf(0)
                first.tryEmit("First programme")
                screen.activity.setContent {
                    LumenaraTheme {
                        val revision = query.intValue
                        val text by s9HubDetailState(enabled.value, "Pending", revision) {
                            factories.incrementAndGet()
                            flow {
                                starts.incrementAndGet()
                                try {
                                    (if (revision == 0) first else second).collect { emit(it) }
                                } finally {
                                    stops.incrementAndGet()
                                }
                            }
                        }
                        Text(text)
                    }
                }
            }
            screen.onNodeWithText("Pending").assertExists()
            assertEquals(0, factories.get())
            assertEquals(0, starts.get())

            screen.runOnIdle { enabled.value = true }
            screen.waitUntil(5_000) { starts.get() == 1 }
            screen.onNodeWithText("First programme").assertExists()

            // A fresh EPG query can suspend. Its existing caption must not flash blank.
            screen.runOnIdle { query.intValue = 1 }
            screen.waitUntil(5_000) { starts.get() == 2 && stops.get() == 1 }
            screen.onNodeWithText("First programme").assertExists()
            screen.runOnIdle { second.tryEmit("Second programme") }
            screen.onNodeWithText("Second programme").assertExists()

            screen.runOnIdle { enabled.value = false }
            screen.waitUntil(5_000) { stops.get() == 2 }
            screen.onNodeWithText("Pending").assertExists()
            screen.runOnIdle { second.tryEmit("While hidden") }
            screen.onNodeWithText("Pending").assertExists()
            assertEquals(2, factories.get())

            screen.runOnIdle { enabled.value = true }
            screen.waitUntil(5_000) { starts.get() == 3 }
            screen.onNodeWithText("While hidden").assertExists()
            assertEquals(3, factories.get())
        } finally {
            screen.runOnUiThread { screen.activity.setContent {} }
        }
        screen.waitUntil(5_000) { stops.get() == starts.get() }
    }
}
