package com.flick.receiver.net

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.websocket.WebSockets

/**
 * The one Ktor engine the TV runs, `/control` and `/library` both, built in one place so the
 * engine-level tests exercise exactly what ships.
 *
 * Not started: the caller starts it, and must stop it with [stopControlEngine].
 */
internal fun controlEngine(
    host: String,
    port: Int,
    module: Application.() -> Unit,
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    val connector = EngineConnectorBuilder()
    connector.host = host
    connector.port = port
    return embeddedServer(
        CIO,
        environment = applicationEnvironment { },
        configure = {
            connectors.add(connector)
            // Off by default, and a same-port rebind then throws EADDRINUSE while a prior
            // peer socket lingers in TIME_WAIT — which is exactly what a durable fixed port
            // does on every restart.
            reuseAddress = true
            // Ktor 3.2 on also waits up to this long for the application's own coroutines
            // when it stops, 5 s unless told; relisten after a Wi-Fi blip must not.
            shutdownGracePeriod = ENGINE_STOP_GRACE_MS
            shutdownTimeout = ENGINE_STOP_TIMEOUT_MS
        },
    ) {
        install(WebSockets) {
            maxFrameSize = CONTROL_MAX_FRAME_BYTES.toLong()
            boundFrameQueues()
        }
        module()
    }
}

/**
 * Stops an engine built by [controlEngine] without waiting on its sockets.
 *
 * From Ktor 3.2 a grace period is waited out in full whenever any connection is open, and a
 * control socket is open for as long as a phone is paired and near. Ktor 3.1.3 stopped at
 * once; a zero grace keeps that. Anything owed to a peer first — the `GOING_AWAY` close — is
 * the caller's to await before calling this, because a zero grace cancels unsent frames.
 */
internal suspend fun EmbeddedServer<*, *>.stopControlEngine() =
    stopSuspend(ENGINE_STOP_GRACE_MS, ENGINE_STOP_TIMEOUT_MS)

/**
 * Bounds the frames Ktor may hold for one socket, each way.
 *
 * Its queues are unbounded unless told otherwise (Ktor 3.2 on), so a phone that sends faster
 * than this TV reads would be read into memory without limit, and a send to a phone that
 * stopped reading would never suspend. Bounded, a full queue stops the socket being read and
 * TCP holds the phone back, and a send waits, as when Ktor fixed the capacity itself. The
 * default SUSPEND, never CLOSE: an overflow would end a healthy socket.
 */
internal fun WebSockets.WebSocketOptions.boundFrameQueues() {
    channels {
        incoming = bounded(FRAME_QUEUE)
        outgoing = bounded(FRAME_QUEUE)
    }
}

/** The largest control or library frame either side may send (control v2, library §3). */
internal const val CONTROL_MAX_FRAME_BYTES = 16 * 1024

/** See [stopControlEngine]. */
internal const val ENGINE_STOP_GRACE_MS = 0L

/** The longest a stop may take once cancelled: today's ceiling, reached only if cancellation itself stalls. */
internal const val ENGINE_STOP_TIMEOUT_MS = 800L

/**
 * How long a stop waits for the `GOING_AWAY` close it owes a live lease to be handed to the
 * socket. A healthy socket takes it in milliseconds; this bounds a peer that stopped reading.
 */
internal const val CLOSE_HANDOFF_MS = 250L

/** The capacity Ktor fixed before 3.2. */
private const val FRAME_QUEUE = 8
