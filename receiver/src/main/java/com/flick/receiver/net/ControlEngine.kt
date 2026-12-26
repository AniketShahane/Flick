package com.flick.receiver.net

import com.flick.receiver.util.FlickLog
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.ProtocolViolationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException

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
    val config = serverConfig(applicationEnvironment { }) {
        parentCoroutineContext = FailedBindHandler
        this.module {
            install(WebSockets) {
                maxFrameSize = CONTROL_MAX_FRAME_BYTES.toLong()
                boundFrameQueues()
            }
            module()
        }
    }
    return embeddedServer(
        CIO,
        rootConfig = config,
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
    )
}

/**
 * CIO listens from a root coroutine that rethrows a failed bind after startSuspend has already
 * thrown it to the caller. Unhandled, that second copy reaches the thread's uncaught handler and
 * ends the app before ControlServer can try the next port, so a port another socket holds (47654
 * is inside Linux's ephemeral range) or an address that went away mid-relisten crashed the TV.
 * Anything else still goes to the thread's handler.
 */
private val FailedBindHandler = CoroutineExceptionHandler { _, error ->
    if (error is BindException) {
        // Off a device android.util.Log throws, and a handler that throws crashes after all.
        runCatching { FlickLog.w("bind", "listener ended after a failed bind: ${error.message}") }
    } else {
        val thread = Thread.currentThread()
        thread.uncaughtExceptionHandler.uncaughtException(thread, error)
    }
}

/**
 * A socket route on [controlEngine] whose refused frame is answered before the socket ends.
 *
 * For a frame past `maxFrameSize`, or one that breaks RFC 6455, Ktor offers its writer a
 * close of its own (1009, 1002) and fails `incoming` in the same step. A handler that lets
 * that failure escape has its socket cancelled, writer included, and the cancel can reach the
 * writer before the queued close does: the phone then sees a bare end of stream instead of
 * the code the contracts name. Waiting here for the writer, and for the session to end behind
 * it, removes that race. A phone that has stopped reading cannot take the close; past
 * [REFUSAL_CLOSE_MS] the failure escapes and the socket is cancelled, as it would have been.
 *
 * Logged here because the failure no longer reaches Ktor's own handler-failed line.
 */
internal fun Route.tvSocket(path: String, handler: suspend DefaultWebSocketServerSession.() -> Unit) {
    webSocket(path) {
        try {
            handler()
        } catch (cause: FrameTooBigException) {
            awaitRefusalClose(path, "too_big", cause)
        } catch (cause: ProtocolViolationException) {
            awaitRefusalClose(path, "protocol", cause)
        }
    }
}

private suspend fun DefaultWebSocketServerSession.awaitRefusalClose(path: String, kind: String, cause: Exception) {
    FlickLog.w("ws", "refused path=$path kind=$kind detail=${cause.message}")
    // The session's own Job, which is no ancestor of the coroutine running this handler.
    val session = this.coroutineContext.job
    withTimeoutOrNull(REFUSAL_CLOSE_MS) {
        flush()
        session.join()
    } ?: throw cause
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

/**
 * How long [tvSocket] waits for the engine's own close to be written and its session to end.
 * A healthy socket takes milliseconds; this bounds a phone that stopped reading, and is wide
 * enough that a starved writer thread is not mistaken for one.
 */
internal const val REFUSAL_CLOSE_MS = 2_000L

/** The capacity Ktor fixed before 3.2. */
private const val FRAME_QUEUE = 8
