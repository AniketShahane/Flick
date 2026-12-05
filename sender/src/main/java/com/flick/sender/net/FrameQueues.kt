package com.flick.sender.net

import io.ktor.client.plugins.websocket.WebSockets

/**
 * Bounds the frames Ktor may hold for one socket, each way.
 *
 * Its queues are unbounded unless told otherwise (Ktor 3.2 on), so a TV that sends faster
 * than this app reads would be taken off the wire and held in memory without limit. Bounded,
 * a full queue stops the socket being read and TCP holds the TV back, as it did when Ktor
 * fixed the capacity itself. The default SUSPEND, never CLOSE: an overflow exception is not
 * a transport failure and would be rethrown as a bug.
 */
internal fun WebSockets.Config.boundFrameQueues() {
    channels {
        incoming = bounded(FRAME_QUEUE)
        outgoing = bounded(FRAME_QUEUE)
    }
}

/** The capacity Ktor fixed before 3.2. */
private const val FRAME_QUEUE = 8
