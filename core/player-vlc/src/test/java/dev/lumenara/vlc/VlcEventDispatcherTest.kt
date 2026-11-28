package dev.lumenara.vlc

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class VlcEventDispatcherTest {
    private class Fixture {
        val main = Thread.currentThread()
        val queue = LinkedBlockingQueue<() -> Unit>()
        val dispatcher = VlcEventDispatcher<String>(
            postToMain = { queue.add(it) },
            checkMain = { check(Thread.currentThread() === main) { "Expected Main" } },
        )
        fun drain() { while (true) (queue.poll() ?: return).invoke() }
    }

    @Test fun nativeThreadCannotMutateUiBeforeMainDispatch() {
        val f = Fixture()
        val handled = mutableListOf<String>()
        val listener = checkNotNull(f.dispatcher.replace {
            assertSame(f.main, Thread.currentThread())
            handled += it
        })
        val native = Executors.newSingleThreadExecutor()
        try {
            native.submit { listener("Playing"); listener("Vout") }.get(2, TimeUnit.SECONDS)
            assertTrue("Native callback must only enqueue", handled.isEmpty())
            f.drain()
            assertEquals(listOf("Playing", "Vout"), handled)
        } finally { native.shutdownNow() }
    }

    @Test fun synchronousAttachCallbackIsDeferredPastCurrentLayout() {
        val f = Fixture()
        var measuring = true
        var handled = false
        val listener = checkNotNull(f.dispatcher.replace {
            assertFalse("Do not reenter layout from attachViews", measuring)
            handled = true
        })
        listener("Vout")
        assertFalse(handled)
        measuring = false
        f.drain()
        assertTrue(handled)
    }

    @Test fun replacedInputRejectsBothQueuedAndLateOldCallbacks() {
        val f = Fixture()
        val handled = mutableListOf<String>()
        val old = checkNotNull(f.dispatcher.replace { handled += "old:$it" })
        old("queued")
        val current = checkNotNull(f.dispatcher.replace { handled += "new:$it" })
        old("late")
        current("Playing")
        f.drain()
        assertEquals(listOf("new:Playing"), handled)
    }

    @Test fun homeDisposalRejectsQueuedAndLateEvents() {
        val f = Fixture()
        var keepScreenOn = false
        val old = checkNotNull(f.dispatcher.replace { keepScreenOn = true })
        old("Playing")
        assertNull(f.dispatcher.replace(null))
        old("Vout")
        f.drain()
        assertFalse("Disposed output cannot become awake again", keepScreenOn)
    }

    @Test fun wrongDeliveryThreadFailsBeforeUiMutation() {
        var handled = false
        val f = Fixture()
        checkNotNull(f.dispatcher.replace { handled = true })("Playing")
        val native = Executors.newSingleThreadExecutor()
        try {
            val rejected = native.submit<Boolean> {
                try { f.drain(); false } catch (_: IllegalStateException) { true }
            }.get(2, TimeUnit.SECONDS)
            assertTrue("Broken Main executor must trip the thread assertion", rejected)
            assertFalse(handled)
        } finally { native.shutdownNow() }
    }

    @Test fun wrongRegistrationThreadIsRejected() {
        val f = Fixture()
        val native = Executors.newSingleThreadExecutor()
        try {
            val rejected = native.submit<Boolean> {
                try { f.dispatcher.replace(null); false } catch (_: IllegalStateException) { true }
            }.get(2, TimeUnit.SECONDS)
            assertTrue(rejected)
        } finally { native.shutdownNow() }
    }
}
