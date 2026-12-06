package com.flick.receiver.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Sends frames where only the newest matters, through one writer that holds at most one
 * frame waiting behind the one being sent.
 *
 * A send to a phone that stopped reading suspends for as long as TCP takes to give up, and the
 * `state` feed produces up to ten frames a second while that lasts. Queued one coroutine per
 * frame, as every other frame is, they would pile up without bound behind a dead socket; here
 * a newer frame replaces the waiting one instead. Only for frames that each restate the whole
 * of something: an ack or an error replaced this way would be lost.
 *
 * [close] lets the writer finish what it holds and end. Cancelling [scope] ends it at once.
 */
internal class LatestFrameSender(scope: CoroutineScope, private val send: suspend (String) -> Unit) {

    private val slot = Channel<String>(Channel.CONFLATED)

    init {
        scope.launch { for (frame in slot) send(frame) }
    }

    /** Never suspends; replaces any frame still waiting. */
    fun offer(frame: String) {
        slot.trySend(frame)
    }

    fun close() {
        slot.close()
    }
}
