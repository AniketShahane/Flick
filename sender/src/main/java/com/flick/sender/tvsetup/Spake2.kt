// Port of BoringSSL's crypto/curve25519/spake25519.cc, Copyright 2016 The BoringSSL Authors,
// licensed under the Apache License, Version 2.0 (https://www.apache.org/licenses/LICENSE-2.0).

package com.flick.sender.tvsetup

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 over edwards25519, byte-compatible with BoringSSL's `SPAKE2_*`, which adbd uses for
 * `adb pair`. Variable-time BigInteger arithmetic: acceptable only because every secret here
 * is ephemeral and used for a single exchange.
 */
class Spake2(
    private val role: Role,
    myName: ByteArray,
    theirName: ByteArray,
    private val random: (ByteArray) -> Unit = { secureRandom.nextBytes(it) },
) {
    enum class Role { Alice, Bob }

    private enum class State { Init, MessageGenerated, Done }

    private val myName = myName.copyOf()
    private val theirName = theirName.copyOf()
    private var state = State.Init
    private var privateKey = BigInteger.ZERO
    private var passwordScalar = BigInteger.ZERO
    private val passwordHash = ByteArray(64)
    private val myMessage = ByteArray(32)

    /** Returns this side's 32-byte message. Callable once. */
    fun generateMessage(password: ByteArray): ByteArray {
        check(state == State.Init) { "message already generated" }

        val privateTmp = ByteArray(64)
        random(privateTmp)
        // Multiplied by the cofactor so small-order parts of the peer's point vanish later.
        privateKey = littleEndian(privateTmp).mod(L).shiftLeft(3)
        privateTmp.fill(0)

        val hash = MessageDigest.getInstance("SHA-512").digest(password)
        hash.copyInto(passwordHash)
        passwordScalar = passwordScalarOf(hash)
        hash.fill(0)

        val p = Point.BASE.times(privateKey)
        val mask = (if (role == Role.Alice) Point.M else Point.N).times(passwordScalar)
        p.plus(mask).encode().copyInto(myMessage)
        state = State.MessageGenerated
        return myMessage.copyOf()
    }

    /**
     * Returns the 64-byte shared key, or null when [theirMessage] is not a curve point or not
     * 32 bytes. Callable once, after [generateMessage].
     */
    fun processMessage(theirMessage: ByteArray): ByteArray? {
        check(state == State.MessageGenerated) { "not ready to process a message" }
        if (theirMessage.size != 32) return null
        val qStar = Point.decode(theirMessage) ?: return null
        state = State.Done

        val peersMask = (if (role == Role.Alice) Point.N else Point.M).times(passwordScalar)
        val dh = qStar.minus(peersMask).times(privateKey).encode()

        val sha = MessageDigest.getInstance("SHA-512")
        if (role == Role.Alice) {
            sha.updateWithLength(myName)
            sha.updateWithLength(theirName)
            sha.updateWithLength(myMessage)
            sha.updateWithLength(theirMessage)
        } else {
            sha.updateWithLength(theirName)
            sha.updateWithLength(myName)
            sha.updateWithLength(theirMessage)
            sha.updateWithLength(myMessage)
        }
        sha.updateWithLength(dh)
        sha.updateWithLength(passwordHash)
        val key = sha.digest()

        privateKey = BigInteger.ZERO
        passwordScalar = BigInteger.ZERO
        passwordHash.fill(0)
        return key
    }

    /** A point on edwards25519 in extended coordinates (X:Y:Z:T), x = X/Z, y = Y/Z, xy = T/Z. */
    internal class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {

        /** The complete twisted-Edwards addition (a = -1, d non-square): valid for every input pair. */
        fun plus(o: Point): Point {
            val a = (y - x).mod(P) * (o.y - o.x).mod(P) % P
            val b = (y + x) * (o.y + o.x) % P
            val c = t * D2 % P * o.t % P
            val d = z * o.z % P * TWO % P
            val e = (b - a).mod(P)
            val f = (d - c).mod(P)
            val g = (d + c) % P
            val h = (b + a) % P
            return Point(e * f % P, g * h % P, f * g % P, e * h % P)
        }

        fun negate(): Point = Point((P - x) % P, y, z, (P - t) % P)

        fun minus(o: Point): Point = plus(o.negate())

        /** Exact integer multiple, so points outside the prime-order subgroup multiply as BoringSSL's do. */
        fun times(k: BigInteger): Point {
            require(k.signum() >= 0)
            var acc = IDENTITY
            for (i in k.bitLength() - 1 downTo 0) {
                acc = acc.plus(acc)
                if (k.testBit(i)) acc = acc.plus(this)
            }
            return acc
        }

        fun affineX(): BigInteger = x * z.modInverse(P) % P

        fun affineY(): BigInteger = y * z.modInverse(P) % P

        fun encode(): ByteArray {
            val zi = z.modInverse(P)
            val ax = x * zi % P
            val ay = y * zi % P
            val out = toLittleEndian32(ay)
            if (ax.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        companion object {
            val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

            fun affine(x: BigInteger, y: BigInteger): Point = Point(x, y, BigInteger.ONE, x * y % P)

            /**
             * Mirrors `x25519_ge_frombytes_vartime`: the top bit is x's sign, y is taken mod p
             * even when not canonical, and only a missing square root rejects.
             */
            fun decode(s: ByteArray): Point? {
                if (s.size != 32) return null
                val sign = (s[31].toInt() ushr 7) and 1
                val yBytes = s.copyOf()
                yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
                val y = littleEndian(yBytes).mod(P)
                val y2 = y * y % P
                val u = (y2 - BigInteger.ONE).mod(P)
                val v = (D * y2 + BigInteger.ONE) % P
                val x2 = u * v.modInverse(P) % P
                var x = x2.modPow(SQRT_EXP, P)
                if (x * x % P != x2) {
                    x = x * SQRT_M1 % P
                    if (x * x % P != x2) return null
                }
                if ((if (x.testBit(0)) 1 else 0) != sign) x = (P - x) % P
                return affine(x, y)
            }

            /** BoringSSL's generator for M and N: SHA-256 of the seed, re-hashed until it decodes. */
            fun fromSeed(seed: String): Point {
                var v = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.US_ASCII))
                while (true) {
                    decode(v)?.let { return it }
                    v = MessageDigest.getInstance("SHA-256").digest(v)
                }
            }

            val BASE: Point = affine(
                BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202"),
                BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960"),
            )

            val M: Point = affine(
                BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
                BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"),
            )

            val N: Point = affine(
                BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
                BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"),
            )
        }
    }

    companion object {
        private val secureRandom = SecureRandom()
        private val TWO = BigInteger.valueOf(2)

        internal val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
        internal val L: BigInteger =
            BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
        private val D: BigInteger =
            (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val D2: BigInteger = D * TWO % P
        private val SQRT_EXP: BigInteger = (P + BigInteger.valueOf(3)).shiftRight(3)
        private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE).shiftRight(2), P)

        /**
         * reduce(SHA-512(password)) plus whichever of l, 2l, 4l make it a multiple of eight — BoringSSL's
         * unilateral fix for its missing cofactor shift. Deliberately left unreduced (< 8l < 2^256).
         */
        internal fun passwordScalarOf(passwordHash: ByteArray): BigInteger {
            var s = littleEndian(passwordHash).mod(L)
            if (s.testBit(0)) s += L
            if (s.testBit(1)) s += L.shiftLeft(1)
            if (s.testBit(2)) s += L.shiftLeft(2)
            return s
        }

        internal fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

        internal fun toLittleEndian32(v: BigInteger): ByteArray {
            val be = v.toByteArray()
            val out = ByteArray(32)
            for (i in 0 until minOf(32, be.size)) out[i] = be[be.size - 1 - i]
            return out
        }

        private fun MessageDigest.updateWithLength(data: ByteArray) {
            val len = ByteArray(8)
            var l = data.size.toLong()
            for (i in 0 until 8) {
                len[i] = (l and 0xff).toByte()
                l = l ushr 8
            }
            update(len)
            update(data)
        }
    }
}
