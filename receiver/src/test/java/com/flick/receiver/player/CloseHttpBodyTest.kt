package com.flick.receiver.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class CloseHttpBodyTest {
    private val events = mutableListOf<String>()

    private inner class FakeConnection : HttpURLConnection(URL("http://192.0.2.1:8080/m/x")) {
        override fun disconnect() { events += "disconnect" }
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
    }

    /** Fails its close once the socket is gone, as OkHttp's discard does. */
    private inner class FakeBody(private val connection: () -> Boolean) : InputStream() {
        override fun read(): Int = 0
        override fun close() {
            events += "close"
            if (connection()) throw IOException("socket closed")
        }
    }

    private fun disconnected() = "disconnect" in events

    @Test fun partiallyReadBodyDisconnectsFirstAndDoesNotThrow() {
        closeHttpBody(FakeBody(::disconnected), FakeConnection(), bodyFullyRead = false)
        assertEquals(listOf("disconnect", "close"), events)
    }

    @Test fun fullyReadBodyClosesCleanlyBeforeDisconnecting() {
        closeHttpBody(FakeBody(::disconnected), FakeConnection(), bodyFullyRead = true)
        assertEquals(listOf("close", "disconnect"), events)
    }

    @Test fun fullyReadBodyStillDisconnectsWhenItsCloseFails() {
        val failing = object : InputStream() {
            override fun read(): Int = 0
            override fun close() { events += "close"; throw IOException("boom") }
        }
        try {
            closeHttpBody(failing, FakeConnection(), bodyFullyRead = true)
            fail("a clean close's failure is still reported")
        } catch (_: IOException) {
            assertTrue(disconnected())
        }
    }

    @Test fun nothingOpenIsANoOp() {
        closeHttpBody(null, null, bodyFullyRead = false)
        assertTrue(events.isEmpty())
    }
}
