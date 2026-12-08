package com.flick.sender.tvsetup

import com.flick.sender.tvsetup.Spake2.Point
import java.math.BigInteger
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Spake2Test {

    private val client = "adb pair client\u0000".toByteArray()
    private val server = "adb pair server\u0000".toByteArray()



    private fun filler(seed: Int): (ByteArray) -> Unit = { out -> for (i in out.indices) out[i] = (seed * 31 + i * 7).toByte() }

    private fun exchange(
        alicePassword: ByteArray,
        bobPassword: ByteArray,
        aliceNames: Pair<ByteArray, ByteArray> = client to server,
        bobNames: Pair<ByteArray, ByteArray> = server to client,
    ): Pair<ByteArray, ByteArray> {
        val alice = Spake2(Spake2.Role.Alice, aliceNames.first, aliceNames.second)
        val bob = Spake2(Spake2.Role.Bob, bobNames.first, bobNames.second)
        val a = alice.generateMessage(alicePassword)
        val b = bob.generateMessage(bobPassword)
        return alice.processMessage(b)!! to bob.processMessage(a)!!
    }

    @Test fun mAndNComeFromTheirSeeds() {
        val m = Point.fromSeed("edwards25519 point generation seed (M)")
        val n = Point.fromSeed("edwards25519 point generation seed (N)")
        assertEquals(BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), m.affineX())
        assertEquals(BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"), m.affineY())
        assertEquals(BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), n.affineX())
        assertEquals(BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"), n.affineY())
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", hex(m.encode()))
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", hex(n.encode()))
    }

    @Test fun hardcodedMAndNMatchBoringSslsEncodings() {
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", hex(Point.M.encode()))
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", hex(Point.N.encode()))
        val m = Point.decode(unhex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        assertEquals(Point.M.affineX(), m.affineX())
        assertEquals(Point.M.affineY(), m.affineY())
        val n = Point.decode(unhex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!
        assertEquals(Point.N.affineX(), n.affineX())
        assertEquals(Point.N.affineY(), n.affineY())
    }

    @Test fun baseEncodesAsTheEd25519Generator() {
        assertEquals("5866666666666666666666666666666666666666666666666666666666666666", hex(Point.BASE.encode()))
        assertEquals("01" + "00".repeat(31), hex(Point.BASE.times(Spake2.L).encode()))
    }

    @Test fun mAndNHaveSmallOrderComponentsButTheMaskDoesNot() {
        val identity = hex(Point.IDENTITY.encode())
        assertFalse(identity == hex(Point.M.times(Spake2.L).encode()))
        assertFalse(identity == hex(Point.N.times(Spake2.L).encode()))
        val random = Random(1)
        repeat(4) {
            val hash = ByteArray(64).also(random::nextBytes)
            val s = Spake2.passwordScalarOf(hash)
            assertEquals(identity, hex(Point.M.times(s).times(Spake2.L).encode()))
            assertEquals(identity, hex(Point.N.times(s).times(Spake2.L).encode()))
        }
    }

    @Test fun passwordScalarIsAMultipleOfEightBelow2To256AndCongruentToTheReducedHash() {
        val random = Random(7)
        repeat(500) {
            val hash = ByteArray(64).also(random::nextBytes)
            val s = Spake2.passwordScalarOf(hash)
            assertEquals(0, s.mod(BigInteger.valueOf(8)).toInt())
            assertTrue(s < BigInteger.ONE.shiftLeft(256))
            assertTrue(s < Spake2.L.shiftLeft(3))
            assertEquals(Spake2.littleEndian(hash).mod(Spake2.L), s.mod(Spake2.L))
        }
    }

    @Test fun bothSidesAgreeOnTheKeyForTheSamePassword() {
        val (a, b) = exchange("123456".toByteArray(), "123456".toByteArray())
        assertEquals(64, a.size)
        assertArrayEquals(a, b)
    }

    @Test fun keysDifferForDifferentPasswords() {
        val (a, b) = exchange("123456".toByteArray(), "123457".toByteArray())
        assertFalse(a.contentEquals(b))
    }

    @Test fun keysDifferWhenNamesDiffer() {
        val (a, b) = exchange(
            "123456".toByteArray(), "123456".toByteArray(),
            bobNames = "adb pair serveR\u0000".toByteArray() to client,
        )
        assertFalse(a.contentEquals(b))
    }

    @Test fun messagesAreThirtyTwoBytesAndFreshEachTime() {
        val one = Spake2(Spake2.Role.Alice, client, server).generateMessage("1".toByteArray())
        val two = Spake2(Spake2.Role.Alice, client, server).generateMessage("1".toByteArray())
        assertEquals(32, one.size)
        assertFalse(one.contentEquals(two))
    }

    @Test fun aValueOffTheCurveIsRejected() {
        val bad = (2..200).asSequence().map { y -> Spake2.toLittleEndian32(BigInteger.valueOf(y.toLong())) }
            .first { Point.decode(it) == null }
        val alice = Spake2(Spake2.Role.Alice, client, server)
        alice.generateMessage("123456".toByteArray())
        assertNull(alice.processMessage(bad))
        assertNull(alice.processMessage(ByteArray(31)))
        assertNull(alice.processMessage(ByteArray(33)))
        // A rejected message leaves the exchange open, as in BoringSSL.
        val bob = Spake2(Spake2.Role.Bob, server, client)
        assertNotNull(alice.processMessage(bob.generateMessage("123456".toByteArray())))
    }

    @Test fun decodeRoundTripsRandomPoints() {
        val random = Random(3)
        repeat(20) {
            val k = BigInteger(250, random)
            val p = Point.BASE.times(k)
            val q = Point.decode(p.encode())!!
            assertEquals(p.affineX(), q.affineX())
            assertEquals(p.affineY(), q.affineY())
        }
    }

    @Test fun stateIsEnforced() {
        val alice = Spake2(Spake2.Role.Alice, client, server)
        expectIllegalState { alice.processMessage(ByteArray(32)) }
        val msg = alice.generateMessage("123456".toByteArray())
        expectIllegalState { alice.generateMessage("123456".toByteArray()) }
        val bob = Spake2(Spake2.Role.Bob, server, client)
        bob.generateMessage("123456".toByteArray())
        assertNotNull(bob.processMessage(msg))
        expectIllegalState { bob.processMessage(msg) }
    }

    /**
     * Pins current behaviour with fixed randomness for both sides; an independent affine-coordinate
     * reimplementation of spake25519.cc agreed on these bytes. Interoperability with BoringSSL itself
     * is confirmed by pairing against a real adbd, not by this vector.
     */
    @Test fun deterministicVector() {
        val password = "123456".toByteArray() + ByteArray(64) { it.toByte() }
        val alice = Spake2(Spake2.Role.Alice, client, server, filler(1))
        val bob = Spake2(Spake2.Role.Bob, server, client, filler(2))
        val a = alice.generateMessage(password)
        val b = bob.generateMessage(password)
        val ka = alice.processMessage(b)!!
        val kb = bob.processMessage(a)!!
        assertArrayEquals(ka, kb)
        assertEquals("6c3e835cf7c0d89375b3c599df5736b8859acbab2885e3a32ce9be6957aa8cb7", hex(a))
        assertEquals("029856d4de78ba491c44ed04569744d17d764e66a28096daa629d99a9d34daa9", hex(b))
        assertEquals(
            "73e4233ad3696e9b69050a8e2eaf5a5a835c74463769f185fa0ef0c19ef83ed0" +
                "0b7d4cba92b4ce152cd2ce9c3394076e8c15b9f7e75997286586eb5c5d48de60",
            hex(ka),
        )
    }

    private fun expectIllegalState(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalStateException")
        } catch (_: IllegalStateException) {
        }
    }
}
