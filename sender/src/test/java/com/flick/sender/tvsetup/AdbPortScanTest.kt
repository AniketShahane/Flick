package com.flick.sender.tvsetup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class AdbPortScanTest {

    private val loopback = InetAddress.getLoopbackAddress()

    private fun listeners(count: Int): List<ServerSocket> = List(count) { ServerSocket(0, 50, loopback) }

    @Test
    fun findsEveryListeningPortAndNoClosedOne() {
        val servers = listeners(3)
        // Bound and not listening: the port refuses, and nothing else on this machine can open it meanwhile.
        val closed = List(3) { Socket().apply { bind(InetSocketAddress(loopback, 0)) } }
        try {
            val ports = servers.map { it.localPort }
            val shut = closed.map { it.localPort }
            val heard = mutableListOf<Int>()
            // Only this test's own ports: a stretch around them would touch whatever else listens on this machine.
            val result = AdbPortScan.scan(loopback.hostAddress!!, ranges = (ports + shut).sorted().map { it..it }) { heard += it }
            assertTrue(result.answered)
            assertFalse(result.cancelled)
            assertEquals(ports.sorted(), result.open.sorted())
            assertEquals(result.open, heard)
        } finally {
            servers.forEach { it.close() }
            closed.forEach { it.close() }
        }
    }

    @Test
    fun rangesAreProbedInTheOrderGiven() {
        val servers = listeners(2)
        try {
            val (first, second) = servers.map { it.localPort }.sorted()
            // Ports in flight together settle in any order, so a stretch longer than one round sits between the two.
            val between = 1024..1024 + 2 * AdbPortScan.MAX_IN_FLIGHT
            val result = AdbPortScan.scan(loopback.hostAddress!!, ranges = listOf(second..second, between, first..first)) {}
            assertTrue(result.open.indexOf(second) >= 0)
            assertTrue(result.open.indexOf(second) < result.open.indexOf(first))
        } finally {
            servers.forEach { it.close() }
        }
    }

    @Test
    fun aProbeTheListenerLeavesWaitingStillCountsAsOpen() {
        // A backlog of one, never accepted: the kernel completes the handshake on its own.
        ServerSocket(0, 1, loopback).use { server ->
            val result = AdbPortScan.scan(loopback.hostAddress!!, ranges = listOf(server.localPort..server.localPort)) {}
            assertEquals(listOf(server.localPort), result.open)
        }
    }

    @Test
    fun aHostThatAnswersNothingIsGivenUpOn() {
        var sent = 0
        val result = AdbPortScan.scan(
            loopback.hostAddress!!,
            ranges = listOf(2000..60000),
            giveUpAfter = 64,
            // As a missing host looks from here: the probe cannot even leave.
            prepare = { sent++; throw IOException("No route to host") },
        ) {}
        assertFalse(result.answered)
        assertTrue(result.cancelled)
        assertTrue(result.open.isEmpty())
        assertTrue("sent $sent", sent in 64..64 + AdbPortScan.WARM_UP_IN_FLIGHT)
    }

    @Test
    fun aRefusalProvesTheHostIsThere() {
        val free = ServerSocket(0, 1, loopback).use { it.localPort }
        val result = AdbPortScan.scan(loopback.hostAddress!!, ranges = listOf(free..free)) {}
        assertTrue(result.answered)
        assertTrue(result.open.isEmpty())
        assertFalse(result.cancelled)
    }

    @Test
    fun cancellingStopsTheScan() {
        val servers = listeners(1)
        try {
            val port = servers.single().localPort
            var found = false
            var probed = 0
            val result = AdbPortScan.scan(
                loopback.hostAddress!!,
                ranges = listOf(port..port, 2000..60000),
                prepare = { probed++ },
                cancelled = { found },
            ) { found = true }
            assertTrue(result.cancelled)
            // Something else on this machine may listen among the first ports of the second range.
            assertTrue(port in result.open)
            assertTrue("probed $probed", probed < 5_000)
        } finally {
            servers.forEach { it.close() }
        }
    }
}
