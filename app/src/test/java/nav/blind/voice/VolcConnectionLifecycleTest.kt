package nav.blind.voice

import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VolcConnectionLifecycleTest {

    private class FakeWebSocket : WebSocket {
        override fun request(): Request = Request.Builder().url("https://example.test").build()

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean = true

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class Harness {
        var starts = 0
        var stops = 0
        var startSucceeds = true

        val lifecycle = VolcConnectionLifecycle(
            onCaptureStart = {
                if (startSucceeds) starts++
                startSucceeds
            },
            onCaptureStop = { stops++ }
        )

        fun openAndStart(webSocket: WebSocket): Boolean {
            val token = lifecycle.onOpen(webSocket) ?: return false
            return lifecycle.startCapture(token)
        }
    }

    @Test
    fun lateOnOpenAfterStopDoesNotRestartCapture() {
        val harness = Harness()
        val ws = FakeWebSocket()
        val token = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(token, ws))
        assertTrue(harness.openAndStart(ws))

        assertSame(ws, harness.lifecycle.stop()?.socket)
        assertNull(harness.lifecycle.onOpen(ws))
        assertFalse(harness.openAndStart(ws))

        assertEquals(1, harness.starts)
        assertEquals(1, harness.stops)
    }

    @Test
    fun staleOnOpenCannotStartCaptureInNewSession() {
        val harness = Harness()
        val oldWs = FakeWebSocket()
        val newWs = FakeWebSocket()

        val oldToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(oldToken, oldWs))
        assertTrue(harness.openAndStart(oldWs))
        harness.lifecycle.stop()

        val newToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(newToken, newWs))
        assertFalse(harness.openAndStart(oldWs))
        assertEquals(1, harness.starts)

        assertTrue(harness.openAndStart(newWs))
        harness.lifecycle.stop()

        assertEquals(2, harness.starts)
        assertEquals(2, harness.stops)
    }

    @Test
    fun stopBeforeOpenDoesNotEmitCaptureStop_andRestartCanStartAgain() {
        val harness = Harness()
        val firstWs = FakeWebSocket()
        val secondWs = FakeWebSocket()

        val firstToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(firstToken, firstWs))
        assertSame(firstWs, harness.lifecycle.stop()?.socket)
        assertEquals(0, harness.starts)
        assertEquals(0, harness.stops)

        val secondToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(secondToken, secondWs))
        assertTrue(harness.openAndStart(secondWs))
        assertSame(secondWs, harness.lifecycle.stop()?.socket)

        assertEquals(1, harness.starts)
        assertEquals(1, harness.stops)
    }

    @Test
    fun duplicateOpenCallbackStartsCaptureOnce() {
        val harness = Harness()
        val ws = FakeWebSocket()
        val token = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(token, ws))

        assertTrue(harness.openAndStart(ws))
        assertFalse(harness.openAndStart(ws))

        assertEquals(1, harness.starts)
        assertEquals(0, harness.stops)
    }

    @Test
    fun failedCaptureStartDoesNotEmitCaptureStop() {
        val harness = Harness()
        val ws = FakeWebSocket()
        val token = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(token, ws))
        harness.startSucceeds = false

        assertFalse(harness.openAndStart(ws))
        harness.lifecycle.stop()

        assertEquals(0, harness.starts)
        assertEquals(0, harness.stops)
    }

    @Test
    fun lateSocketAttachmentIsRejected() {
        val harness = Harness()
        val oldToken = harness.lifecycle.begin()!!
        harness.lifecycle.stop()

        val newToken = harness.lifecycle.begin()!!
        assertFalse(harness.lifecycle.attach(oldToken, FakeWebSocket()))
        assertTrue(harness.lifecycle.attach(newToken, FakeWebSocket()))
    }

    @Test
    fun staleFailureCannotStopNewSession() {
        val harness = Harness()
        val oldWs = FakeWebSocket()
        val newWs = FakeWebSocket()

        val oldToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(oldToken, oldWs))
        assertTrue(harness.openAndStart(oldWs))
        harness.lifecycle.stop()

        val newToken = harness.lifecycle.begin()!!
        assertTrue(harness.lifecycle.attach(newToken, newWs))
        assertTrue(harness.openAndStart(newWs))

        assertNull(harness.lifecycle.stopIfCurrent(oldWs))
        assertNull(harness.lifecycle.stopIfToken(oldToken))
        assertTrue(harness.lifecycle.isCurrent(newWs))
        assertSame(newWs, harness.lifecycle.stopIfCurrent(newWs)?.socket)

        assertEquals(2, harness.starts)
        assertEquals(2, harness.stops)
    }
}
