package com.flick.sender.tvsetup

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.ArrayDeque

/** What a scan of one host found. */
class PortScanResult(
    /** Ports that accepted a connection, in the order found. */
    val open: List<Int>,
    /** The host answered at least one probe, open or refused: it is there and reachable. */
    val answered: Boolean,
    /** The scan was cut short. */
    val cancelled: Boolean,
)

/**
 * Finds the TCP ports a TV listens on. Wireless debugging's pairing and connect ports are chosen
 * by the TV's kernel, and the mDNS records that name them do not reach every phone, so setup
 * looks for them itself. A probe is a bare connect and close, which adbd's pairing server and
 * its connect port both shrug off.
 */
internal object AdbPortScan {
    /** Linux's default local port range first, where both ports almost always are; then the rest. */
    val DEFAULT_RANGES: List<IntRange> = listOf(32768..60999, 1024..32767, 61000..65535)

    const val MAX_IN_FLIGHT = 384
    const val CONNECT_TIMEOUT_MS = 900L

    /** A probe unanswered in the first pass gets one more, in case its SYN was lost. */
    private const val RETRY_TIMEOUT_MS = 1_500L
    private const val RETRY_LIMIT = 2_048

    /**
     * Probes [ranges] on [host] in order; [onOpen] hears each open port as it is found, on the
     * calling thread. Blocking. [prepare] sees every socket before it connects.
     */
    fun scan(
        host: String,
        ranges: List<IntRange> = DEFAULT_RANGES,
        maxInFlight: Int = MAX_IN_FLIGHT,
        connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
        prepare: (SocketChannel) -> Unit = {},
        cancelled: () -> Boolean = { false },
        onOpen: (Int) -> Unit,
    ): PortScanResult {
        val address = InetAddress.getByName(host)
        val open = ArrayList<Int>()
        val pass = Pass(address, maxInFlight, prepare, cancelled) { port ->
            open += port
            onOpen(port)
        }
        val unanswered = pass.run(ranges.asSequence().flatMap { it.asSequence() }.iterator(), connectTimeoutMs)
        // A host that answers nothing drops probes rather than refusing them, so a retry learns nothing.
        if (!pass.cancelled && pass.answered && unanswered.size in 1..RETRY_LIMIT) {
            pass.run(unanswered.iterator(), RETRY_TIMEOUT_MS)
        }
        return PortScanResult(open, pass.answered, pass.cancelled)
    }

    private class Pass(
        private val address: InetAddress,
        private val maxInFlight: Int,
        private val prepare: (SocketChannel) -> Unit,
        private val isCancelled: () -> Boolean,
        private val onOpen: (Int) -> Unit,
    ) {
        var answered = false
            private set
        var cancelled = false
            private set

        private class Probe(val port: Int, val channel: SocketChannel, val deadline: Long) {
            var done = false
        }

        private var active = 0

        /** Probes [ports]; returns the ones that neither connected nor refused within [timeoutMs]. */
        fun run(ports: Iterator<Int>, timeoutMs: Long): List<Int> {
            val unanswered = ArrayList<Int>()
            // Every probe has the same timeout, so start order is deadline order.
            val byDeadline = ArrayDeque<Probe>()
            val selector = Selector.open()
            try {
                while (ports.hasNext() || active > 0) {
                    if (isCancelled()) {
                        cancelled = true
                        break
                    }
                    while (active < maxInFlight && ports.hasNext()) {
                        val port = ports.next()
                        val probe = start(port, selector, timeoutMs)
                        if (probe == null) unanswered += port else if (!probe.done) byDeadline.addLast(probe)
                    }
                    selector.select(SELECT_MS)
                    val ready = selector.selectedKeys().iterator()
                    while (ready.hasNext()) {
                        val key = ready.next()
                        ready.remove()
                        finish(key.attachment() as Probe)
                    }
                    val now = System.nanoTime()
                    while (true) {
                        val oldest = byDeadline.peekFirst() ?: break
                        if (!oldest.done && oldest.deadline > now) break
                        byDeadline.pollFirst()
                        if (!oldest.done) {
                            unanswered += oldest.port
                            end(oldest)
                        }
                    }
                }
            } finally {
                byDeadline.forEach { if (!it.done) end(it) }
                try { selector.close() } catch (_: IOException) {}
            }
            return unanswered
        }

        /** A probe, already [Probe.done] when it settled at once; null when it could not be sent. */
        private fun start(port: Int, selector: Selector, timeoutMs: Long): Probe? {
            val channel = try {
                SocketChannel.open()
            } catch (_: IOException) {
                return null
            }
            val probe = Probe(port, channel, System.nanoTime() + timeoutMs * 1_000_000L)
            try {
                channel.configureBlocking(false)
                prepare(channel)
                if (channel.connect(InetSocketAddress(address, port))) {
                    settled(port, open = true)
                    probe.done = true
                    close(channel)
                } else {
                    channel.register(selector, SelectionKey.OP_CONNECT, probe)
                    active++
                }
                return probe
            } catch (e: IOException) {
                close(channel)
                if (!refused(e)) return null
                settled(port, open = false)
                probe.done = true
                return probe
            }
        }

        private fun finish(probe: Probe) {
            if (probe.done) return
            try {
                if (!probe.channel.finishConnect()) return
                settled(probe.port, open = true)
            } catch (e: IOException) {
                if (refused(e)) settled(probe.port, open = false)
            }
            end(probe)
        }

        private fun end(probe: Probe) {
            probe.done = true
            active--
            close(probe.channel)
        }

        private fun settled(port: Int, open: Boolean) {
            answered = true
            if (open) onOpen(port)
        }

        // Only a refusal proves the host is there; "no route" and "unreachable" prove the opposite.
        private fun refused(e: IOException): Boolean =
            e is ConnectException && e.message?.contains("refused", ignoreCase = true) == true

        private fun close(channel: SocketChannel) {
            try { channel.close() } catch (_: IOException) {}
        }
    }

    private const val SELECT_MS = 40L
}
