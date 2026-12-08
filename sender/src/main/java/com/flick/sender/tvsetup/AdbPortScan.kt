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
    /** The scan was cut short: cancelled, or given up on a host that answered nothing. */
    val cancelled: Boolean,
)

/**
 * Finds the TCP ports a TV listens on. Wireless debugging's pairing and connect ports are chosen
 * by the TV's kernel, and the mDNS records that name them do not reach every phone, so setup
 * looks for them itself. A probe is a bare connect and close. adbd's connect port shrugs that
 * off; its pairing server counts it as one of the 20 failed connections it allows a pairing
 * (pairing_server.cpp, kMaxPairingAttempts), so an open port is never probed twice.
 */
internal object AdbPortScan {
    /** Linux's default local port range first, where both ports almost always are; then the rest. */
    val DEFAULT_RANGES: List<IntRange> = listOf(32768..60999, 1024..32767, 61000..65535)

    const val MAX_IN_FLIGHT = 384
    const val CONNECT_TIMEOUT_MS = 900L

    /**
     * Probes in flight until the host has answered one; from there the window doubles each
     * round. A dozing TV's access point holds only a few dozen frames for it, and the phone's
     * own address lookup queues fewer still, so a full burst sent first would mostly be lost.
     */
    const val WARM_UP_IN_FLIGHT = 48

    /**
     * Probes sent with no answer at all before the host counts as absent. A TV that is there
     * refuses its closed ports at once; one that drops them silently is told apart from a missing
     * one only by an open port, and waiting out all 64,000 timeouts for that would take minutes.
     */
    const val GIVE_UP_AFTER = 192

    /** Long enough for the kernel's own second SYN, sent a second after the first. */
    private const val RETRY_TIMEOUT_MS = 1_600L

    /** More unanswered probes than this is a host that drops them on purpose; asking again learns nothing. */
    private const val RETRY_LIMIT = 16_384

    /**
     * Probes [ranges] on [host] in order; [onOpen] hears each open port as it is found, on the
     * calling thread. Blocking. [prepare] sees every socket before it connects.
     */
    fun scan(
        host: String,
        ranges: List<IntRange> = DEFAULT_RANGES,
        maxInFlight: Int = MAX_IN_FLIGHT,
        connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
        giveUpAfter: Int = GIVE_UP_AFTER,
        prepare: (SocketChannel) -> Unit = {},
        cancelled: () -> Boolean = { false },
        onOpen: (Int) -> Unit,
    ): PortScanResult {
        val address = InetAddress.getByName(host)
        val open = ArrayList<Int>()
        val pass = Pass(address, maxInFlight, giveUpAfter, prepare, cancelled) { port ->
            open += port
            onOpen(port)
        }
        val unanswered = pass.run(ranges.asSequence().flatMap { it.asSequence() }.iterator(), connectTimeoutMs)
        // A probe unanswered by a host that answers others was most likely lost on the way; it gets one more.
        if (!pass.cancelled && pass.answered && unanswered.size in 1..RETRY_LIMIT) {
            pass.run(unanswered.iterator(), RETRY_TIMEOUT_MS)
        }
        return PortScanResult(open, pass.answered, pass.cancelled)
    }

    private class Pass(
        private val address: InetAddress,
        private val maxInFlight: Int,
        private val giveUpAfter: Int,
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
        private var silent = 0
        private var window = minOf(maxInFlight, WARM_UP_IN_FLIGHT)

        /** Probes [ports]; returns the ones that neither connected nor refused within [timeoutMs]. */
        fun run(ports: Iterator<Int>, timeoutMs: Long): List<Int> {
            val unanswered = ArrayList<Int>()
            // Every probe has the same timeout, so start order is deadline order.
            val byDeadline = ArrayDeque<Probe>()
            val selector = Selector.open()
            try {
                while (ports.hasNext() || active > 0) {
                    if (isCancelled() || (!answered && silent >= giveUpAfter)) {
                        cancelled = true
                        break
                    }
                    if (answered) window = minOf(maxInFlight, window * 2)
                    // Probes that settle at once never count as in flight, so each round is also bounded by count.
                    var started = 0
                    while (active < window && started < window && ports.hasNext() && (answered || silent < giveUpAfter)) {
                        val port = ports.next()
                        started++
                        val probe = start(port, selector, timeoutMs)
                        when {
                            probe == null -> { unanswered += port; silent++ }
                            !probe.done -> byDeadline.addLast(probe)
                        }
                    }
                    if (active > 0) selector.select(SELECT_MS) else selector.selectNow()
                    val ready = selector.selectedKeys().iterator()
                    while (ready.hasNext()) {
                        val key = ready.next()
                        ready.remove()
                        val probe = key.attachment() as Probe
                        if (!finish(probe)) { unanswered += probe.port; silent++ }
                    }
                    val now = System.nanoTime()
                    while (true) {
                        val oldest = byDeadline.peekFirst() ?: break
                        if (!oldest.done && oldest.deadline > now) break
                        byDeadline.pollFirst()
                        if (!oldest.done) {
                            unanswered += oldest.port
                            silent++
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

        /** False when the probe ended without an answer from the host: no route to it, say. */
        private fun finish(probe: Probe): Boolean {
            if (probe.done) return true
            var heard = true
            try {
                if (!probe.channel.finishConnect()) return true
                settled(probe.port, open = true)
            } catch (e: IOException) {
                if (refused(e)) settled(probe.port, open = false) else heard = false
            }
            end(probe)
            return heard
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
