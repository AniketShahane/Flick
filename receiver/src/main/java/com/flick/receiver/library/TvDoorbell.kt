package com.flick.receiver.library

import com.flick.receiver.net.StrictJson
import com.flick.receiver.net.bool
import com.flick.receiver.net.integer
import com.flick.receiver.net.string
import com.flick.receiver.util.FlickLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The TV's half of the doorbell: the TV knocks on the phone's listener with a proof made
 * from the pairing key, and the phone answers by resuming its ordinary control-v2 and
 * `/library` connection to its stored TV. `docs/design/library-channel.md` §13 is the
 * contract (§6.7 `knockAt`, §11 fixture, §12 privacy); the phone's `TvDoorbell` is the other half.
 */
object KnockWire {
    const val VERSION = 1L

    /** Every line either side sends, newline excluded. */
    const val MAX_LINE_BYTES = 512

    private const val DOMAIN = "Flick-Knock-V1"
    private const val ROLE_TV = "tv"

    /** Each field as a four-byte big-endian length, then its UTF-8 bytes. */
    fun transcript(
        tvId: String, keyId: String, phoneNonce: String, tvNonce: String, phoneHost: String, phonePort: Int,
    ): ByteArray {
        val fields = listOf(DOMAIN, ROLE_TV, VERSION.toString(), tvId, keyId, phoneNonce, tvNonce, phoneHost, phonePort.toString())
        val out = ByteArrayOutputStream()
        fields.forEach { field ->
            val bytes = field.toByteArray(StandardCharsets.UTF_8)
            out.write(ByteBuffer.allocate(4).putInt(bytes.size).array())
            out.write(bytes)
        }
        return out.toByteArray()
    }

    /** Whether [key] is a pairing key a proof can be made from. */
    fun keyUsable(key: String): Boolean =
        try {
            Base64.getUrlDecoder().decode(key).isNotEmpty()
        } catch (_: IllegalArgumentException) {
            false
        }

    fun proof(
        key: String, tvId: String, keyId: String, phoneNonce: String, tvNonce: String, phoneHost: String, phonePort: Int,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256"))
        val digest = mac.doFinal(transcript(tvId, keyId, phoneNonce, tvNonce, phoneHost, phonePort))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /** The phone's `knockHello`: its nonce, or null for anything else. Unknown fields are ignored. */
    fun parseHello(line: String): String? {
        val o = objectOf(line, "knockHello") ?: return null
        return o.string("phoneNonce")?.value?.takeIf(LibraryAuth::nonce)
    }

    fun isOk(line: String): Boolean = reply(line) != null

    /**
     * What a `knockOk` says, or null for anything else: [KnockOutcome.ANSWERED] (connecting
     * now), [KnockOutcome.ASKED] (`"ask":true`: asking its owner first) or
     * [KnockOutcome.DECLINED] (`"declined":true`), which wins if both are set. A field that is
     * missing or not a boolean counts as false.
     */
    fun reply(line: String): KnockOutcome? {
        val o = objectOf(line, "knockOk") ?: return null
        return when {
            o.bool("declined") == true -> KnockOutcome.DECLINED
            o.bool("ask") == true -> KnockOutcome.ASKED
            else -> KnockOutcome.ANSWERED
        }
    }

    /** A line's bytes as strict UTF-8, or null: a malformed line is a protocol failure, never repaired. */
    fun decodeLine(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** Null when a field is not the shape the phone requires, so nothing malformed is ever sent. */
    fun knock(tvId: String, keyId: String, phoneNonce: String, tvNonce: String, proof: String): String? {
        if (!listOf(tvId, keyId, phoneNonce, tvNonce).all(LibraryAuth::nonce) || !LibraryAuth.proofValue(proof)) return null
        return "{\"t\":\"knock\",\"v\":$VERSION,\"tvId\":\"$tvId\",\"keyId\":\"$keyId\",\"phoneNonce\":\"$phoneNonce\"," +
            "\"tvNonce\":\"$tvNonce\",\"proof\":\"$proof\"}"
    }

    private fun objectOf(line: String, type: String) =
        line.takeIf { it.toByteArray(StandardCharsets.UTF_8).size <= MAX_LINE_BYTES }
            ?.let(StrictJson::objectOnly)
            ?.takeIf { it.string("t")?.value == type && it.integer("v") == VERSION }
}

/**
 * Where a paired phone's listener was last seen. Either half may be unknown. [proven] orders
 * the entries by when their host was last proven from a `/library` socket; 0 is unknown.
 */
data class KnockAddress(val host: String?, val port: Int?, val proven: Long = 0L) {
    val dialable: Boolean get() = host != null && port != null
}

/**
 * The address book's at-rest form: one value per paired phone, `1|host|port`, unknown halves
 * empty, then `|proven` once the host's recency is known.
 */
object KnockAddressCodec {
    private const val FORMAT = "1"
    private val KeyIdShape = Regex("[A-Za-z0-9_-]{22}")

    fun keyId(value: String?): Boolean = value != null && KeyIdShape.matches(value)

    fun port(value: Int?): Boolean = value != null && value in 1..65_535

    /** A canonical dotted quad in 10/8, 172.16/12 or 192.168/16: the only peers a phone listens to. */
    fun privateIpv4(value: String?): Boolean {
        val parts = value?.split('.')?.takeIf { it.size == 4 } ?: return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' } || (part.length > 1 && part[0] == '0')) return false
            part.toInt().takeIf { it <= 255 } ?: return false
        }
        return octets[0] == 10 || (octets[0] == 172 && octets[1] in 16..31) || (octets[0] == 192 && octets[1] == 168)
    }

    fun encode(address: KnockAddress): String =
        "$FORMAT|${address.host.orEmpty()}|${address.port?.toString().orEmpty()}" +
            (if (address.proven > 0) "|${address.proven}" else "")

    fun decode(value: String?): KnockAddress? {
        val parts = value?.split('|')?.takeIf { (it.size == 3 || it.size == 4) && it[0] == FORMAT } ?: return null
        val host = parts[1].ifEmpty { null }
        val port = parts[2].ifEmpty { null }?.let { number(it, 5) ?: return null }
        val proven = if (parts.size == 4) number(parts[3], 18)?.takeIf { it > 0 } ?: return null else 0L
        if (host != null && !privateIpv4(host)) return null
        if (port != null && !port(port.toInt())) return null
        if (host == null && port == null) return null
        return KnockAddress(host, port?.toInt(), proven)
    }

    private fun number(raw: String, maxDigits: Int): Long? =
        raw.takeIf { it.isNotEmpty() && it.length <= maxDigits && it.all { c -> c in '0'..'9' } && !(it.length > 1 && it[0] == '0') }
            ?.toLong()
}

/**
 * The address book's storage, by key id. Excluded from backup and device transfer. Called
 * under the book's lock, so writes must not wait on the disk; the book's memory is authoritative.
 */
interface KnockAddressStorage {
    fun loadAll(): Map<String, String>
    fun save(keyId: String, encoded: String)
    fun remove(keyId: String)
    fun clear()
}

/**
 * Per paired phone: the peer IPv4 of its last authenticated `/library` socket and the port of
 * its last `knockAt`. Every method takes only this class's own lock and never calls out under
 * it, so it is safe from the library server and the forget path alike.
 */
class KnockAddressBook(private val storage: KnockAddressStorage) {
    private val lock = Any()
    private val entries: HashMap<String, KnockAddress> = HashMap<String, KnockAddress>().apply {
        storage.loadAll().forEach { (keyId, raw) ->
            val address = KnockAddressCodec.decode(raw)
            if (KnockAddressCodec.keyId(keyId) && address != null) put(keyId, address) else storage.remove(keyId)
        }
    }

    private var lastProven = entries.values.maxOfOrNull { it.proven } ?: 0L

    fun snapshot(): Map<String, KnockAddress> = synchronized(lock) { HashMap(entries) }

    /**
     * An address belongs to the last pairing proven from it: a re-paired phone, or another
     * phone given a forgotten one's IP, would otherwise be knocked twice at once under two
     * keyIds, and the phone admits one knock per peer per 5 s, so the stale one can shut out
     * the valid one. Every other entry at [host] is therefore dropped.
     *
     * [stillPaired] is read after the write: a forget that removed the pairing before it
     * finds nothing to delete here later, so the write is undone instead.
     */
    fun recordPeer(keyId: String, host: String, stillPaired: () -> Boolean) {
        if (!KnockAddressCodec.privateIpv4(host) || !KnockAddressCodec.keyId(keyId)) return
        synchronized(lock) {
            entries.filter { (id, address) -> id != keyId && address.host == host }.keys.forEach { stale ->
                entries.remove(stale)
                storage.remove(stale)
            }
            val current = entries[keyId]
            if (current != null && current.host == host && current.proven > 0 && current.proven == lastProven) return@synchronized
            val next = (current ?: KnockAddress(null, null)).copy(host = host, proven = ++lastProven)
            entries[keyId] = next
            storage.save(keyId, KnockAddressCodec.encode(next))
        }
        if (!stillPaired()) forget(keyId)
    }

    fun recordPort(keyId: String, port: Int, stillPaired: () -> Boolean) {
        if (!KnockAddressCodec.port(port)) return
        update(keyId, stillPaired) { it?.copy(port = port) ?: KnockAddress(null, port) }
    }

    fun forget(keyId: String) = synchronized(lock) {
        entries.remove(keyId)
        storage.remove(keyId)
    }

    fun forgetAll() = synchronized(lock) {
        entries.clear()
        storage.clear()
    }

    /** Drops entries for phones this TV no longer has a pairing for. */
    fun retainOnly(pairedKeyIds: Set<String>) = synchronized(lock) {
        (entries.keys - pairedKeyIds).forEach { forget(it) }
    }

    private fun update(keyId: String, stillPaired: () -> Boolean, change: (KnockAddress?) -> KnockAddress) {
        if (!KnockAddressCodec.keyId(keyId)) return
        synchronized(lock) {
            val next = change(entries[keyId])
            if (entries[keyId] == next) return@synchronized
            entries[keyId] = next
            storage.save(keyId, KnockAddressCodec.encode(next))
        }
        if (!stillPaired()) forget(keyId)
    }
}

/** What the idle screen says about a knock. */
enum class DoorbellFace {
    /** Nothing to say: today's idle text. */
    QUIET,

    /** A knock is out, or its phone is connecting. */
    WAKING,

    /** A phone did not answer, or none connected after answering: today's text and the battery hint. */
    UNANSWERED,

    /** A phone heard the knock and is asking its owner whether to connect. */
    ASKING,
}

/**
 * How one knock attempt ended. NO_HELLO covers every failure after the connect and before a
 * proof went out; SILENT only a phone that said nothing after the proof. ANSWERED, ASKED and
 * DECLINED are the three `knockOk` replies (library-channel §13.2).
 */
enum class KnockOutcome { ANSWERED, ASKED, DECLINED, NO_LAN, UNREACHABLE, NO_HELLO, SILENT, NO_KEY, NOT_STARTED }

/**
 * The doorbell's clocks (elapsed-realtime ms), held for the life of the process rather than
 * one screen's, so leaving and reopening the app keeps its gaps and its connecting window.
 * Never persisted: elapsed time means nothing after a reboot.
 */
class KnockTimes {
    @Volatile var lastRoundAtMs: Long? = null
    @Volatile var lastAnsweredAtMs: Long? = null

    /** When the last library link went: until then this TV and that phone were talking. */
    @Volatile var lastLinkEndedAtMs: Long? = null
    private val connectedAtMs = HashMap<String, Long>()

    /** When a knock last connected to the phone at [host]: the moment it could have admitted one. */
    fun connectedAt(host: String): Long? = synchronized(connectedAtMs) { connectedAtMs[host] }

    fun onConnected(host: String, nowMs: Long) = synchronized(connectedAtMs) {
        connectedAtMs.values.removeAll { nowMs - it >= KnockPolicy.ADMISSION_GAP_MS }
        connectedAtMs[host] = nowMs
    }

    companion object {
        val process = KnockTimes()
    }
}

/** The doorbell's timing and choices, kept apart from sockets and coroutines. */
object KnockPolicy {
    const val CONNECT_TIMEOUT_MS = 2_500
    const val HELLO_TIMEOUT_MS = 1_500L
    const val OK_TIMEOUT_MS = 2_000L
    const val ATTEMPTS = 2
    const val RETRY_GAP_MS = 1_500L
    const val KEY_GAP_MS = 10_000L

    /**
     * How long after `knockOk` the screen keeps saying it is waking the phone. The phone's dial
     * can take one 6-s connect timeout, a second's pause and a second dial (library-channel §13.3).
     */
    const val CONNECTING_GRACE_MS = 15_000L

    /**
     * The waits before each knock the TV makes again on its own, after a round no phone heard
     * or one whose phone answered and never linked. Faults there are short and clear by
     * themselves: a phone whose Wi-Fi was asleep, a process the platform is restarting, a
     * direct link one side still holds (about 50 s). Each wait is past the phone's 5-s gate,
     * and the whole series stays under its six knocks a minute (library-channel §13).
     */
    val AGAIN_GAPS_MS = listOf(10_000L, 20_000L, 45_000L, 90_000L)

    /**
     * From a lost link to the knock for it. The phone re-dials its library socket by itself
     * 2 s after losing it while its control session lives, and that must win when it can.
     */
    const val LOST_GAP_MS = 5_000L

    /**
     * Lost links knocked back between two remote keys. A phone whose socket keeps dying while
     * nobody watches is otherwise woken for as long as the TV stays on this screen.
     */
    const val LOST_BUDGET = 3

    /** How long the screen says to check the phone after it asked its owner: its prompt's own timeout. */
    const val ASK_WINDOW_MS = 60_000L

    /** Every port the phone's listener binds before an ephemeral one (library-channel §13.1). */
    val LISTENER_PORTS = 47_670..47_679

    /**
     * The connects of one port sweep together. A closed port on a live host refuses in
     * milliseconds, so this only binds a host that drops the connects instead.
     */
    const val SWEEP_BUDGET_MS = 4_000L

    /**
     * Between the starts of two start rounds. The phone accepts one knock per 5 s, counted when
     * it greets (library-channel §13), so a round sooner than that is refused before its proof.
     */
    const val START_GAP_MS = 6_000L

    /**
     * From a knock's connect to the next knock at the same phone. The phone's 5-s gate counts
     * from accepting the connection, which can come seconds into a round, so [START_GAP_MS]
     * alone does not cover it.
     */
    const val ADMISSION_GAP_MS = 6_000L

    /**
     * Paired phones with a whole stored address and no authenticated library socket, one per
     * host, in the order a round knocks them: most recently proven first. A host a linked
     * phone holds is skipped.
     */
    fun targets(paired: Set<String>, book: Map<String, KnockAddress>, linked: Set<String>): List<String> {
        val linkedHosts = linked.mapNotNullTo(HashSet()) { book[it]?.host }
        val newestFirst = compareByDescending<String> { book.getValue(it).proven }.thenBy { it }
        return paired
            .filter { it !in linked && book[it]?.dialable == true && book.getValue(it).host !in linkedHosts }
            .groupBy { book.getValue(it).host }
            .values
            .map { sameHost -> sameHost.minWith(newestFirst) }
            .sortedWith(newestFirst)
    }

    /**
     * Whether a round moves on to its next phone after [outcome]. The control server holds one
     * controller and a second phone's login displaces the first, so a phone that is connecting
     * or asking its owner keeps the round; one that will not connect makes way. No LAN on the
     * TV, or a stop, ends the round.
     */
    fun triesNext(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.UNREACHABLE || outcome == KnockOutcome.NO_HELLO ||
            outcome == KnockOutcome.SILENT || outcome == KnockOutcome.NO_KEY || outcome == KnockOutcome.DECLINED

    /**
     * The listener ports to try, in the order the phone binds them, once [stored] refused or
     * timed out: the phone re-binds on restart and reports its port only over a live link,
     * so without this a moved listener is knocked at its old port forever.
     */
    fun sweepPorts(stored: Int): List<Int> = LISTENER_PORTS.filter { it != stored }

    /** Whether [outcome] proves the listener at the swept port is this phone's: its proof was accepted. */
    fun sweepFound(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.ANSWERED || outcome == KnockOutcome.ASKED || outcome == KnockOutcome.DECLINED

    /**
     * Whether the sweep tries the next port after [outcome] at a swept one. A listener that
     * never says hello is some other service on the phone; one that said hello and then
     * answered or went silent counted its admission there, so the sweep ends at it.
     */
    fun sweepGoesOn(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.UNREACHABLE || outcome == KnockOutcome.NO_HELLO

    /** The outcome closest to a link among a round's knocks, or null when none ended. */
    fun best(outcomes: Collection<KnockOutcome>): KnockOutcome? = outcomes.minByOrNull { BEST_FIRST.indexOf(it) }

    private val BEST_FIRST = listOf(
        KnockOutcome.ANSWERED, KnockOutcome.ASKED, KnockOutcome.DECLINED, KnockOutcome.SILENT, KnockOutcome.NO_HELLO,
        KnockOutcome.UNREACHABLE, KnockOutcome.NO_KEY, KnockOutcome.NO_LAN, KnockOutcome.NOT_STARTED,
    )

    /**
     * How long after the last link a repair of the path to a phone may run. Its direct link is
     * held at both ends until the phone drops its own, up to 32 s after the traffic stops, and
     * a teardown from this side before that is the blackout the repair exists to cure
     * (`DirectLinkReset`; the same 45 s as `IdleLinkChecks`' first check).
     */
    const val REPAIR_QUIET_MS = 45_000L

    fun mayRepair(linkEndedAtMs: Long?, nowMs: Long): Boolean =
        linkEndedAtMs == null || nowMs - linkEndedAtMs >= REPAIR_QUIET_MS

    /**
     * Whether a round whose best outcome was [outcome] is knocked again on its own. Only a
     * phone that did not hear: one that asked its owner or was declined has its answer, and no
     * LAN or no key is not the phone's to fix. A phone that answered is judged by its link.
     */
    fun knocksAgain(outcome: KnockOutcome?): Boolean = outcome != null && hints(outcome)

    /** The wait before automatic knock number [made] + 1 of [gaps], or null once they are spent. */
    fun againWaitMs(made: Int, gaps: List<Long> = AGAIN_GAPS_MS): Long? = gaps.getOrNull(made)

    /**
     * The phones a round the TV makes by itself may knock, of the [targets] a start would.
     * None while a cast is loading or playing: its control session is the link, and the phone
     * answers such a knock with nothing. While a phone holds the control socket, that phone
     * alone: waking another would take the TV from the one in use. The holder itself is still
     * knocked because the TV never times a control socket out, so the one it holds may be a
     * socket a sleeping phone left behind.
     */
    fun unaskedTargets(targets: List<String>, controllerKeyId: String?, castActive: Boolean): List<String> = when {
        castActive -> emptyList()
        controllerKeyId != null -> targets.filter { it == controllerKeyId }
        else -> targets
    }

    /** A remote key on the idle screen knocks only while no phone is linked, at most once per [KEY_GAP_MS]. */
    fun keyMayKnock(anyLinked: Boolean, lastRoundAtMs: Long?, nowMs: Long): Boolean =
        !anyLinked && (lastRoundAtMs == null || nowMs - lastRoundAtMs >= KEY_GAP_MS)

    /** How long a start round must still wait for [START_GAP_MS]; 0 when it may begin now. */
    fun startWaitMs(lastRoundAtMs: Long?, nowMs: Long): Long = waitMs(START_GAP_MS, lastRoundAtMs, nowMs)

    /** How long a knock at a phone last connected to at [connectedAtMs] must still wait; 0 when it may go now. */
    fun admissionWaitMs(connectedAtMs: Long?, nowMs: Long): Long = waitMs(ADMISSION_GAP_MS, connectedAtMs, nowMs)

    private fun waitMs(gapMs: Long, sinceMs: Long?, nowMs: Long): Long =
        if (sinceMs == null) 0L else (gapMs - (nowMs - sinceMs)).coerceAtLeast(0L)

    /** Whether a phone that answered at [answeredAtMs] may still be connecting. */
    fun stillConnecting(answeredAtMs: Long?, nowMs: Long): Boolean =
        answeredAtMs != null && nowMs - answeredAtMs < CONNECTING_GRACE_MS

    /**
     * Whether [outcome] says the phone did not answer, which is what the battery hint is for.
     * No LAN on the TV, or no stored key, is not the phone's battery.
     */
    fun hints(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.UNREACHABLE || outcome == KnockOutcome.NO_HELLO || outcome == KnockOutcome.SILENT

    /**
     * Whether [outcome] of attempt [attempt] (from 1) is worth another try. Only a knock that
     * never got a connection through is retried: the phone counts its admission when it
     * accepts one (library-channel §13), so anything 1.5 s after a connect is refused anyway.
     */
    fun retries(outcome: KnockOutcome, attempt: Int): Boolean =
        attempt < ATTEMPTS && (outcome == KnockOutcome.UNREACHABLE || outcome == KnockOutcome.NO_LAN)

    /**
     * [hinted]: some knock of the round ended in an outcome that [hints]. [asked]: a phone
     * replied ASKED, and [askOver] once [ASK_WINDOW_MS] has passed since. [declined]: a phone
     * replied DECLINED. A phone that heard the knock earns no battery hint.
     */
    fun face(
        pending: Int, answered: Boolean, graceOver: Boolean, linked: Boolean, began: Boolean, hinted: Boolean,
        asked: Boolean = false, askOver: Boolean = false, declined: Boolean = false,
    ): DoorbellFace =
        when {
            !began || linked -> DoorbellFace.QUIET
            pending > 0 -> DoorbellFace.WAKING
            answered -> if (graceOver) DoorbellFace.UNANSWERED else DoorbellFace.WAKING
            asked -> if (askOver) DoorbellFace.QUIET else DoorbellFace.ASKING
            declined -> DoorbellFace.QUIET
            hinted -> DoorbellFace.UNANSWERED
            else -> DoorbellFace.QUIET
        }
}

/** One knock exchange with a phone's listener. */
interface KnockTransport {
    /**
     * [connectTimeoutMs] bounds the connect alone. [connected] is called once the connect
     * succeeds. [mayProve] is asked just before the proof is sent; false sends nothing.
     */
    suspend fun knock(
        host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
        connectTimeoutMs: Int = KnockPolicy.CONNECT_TIMEOUT_MS, connected: () -> Unit = {}, mayProve: () -> Boolean,
    ): KnockOutcome
}

/** [KnockTransport] over a plain TCP socket bound to the TV's own LAN address. */
class SocketKnockTransport(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::nanoTime,
) : KnockTransport {

    override suspend fun knock(
        host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
        connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
    ): KnockOutcome = coroutineScope {
        if (!KnockWire.keyUsable(key)) return@coroutineScope KnockOutcome.NO_KEY
        val socket = Socket()
        val work = async(io) { socket.use { exchange(it, host, port, localHost, tvId, keyId, key, connectTimeoutMs, connected, mayProve) } }
        try {
            work.await()
        } catch (e: CancellationException) {
            // Unblocks the read the IO thread is parked in, so a stop never waits out a deadline.
            runCatching { socket.close() }
            throw e
        }
    }

    private fun exchange(
        socket: Socket, host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
        connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
    ): KnockOutcome {
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(localHost), 0))
            socket.connect(InetSocketAddress(InetAddress.getByName(host), port), connectTimeoutMs.coerceAtLeast(1))
        } catch (_: Exception) {
            return KnockOutcome.UNREACHABLE
        }
        connected()
        var proofSent = false
        return try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val phoneNonce = readLine(socket, input, KnockPolicy.HELLO_TIMEOUT_MS)?.let(KnockWire::parseHello)
                ?: return KnockOutcome.NO_HELLO
            val tvNonce = LibraryAuth.randomNonce(random)
            val proof = KnockWire.proof(key, tvId, keyId, phoneNonce, tvNonce, host, port)
            val frame = KnockWire.knock(tvId, keyId, phoneNonce, tvNonce, proof) ?: return KnockOutcome.NO_KEY
            if (!mayProve()) return KnockOutcome.NOT_STARTED
            // From the first byte written the phone may have the proof, so nothing may retry it.
            proofSent = true
            socket.getOutputStream().apply {
                write((frame + "\n").toByteArray(StandardCharsets.UTF_8))
                flush()
            }
            val answer = readLine(socket, input, KnockPolicy.OK_TIMEOUT_MS)
            answer?.let(KnockWire::reply) ?: KnockOutcome.SILENT
        } catch (_: Exception) {
            if (proofSent) KnockOutcome.SILENT else KnockOutcome.NO_HELLO
        }
    }

    /** One `\n`-terminated line within [budgetMs] in total, or null when it is late, long or cut off. */
    private fun readLine(socket: Socket, input: InputStream, budgetMs: Long): String? {
        val deadline = clock() + budgetMs * 1_000_000L
        val out = ByteArrayOutputStream()
        while (true) {
            val leftMs = (deadline - clock()) / 1_000_000L
            if (leftMs <= 0) return null
            socket.soTimeout = leftMs.toInt().coerceAtLeast(1)
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return null
            }
            when {
                b < 0 -> return null
                b == '\n'.code -> return KnockWire.decodeLine(out.toByteArray())
                out.size() >= KnockWire.MAX_LINE_BYTES -> return null
                else -> out.write(b)
            }
        }
    }
}

/**
 * Decides when the TV knocks and what the idle screen says about it. It knocks only while
 * [onStarted] holds and the control server is listening ([onServer]), since the phone's
 * answer is a control resume to that server: once per start, again after the server
 * re-binds, and on [onIdleKey], always only while no phone is linked. A round wakes one phone
 * at a time, most recently proven first, moving on only when one never answered. Without a
 * LAN address it waits rather than failing. A phone that asks its owner holds automatic
 * rounds off for its prompt's life; a round in which phones only declined holds them off for
 * the STARTED period, or until a phone links.
 *
 * A round no phone heard and a phone that answered and never linked are knocked again
 * without a key, after [againGapsMs]: at most that many times. A link lost without a close is
 * knocked once ahead of that series, at most [lostBudget] times between two remote keys. Those
 * rounds leave the screen as it was until a phone answers, and knock only whom
 * [KnockPolicy.unaskedTargets] allows: [controllerKeyId] is the phone whose control socket the
 * TV holds now, [castActive] whether a cast is loading or playing. Both are called with no
 * lock held.
 *
 * [repair] is asked once per phone and series of rounds, when that phone did not accept a
 * connection: true when it cleared something between this TV and that phone's address, so
 * one more knock is worth making at once. It must itself leave a phone that answers alone.
 *
 * [keyFor] reads the pairing store and is called off the main thread with no lock held.
 * [times] outlives this object, so a reopened screen keeps the gaps of the last one.
 * [journal] must never block: it is called under this object's lock.
 */
class TvDoorbell(
    private val book: KnockAddressBook,
    private val pairedKeyIds: () -> Set<String>,
    private val linkedKeyIds: () -> Set<String>,
    private val keyFor: (keyId: String) -> String?,
    private val tvId: () -> String,
    private val localHost: () -> String?,
    private val transport: KnockTransport,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher = Dispatchers.IO,
    private val times: KnockTimes = KnockTimes(),
    private val journal: (event: String, fields: List<Pair<String, Any?>>) -> Unit = { _, _ -> },
    private val againGapsMs: List<Long> = KnockPolicy.AGAIN_GAPS_MS,
    private val lostBudget: Int = KnockPolicy.LOST_BUDGET,
    private val repair: (suspend (host: String) -> Boolean)? = null,
    private val controllerKeyId: () -> String? = { null },
    private val castActive: () -> Boolean = { false },
) {
    private val lock = Any()
    private var started = false
    private var serverReady = false
    private var startOwed = false
    private var rebindOwed = false
    private var round: Job? = null
    private var grace: Job? = null
    private var askTimer: Job? = null
    private var later: Job? = null
    private var generation = 0L
    private var began = false
    private var pending = 0
    private var answered = false
    private var graceOver = false
    private var hinted = false
    private var asked = false
    private var askOver = false
    private var declined = false
    private var notReady = false
    private var linked = false

    /** A round this STARTED period ended declined: no more start or rebind rounds until the next one, or a link. */
    private var declinedThisStart = false

    /** A start or key round has made this STARTED period's start, so a later server round is a rebind. */
    private var startMadeThisPeriod = false

    /** This period's start was dropped because a phone was linked; it is owed again if the last link is lost first. */
    private var linkedSkipOwed = false

    /** The wait before a knock made again without a key. */
    private var again: Job? = null

    /** Knocks made again since the last round a start, a rebind, a key or a lost link began. */
    private var againMade = 0

    /** The owed start is one made again: it keeps the screen, and is named so in the journal. */
    private var againOwed = false

    /** The round out now was made again, so the screen says what it said before it. */
    private var quiet = false
    private var lostLeft = lostBudget
    private val repairedHosts = HashSet<String>()

    /** Why the owed start last waited, journaled if the STARTED period ends with it still owed. */
    private var deferredBy: String? = null
    private val skipsJournaled = HashSet<String>()
    private var roundTrigger = "start"
    private var roundPhones = 0
    private var roundSweep = SweepMark.NONE
    private val roundOutcomes = ArrayList<KnockOutcome>()

    private val _face = MutableStateFlow(DoorbellFace.QUIET)
    val face: StateFlow<DoorbellFace> = _face.asStateFlow()

    fun onStarted() {
        synchronized(lock) {
            started = true
            newSeriesLocked()
            startOwed = true
            declinedThisStart = false
            startMadeThisPeriod = false
            linkedSkipOwed = false
            deferredBy = null
            skipsJournaled.clear()
            lostLeft = lostBudget
        }
        startIfDue()
    }

    fun onStopped() = synchronized(lock) {
        if (started && startOwed && !againOwed) deferredBy?.let(::skipLocked)
        started = false
        serverReady = false
        startOwed = false
        rebindOwed = false
        linkedSkipOwed = false
        later?.cancel()
        later = null
        newSeriesLocked()
        endRoundLocked()
    }

    /** Whether the control server is listening on the LAN; [rebound] when it has just (re)bound. */
    fun onServer(bound: Boolean, rebound: Boolean) {
        synchronized(lock) {
            serverReady = bound
            if (bound && rebound) {
                startOwed = true
                if (started) rebindOwed = true
            }
        }
        startIfDue()
    }

    /** A remote key on the idle screen. Called for every key, auto-repeat included. */
    fun onIdleKey() {
        if (!synchronized(lock) {
                lostLeft = lostBudget
                keyMayKnockLocked()
            }
        ) return
        val linkedNow = linkedKeyIds()
        val targets = KnockPolicy.targets(pairedKeyIds(), book.snapshot(), linkedNow)
        val local = localHost()
        synchronized(lock) {
            if (!keyMayKnockLocked() || linkedNow.isNotEmpty() || targets.isEmpty() || local == null) return
            beginLocked(targets, linkedNow, isStart = false)
        }
        logBegin("key", targets.size)
    }

    private fun keyMayKnockLocked(): Boolean =
        started && serverReady && round?.isActive != true && KnockPolicy.keyMayKnock(linked, times.lastRoundAtMs, clock())

    /**
     * Whether any phone's library socket is authenticated. A link ends the round: once it
     * drops, the screen says nothing about a knock until a new round begins. A start the link
     * held off is owed again when the last link is [lost] (no close from the phone), unless a
     * round has run since: a phone that closed its socket on purpose is not knocked back.
     */
    fun onLinkChanged(anyLinked: Boolean, lost: Boolean) {
        val owedAgain = synchronized(lock) {
            val wasLinked = linked
            linked = anyLinked
            if (wasLinked && !anyLinked) times.lastLinkEndedAtMs = clock()
            if (anyLinked) {
                if (started && startOwed && !againOwed) skipLinkedLocked()
                startOwed = false
                rebindOwed = false
                later?.cancel()
                later = null
                newSeriesLocked()
                // A phone linked after all, so "not now" no longer speaks for this period.
                declinedThisStart = false
                times.lastAnsweredAtMs = null
                endRoundLocked()
                false
            } else {
                publishLocked()
                (started && linkedSkipOwed && lost).also { owed ->
                    linkedSkipOwed = false
                    if (owed) {
                        startOwed = true
                    } else if (started && lost && wasLinked && lostLeft > 0) {
                        // The phone did not mean to leave, and asleep it cannot come back unasked.
                        lostLeft--
                        newSeriesLocked()
                        // Its own knock, ahead of the series: that one's failure starts the waits.
                        armAgainLocked(KnockPolicy.LOST_GAP_MS, counts = false)
                    }
                }
            }
        }
        if (owedAgain) startIfDue()
    }

    private fun startIfDue() {
        if (!synchronized(lock) {
                if (started && startOwed && !serverReady) deferredBy = "not_ready"
                startMayBeDueLocked()
            }
        ) return
        val linkedNow = linkedKeyIds()
        val everyone = KnockPolicy.targets(pairedKeyIds(), book.snapshot(), linkedNow)
        val unasked = KnockPolicy.unaskedTargets(everyone, controllerKeyId(), castActive())
        val local = localHost()
        var knocked = 0
        synchronized(lock) {
            // A round still out keeps the start owed: it is made once that round ends.
            if (!startMayBeDueLocked()) return
            // A rebind owed with it is a trigger of its own, so that round knocks everyone.
            val targets = if (againOwed && !rebindOwed) unasked else everyone
            // The phone already heard this period's knock and answered with its owner's choice.
            if (declinedThisStart) {
                startOwed = false
                rebindOwed = false
                againOwed = false
                return
            }
            // A rebind stays owed: the ask window's end makes it.
            if (askingLocked()) {
                if (!rebindOwed) startOwed = false
                againOwed = false
                return
            }
            // A second phone's login would displace the linked one's.
            if (targets.isEmpty() || linkedNow.isNotEmpty() || linked) {
                // One made again is nobody's start: nothing is journaled or owed for it.
                if (!againOwed) {
                    if (linkedNow.isNotEmpty() || linked) skipLinkedLocked() else skipLocked("no_target")
                }
                startOwed = false
                rebindOwed = false
                againOwed = false
                return
            }
            // Still owed: the next server pass, which follows every address change, tries again.
            if (local == null) {
                deferredBy = "no_lan"
                return
            }
            val now = clock()
            val answeredAt = times.lastAnsweredAtMs
            // A phone answering an address the TV has since re-bound away from may never arrive.
            if (!rebindOwed && answeredAt != null && KnockPolicy.stillConnecting(answeredAt, now)) {
                startOwed = false
                againOwed = false
                if (!(began && answered)) showConnectingLocked(answeredAt, now)
                return
            }
            val wait = KnockPolicy.startWaitMs(times.lastRoundAtMs, now)
            if (wait > 0) {
                deferredBy = "gap"
                if (later?.isActive != true) {
                    later = scope.launch {
                        delay(wait)
                        synchronized(lock) { later = null }
                        startIfDue()
                    }
                }
                return
            }
            beginLocked(targets, linkedNow, isStart = true)
            knocked = targets.size
        }
        logBegin("start", knocked)
    }

    private fun startMayBeDueLocked(): Boolean = started && serverReady && startOwed && round?.isActive != true

    private fun askingLocked(): Boolean = began && asked && !askOver && !answered

    private fun beginLocked(targets: List<String>, linkedNow: Set<String>, isStart: Boolean) {
        times.lastRoundAtMs = clock()
        // A rebind owed with it is news of its own: that round is the rebind's.
        val isAgain = isStart && againOwed && !rebindOwed
        roundTrigger = when {
            !isStart -> "key"
            isAgain -> "again"
            rebindOwed && startMadeThisPeriod -> "rebind"
            else -> "start"
        }
        if (isAgain) {
            again?.cancel()
            again = null
            againOwed = false
        } else {
            newSeriesLocked()
        }
        // One made again says nothing new until a phone answers it.
        val keptHint = isAgain && (hinted || (answered && graceOver))
        quiet = isAgain
        roundPhones = targets.size
        roundSweep = SweepMark.NONE
        roundOutcomes.clear()
        deferredBy = null
        // Any round knocks every phone a start would, so it makes an owed start.
        val makesStart = isStart || startOwed
        if (makesStart) startMadeThisPeriod = true
        startOwed = false
        rebindOwed = false
        linkedSkipOwed = false
        val ofRound = ++generation
        began = true
        pending = 1
        answered = false
        graceOver = false
        hinted = keptHint
        asked = false
        askOver = false
        declined = false
        notReady = false
        linked = linkedNow.isNotEmpty()
        grace?.cancel()
        grace = null
        askTimer?.cancel()
        askTimer = null
        publishLocked()
        round = scope.launch {
            for (keyId in targets) {
                val (outcome, sweep) = ring(keyId, ofRound)
                val next = synchronized(lock) {
                    if (!started || generation != ofRound) return@launch
                    roundSweep = maxOf(roundSweep, sweep)
                    recordLocked(outcome, ofRound)
                    KnockPolicy.triesNext(outcome)
                }
                if (!next) break
            }
            synchronized(lock) {
                if (!started || generation != ofRound) return@launch
                pending = 0
                round = null
                // A start that found no LAN address has not been made yet.
                if (makesStart && notReady) startOwed = true
                val best = KnockPolicy.best(roundOutcomes)
                if (best == KnockOutcome.DECLINED) {
                    declinedThisStart = true
                    startOwed = false
                    rebindOwed = false
                }
                journalRoundLocked()
                publishLocked()
                if (KnockPolicy.knocksAgain(best)) armAgainLocked()
            }
            startIfDue()
        }
    }

    private fun recordLocked(outcome: KnockOutcome, ofRound: Long) {
        roundOutcomes += outcome
        // One made again adds no hint of its own: nobody asked for it, so its failure is not news.
        if (!quiet && KnockPolicy.hints(outcome)) hinted = true
        if (outcome == KnockOutcome.NO_LAN) notReady = true
        when (outcome) {
            KnockOutcome.ANSWERED -> {
                times.lastAnsweredAtMs = clock()
                if (!answered) {
                    answered = true
                    graceLocked(ofRound, KnockPolicy.CONNECTING_GRACE_MS)
                }
            }
            KnockOutcome.ASKED -> if (!asked) {
                asked = true
                askTimerLocked(ofRound)
            }
            KnockOutcome.DECLINED -> declined = true
            else -> Unit
        }
        publishLocked()
    }

    /** The screen of a round whose phone answered at [answeredAtMs] and may still be connecting. */
    private fun showConnectingLocked(answeredAtMs: Long, nowMs: Long) {
        val ofRound = ++generation
        quiet = false
        began = true
        pending = 0
        answered = true
        graceOver = false
        hinted = false
        asked = false
        askOver = false
        declined = false
        askTimer?.cancel()
        askTimer = null
        graceLocked(ofRound, KnockPolicy.CONNECTING_GRACE_MS - (nowMs - answeredAtMs))
        publishLocked()
    }

    private fun graceLocked(ofRound: Long, ms: Long) {
        grace?.cancel()
        grace = scope.launch {
            delay(ms)
            synchronized(lock) {
                if (generation != ofRound) return@synchronized
                graceOver = true
                publishLocked()
                // It heard the knock and no link followed: its dial failed, or it is busy.
                armAgainLocked()
            }
        }
    }

    private fun askTimerLocked(ofRound: Long) {
        askTimer?.cancel()
        askTimer = scope.launch {
            delay(KnockPolicy.ASK_WINDOW_MS)
            val current = synchronized(lock) {
                if (generation != ofRound) return@launch
                askOver = true
                publishLocked()
                askTimer = null
                true
            }
            if (current) startIfDue()
        }
    }

    /**
     * Knocks again by itself after [waitMs], unless the series is spent. The start it owes then
     * goes through every check a start does: a link, an ask or a decline meanwhile drops it.
     */
    private fun armAgainLocked(
        waitMs: Long? = KnockPolicy.againWaitMs(againMade, againGapsMs),
        counts: Boolean = true,
    ) {
        if (waitMs == null || !started || linked || again?.isActive == true) return
        again = scope.launch {
            delay(waitMs)
            synchronized(lock) {
                again = null
                if (!started || linked) return@launch
                // A start still owed knocks the same phones under its own name, and knocks again after.
                if (startOwed) return@launch
                if (counts) againMade++
                againOwed = true
                startOwed = true
            }
            startIfDue()
        }
    }

    /** Whatever was being knocked again is over: the next unanswered round starts its own series. */
    private fun newSeriesLocked() {
        again?.cancel()
        again = null
        // Only the knock made again owed that start ([armAgainLocked] leaves a real one alone).
        if (againOwed) startOwed = false
        againOwed = false
        againMade = 0
        repairedHosts.clear()
    }

    private fun endRoundLocked() {
        if (round?.isActive == true) journalRoundLocked()
        quiet = false
        generation++
        round?.cancel()
        round = null
        grace?.cancel()
        grace = null
        askTimer?.cancel()
        askTimer = null
        began = false
        pending = 0
        answered = false
        graceOver = false
        hinted = false
        asked = false
        askOver = false
        declined = false
        publishLocked()
    }

    /** The phone's outcome, and whether a sweep ran and whether its outcome came from a swept port. */
    private suspend fun ring(keyId: String, ofRound: Long): Pair<KnockOutcome, SweepMark> {
        book.snapshot()[keyId]?.host?.let { host ->
            val wait = KnockPolicy.admissionWaitMs(times.connectedAt(host), clock())
            if (wait > 0) delay(wait)
        }
        var outcome = KnockOutcome.UNREACHABLE
        var attempt = 0
        while (true) {
            attempt++
            outcome = attempt(keyId)
            if (!KnockPolicy.retries(outcome, attempt)) break
            delay(KnockPolicy.RETRY_GAP_MS)
        }
        FlickLog.i("doorbell", "knock end outcome=${outcome.name.lowercase()} attempts=$attempt")
        if (outcome != KnockOutcome.UNREACHABLE) return outcome to SweepMark.NONE
        if (repaired(keyId, ofRound)) {
            outcome = attempt(keyId)
            FlickLog.i("doorbell", "knock repaired outcome=${outcome.name.lowercase()}")
            if (outcome != KnockOutcome.UNREACHABLE) return outcome to SweepMark.NONE
        }
        if (book.snapshot()[keyId]?.port == null) return outcome to SweepMark.NONE
        synchronized(lock) { if (generation == ofRound) roundSweep = maxOf(roundSweep, SweepMark.MISSED) }
        val swept = sweep(keyId) ?: return outcome to SweepMark.MISSED
        FlickLog.i("doorbell", "knock sweep outcome=${swept.name.lowercase()}")
        val fromListener = swept == KnockOutcome.SILENT || KnockPolicy.sweepFound(swept)
        return swept to if (fromListener) SweepMark.FOUND else SweepMark.MISSED
    }

    /** Whether [repair] cleared something on the way to [keyId]'s host: asked once per host and series. */
    private suspend fun repaired(keyId: String, ofRound: Long): Boolean {
        val fix = repair ?: return false
        val host = book.snapshot()[keyId]?.host ?: return false
        // Too soon after a link is not spent: a later round of the series may still ask.
        if (!KnockPolicy.mayRepair(times.lastLinkEndedAtMs, clock())) return false
        if (!synchronized(lock) { started && generation == ofRound && repairedHosts.add(host) }) return false
        return fix(host)
    }

    /**
     * The other listener ports on the stored host, one connect each within [KnockPolicy.SWEEP_BUDGET_MS]
     * in total, until one says hello and then answers or goes silent. Null when none did. A port
     * whose knock the phone accepted becomes the stored one.
     */
    private suspend fun sweep(keyId: String): KnockOutcome? {
        val stored = book.snapshot()[keyId]?.port ?: return null
        val deadline = clock() + KnockPolicy.SWEEP_BUDGET_MS
        for (port in KnockPolicy.sweepPorts(stored)) {
            val left = deadline - clock()
            if (left <= 0) break
            val outcome = attempt(keyId, port, left.coerceAtMost(KnockPolicy.CONNECT_TIMEOUT_MS.toLong()).toInt())
            if (KnockPolicy.sweepGoesOn(outcome)) continue
            if (KnockPolicy.sweepFound(outcome)) {
                withContext(work) { book.recordPort(keyId, port) { keyFor(keyId) != null } }
            }
            return outcome
        }
        return null
    }

    /** One knock at [keyId]'s stored host, at [portOverride] or else its stored port. */
    private suspend fun attempt(
        keyId: String, portOverride: Int? = null, connectTimeoutMs: Int = KnockPolicy.CONNECT_TIMEOUT_MS,
    ): KnockOutcome {
        if (!synchronized(lock) { started }) return KnockOutcome.NOT_STARTED
        // The key first: a phone forgotten mid-round is gone, not unreachable.
        val key = withContext(work) { keyFor(keyId) } ?: return KnockOutcome.NO_KEY
        val address = book.snapshot()[keyId]
        val host = address?.host
        val port = portOverride ?: address?.port
        if (host == null || port == null) return KnockOutcome.UNREACHABLE
        val local = localHost() ?: return KnockOutcome.NO_LAN
        return transport.knock(
            host, port, local, tvId(), keyId, key, connectTimeoutMs,
            connected = { times.onConnected(host, clock()) },
        ) { synchronized(lock) { started } }
    }

    private fun logBegin(trigger: String, phones: Int) {
        FlickLog.i("doorbell", "knock begin trigger=$trigger phones=$phones")
    }

    private fun journalRoundLocked() {
        val outcome = KnockPolicy.best(roundOutcomes) ?: KnockOutcome.NOT_STARTED
        journal(
            "knock_round",
            listOf(
                "trigger" to roundTrigger, "phones" to roundPhones, "outcome" to outcome.name.lowercase(),
                "sweep" to roundSweep.name.lowercase(),
            ),
        )
    }

    private fun skipLocked(reason: String) {
        if (skipsJournaled.add(reason)) journal("knock_skip", listOf("reason" to reason))
    }

    private fun skipLinkedLocked() {
        skipLocked("linked")
        linkedSkipOwed = true
    }

    /** Ordered: a round reports the furthest any of its phones' sweeps got. */
    private enum class SweepMark { NONE, MISSED, FOUND }

    private fun publishLocked() {
        val out = if (quiet) 0 else pending
        _face.value = KnockPolicy.face(out, answered, graceOver, linked, began, hinted, asked, askOver, declined)
    }
}
