package com.flick.sender.net

import io.ktor.client.plugins.websocket.WebSocketException

/**
 * The TV answered the WebSocket upgrade with 404: it has no such route. Ktor 3.4 reports a
 * refused upgrade only as this exception's message, naming the status last, with no typed
 * status; `UpgradeRefusalTest` pins the wording against a real server.
 */
internal fun WebSocketException.refusedAsNotFound(): Boolean = message?.trimEnd()?.endsWith(" 404") == true
