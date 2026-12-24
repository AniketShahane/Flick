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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

/** Why the idle screen says the phone could not be woken; [GENERIC] is today's text. */
enum class KnockReason(val wire: String) {
    GENERIC("generic"),

    /**
     * The phone's last address refused every port and no listener was found elsewhere: Flick
     * is not running there, or the address now belongs to another device.
     */
    NOT_RUNNING("not_running"),

    /** Only silence at the phone's address and nothing found on the LAN. */
    NOT_FOUND("not_found"),

    /** The phone's listener took this TV's proof and closed: it no longer holds this pairing. */
    REFUSED("refused"),

    /** The phone answered and never connected. */
    NO_LINK("no_link"),
}

/**
 * How one knock attempt ended. NO_HELLO covers every failure after the connect and before a
 * proof went out; SILENT only a phone that said nothing after the proof. ANSWERED, ASKED and
 * DECLINED are the three `knockOk` replies (library-channel §13.2).
 */
enum class KnockOutcome { ANSWERED, ASKED, DECLINED, NO_LAN, UNREACHABLE, NO_HELLO, SILENT, NO_KEY, NOT_STARTED }

/** What began a round: what a search inside it may cost. */
enum class RoundKind { START, KEY, AGAIN, TAIL }

/** How a knock attempt failed, finer than its [KnockOutcome]: what the idle screen's reason and the journal read. */
enum class KnockDetail(val wire: String) {
    NONE("none"),

    /** This TV's own network refused the socket (no address to bind, no route out): [KnockOutcome.NO_LAN]. */
    TV_NETWORK("tv_network"),

    /** The host answered and nothing listens on the port. */
    REFUSED("refused"),

    /** The connect got no answer in time. */
    TIMEOUT("timeout"),

    /** Nothing answered at that address on the LAN. */
    NO_ROUTE("no_route"),
    CONNECT_FAILED("connect_failed"),
    HELLO_TIMEOUT("hello_timeout"),
    HELLO_CLOSED("hello_closed"),
    HELLO_BAD("hello_bad"),

    /** The listener read the proof and closed at once without a reply: it did not accept it. */
    PROOF_CLOSED("proof_closed"),

    /** The listener closed without a reply, but too long after the proof to be turning it away. */
    PROOF_CLOSED_LATE("proof_closed_late"),
    PROOF_RESET("proof_reset"),
    PROOF_TIMEOUT("proof_timeout"),
    REPLY_BAD("reply_bad"),
}

data class KnockResult(val outcome: KnockOutcome, val detail: KnockDetail = KnockDetail.NONE)

/** What a failed bind or connect says about where the fault is. */
object KnockErrors {
    /**
     * Android reports connect failures as `ConnectException` / `NoRouteToHostException` whose
     * message carries the errno name (EADDRNOTAVAIL is a NoRouteToHostException there), and
     * the JVM as plain text, so the text of the whole cause chain is read.
     */
    fun ofConnect(failure: Throwable): KnockDetail {
        if (failure is java.net.SocketTimeoutException) return KnockDetail.TIMEOUT
        val text = generateSequence(failure) { it.cause }.take(4)
            .joinToString(" ") { it.message.orEmpty() }
        return when {
            failure is java.net.BindException || TV_SIDE.any { it in text } -> KnockDetail.TV_NETWORK
            REFUSED.any { it in text } -> KnockDetail.REFUSED
            failure is java.net.NoRouteToHostException || NO_ROUTE.any { it in text } -> KnockDetail.NO_ROUTE
            TIMED_OUT.any { it in text } -> KnockDetail.TIMEOUT
            else -> KnockDetail.CONNECT_FAILED
        }
    }

    fun outcomeOf(detail: KnockDetail): KnockOutcome =
        if (detail == KnockDetail.TV_NETWORK) KnockOutcome.NO_LAN else KnockOutcome.UNREACHABLE

    private val TV_SIDE = listOf(
        "EADDRNOTAVAIL", "Address not available", "Cannot assign requested address",
        "ENETUNREACH", "Network is unreachable", "ENETDOWN", "Network is down", "ENONET",
    )
    private val REFUSED = listOf("ECONNREFUSED", "Connection refused")
    private val NO_ROUTE = listOf("EHOSTUNREACH", "No route to host", "Host unreachable", "EHOSTDOWN")
    private val TIMED_OUT = listOf("ETIMEDOUT", "timed out")
}

/**
 * The doorbell's clocks (elapsed-realtime ms), held for the life of the process rather than
 * one screen's, so leaving and reopening the app keeps its gaps and its connecting window.
 * Never persisted: elapsed time means nothing after a reboot. [uptime] is the clock that
 * stops in deep sleep (`SystemClock.uptimeMillis`), which tells a link lost while the TV
 * slept from one lost while it was awake; null when sleep cannot be told.
 */
class KnockTimes(private val uptime: (() -> Long)? = null) {
    @Volatile var lastRoundAtMs: Long? = null
    @Volatile var lastAnsweredAtMs: Long? = null
    private val connectedAtMs = HashMap<String, Long>()

    /** Per phone: the elapsed-realtime of the mark, and [uptime] when it was made. */
    private val heardAtMs = HashMap<String, Pair<Long, Long?>>()
    private val searchedAtMs = HashMap<String, Long>()
    private val found = HashMap<String, Pair<KnockAddress, Long>>()

    /** The last time this TV knew [keyId] was talking to it, on its control or `/library` socket. */
    fun heardAt(keyId: String): Long? = synchronized(heardAtMs) { heardAtMs[keyId]?.first }

    fun onHeard(keyId: String, nowMs: Long) = synchronized(heardAtMs) { heardAtMs[keyId] = nowMs to uptime?.invoke() }

    /**
     * A socket of [keyId]'s ended at [nowMs]. The phone answers pings without the app, so a
     * healthy idle link reads no frame for minutes: its end, not its last frame, is when the
     * two were last talking, and both ends may hold their direct link for up to 32 s after.
     * A close the phone sent ([peerClosed]) is heard outright. A link lost while the TV slept
     * (its elapsed time ran [KnockPolicy.SLEEP_SLACK_MS] past its uptime since the last mark)
     * keeps its last mark: nothing crossed it while the TV was asleep. So does one a ping check
     * found dead ([unanswered]): its pings went unanswered, which on a TV that stays awake in
     * standby is the only sign that nothing crossed it.
     */
    fun onLinkEnded(keyId: String, nowMs: Long, peerClosed: Boolean, unanswered: Boolean = false) = synchronized(heardAtMs) {
        val nowUp = uptime?.invoke()
        val last = heardAtMs[keyId]
        val lastUp = last?.second
        val slept = last != null && lastUp != null && nowUp != null &&
            (nowMs - last.first) - (nowUp - lastUp) >= KnockPolicy.SLEEP_SLACK_MS
        if (peerClosed || (!slept && !(unanswered && last != null))) heardAtMs[keyId] = nowMs to nowUp
    }

    fun searchedAt(keyId: String): Long? = synchronized(searchedAtMs) { searchedAtMs[keyId] }

    fun onSearched(keyId: String, nowMs: Long) = synchronized(searchedAtMs) { searchedAtMs[keyId] = nowMs }

    /**
     * Where a LAN search last found [keyId]'s listener, while the book still holds the entry
     * it held then ([proven]): a `knockOk` proves nothing about who sent it, so a found host
     * is never stored, and a newer proven host from an authenticated socket wins.
     */
    fun foundAt(keyId: String, proven: Long): KnockAddress? = synchronized(found) {
        found[keyId]?.takeIf { it.second == proven }?.first ?: run {
            found.remove(keyId)
            null
        }
    }

    fun onFound(keyId: String, address: KnockAddress, proven: Long) = synchronized(found) { found[keyId] = address to proven }

    fun forgetFound(keyId: String) = synchronized(found) { found.remove(keyId) }

    /** When a knock last connected to the phone at [host]: the moment it could have admitted one. */
    fun connectedAt(host: String): Long? = synchronized(connectedAtMs) { connectedAtMs[host] }

    /** Hosts a knock connected to under [KnockPolicy.ADMISSION_GAP_MS] before [nowMs]: one more there is refused. */
    fun admittingHosts(nowMs: Long): Set<String> = synchronized(connectedAtMs) {
        connectedAtMs.filterValues { nowMs - it < KnockPolicy.ADMISSION_GAP_MS }.keys.toSet()
    }

    fun onConnected(host: String, nowMs: Long) = synchronized(connectedAtMs) {
        connectedAtMs.values.removeAll { nowMs - it >= KnockPolicy.ADMISSION_GAP_MS }
        connectedAtMs[host] = nowMs
    }

    companion object {
        val process = KnockTimes { android.os.SystemClock.uptimeMillis() }
    }
}

/** The doorbell's timing and choices, kept apart from sockets and coroutines. */
object KnockPolicy {
    const val CONNECT_TIMEOUT_MS = 2_500

    /**
     * From the connect to the phone's hello, and from the proof to its reply. The phone may
     * take up to its own deadline, 3.5 s from accepting the connection (2 s on older phones),
     * and acts on a knock it answers late: reading that as silence would move a round on to
     * another phone, or knock again a phone that is already dialling.
     */
    const val HELLO_TIMEOUT_MS = 2_500L
    const val OK_TIMEOUT_MS = 3_500L

    /**
     * A close within this long of the proof being written is the phone turning the proof
     * away; a later one is its deadline passing or the connection failing.
     */
    const val PROOF_EOF_QUICK_MS = 1_000L

    /**
     * ...and only within this long of the connect: an older phone drops a knock 2 s after
     * accepting it, which with a slow hello can land under [PROOF_EOF_QUICK_MS] after the proof.
     */
    const val PROOF_EOF_CONNECT_MS = 1_800L

    /** Whether a close [sinceProofMs] after the proof and [sinceConnectMs] after the connect turned the proof away. */
    fun proofTurnedAway(sinceProofMs: Long, sinceConnectMs: Long): Boolean =
        sinceProofMs < PROOF_EOF_QUICK_MS && sinceConnectMs < PROOF_EOF_CONNECT_MS

    /** How far elapsed time may run past uptime between two marks before the TV is taken to have slept. */
    const val SLEEP_SLACK_MS = 5_000L
    const val ATTEMPTS = 2
    const val RETRY_GAP_MS = 1_500L
    const val KEY_GAP_MS = 10_000L

    /**
     * How long after `knockOk` the screen keeps saying it is waking the phone. The phone's dial
     * can take a liveness ping, a dial (3 s to connect, then up to 6 s with the TV answering), a
     * short pause after a direct-link release, a second dial and then the `/library` handshake
     * (library-channel §13.3); a phone woken from deep sleep adds its own seconds to each. An
     * older phone dials with 6-s connect timeouts and a 1-s pause, which this also covers.
     */
    const val CONNECTING_GRACE_MS = 30_000L

    /**
     * How long from the start of a series the screen keeps saying it is waking the phone while
     * knocks made again are still to come: one unanswered round is usually a phone whose Wi-Fi
     * was asleep, and the 10-s knock after it links.
     */
    const val PATIENCE_MS = 35_000L

    /**
     * After [AGAIN_GAPS_MS] are spent, one quiet round this often for as long as [TAIL_SPAN_MS]
     * from the start of the series, so a phone that comes back to the Wi-Fi is still found.
     * Far apart enough that its admission and battery cost nothing.
     */
    const val TAIL_GAP_MS = 120_000L
    const val TAIL_SPAN_MS = 30 * 60_000L

    /**
     * Start rounds that found the TV's own network unusable and are owed again at once, per
     * STARTED period. After that the next server pass or address change owes it, so a network
     * that never works is not knocked at every few seconds for as long as the app is open.
     */
    const val NO_LAN_ROUNDS = 10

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
     * The LAN search for a phone whose stored address failed, or that has none. Its hosts are
     * a /22 or narrower prefix whole, or for a wider prefix the /24s holding the TV and the
     * stored phone host, nearest first; it knocks as many of them as [searchReach] allows,
     * which with every host silent is a /24 at both ports, and of a /22 only the nearest.
     * A host that refuses at once costs milliseconds, so a real LAN gets further.
     */
    const val SEARCH_WIDE_PREFIX = 22
    const val SEARCH_CONCURRENCY = 128
    const val SEARCH_CONNECT_TIMEOUT_MS = 2_000
    const val SEARCH_BUDGET_MS = 12_000L

    /** Between two searches for one phone in a start or a knock made again. */
    const val SEARCH_GAP_MS = 120_000L

    /** Between two searches started by remote keys. */
    const val SEARCH_KEY_GAP_MS = 30_000L

    /**
     * Between two searches in the slow tail. Each one ARP-resolves a few hundred absent
     * addresses, a broadcast that wakes every power-saving Wi-Fi device in the home.
     */
    const val SEARCH_TAIL_GAP_MS = 360_000L

    /** The (host, port) pairs a search is sure to reach when every connect times out. */
    fun searchReach(
        budgetMs: Long = SEARCH_BUDGET_MS, concurrency: Int = SEARCH_CONCURRENCY, connectTimeoutMs: Int = SEARCH_CONNECT_TIMEOUT_MS,
    ): Int = (budgetMs / connectTimeoutMs).toInt() * concurrency

    /** The phone's first two bind choices: a third is a phone with two other apps on its ports. */
    val SEARCH_PORTS = listOf(LISTENER_PORTS.first, LISTENER_PORTS.first + 1)

    /**
     * The hosts a search tries, nearest the stored phone host or the TV first. [prefixLength]
     * null is read as /24. Never the TV itself, the network or broadcast address, a host in
     * [tried], or anything outside the TV's own network.
     */
    fun searchHosts(tvHost: String, prefixLength: Int?, storedHost: String?, tried: Set<String>): List<String> {
        val tv = ipv4(tvHost) ?: return emptyList()
        val prefix = prefixLength?.takeIf { it in 1..32 } ?: 24
        if (prefix > 30) return emptyList()
        val mask = (0xFFFF_FFFFL shl (32 - prefix)) and 0xFFFF_FFFFL
        val network = tv and mask
        val broadcast = network or (mask.inv() and 0xFFFF_FFFFL)
        val stored = storedHost?.let(::ipv4)?.takeIf { it and mask == network }
        val ranges = if (prefix >= SEARCH_WIDE_PREFIX) {
            listOf(network + 1 until broadcast)
        } else {
            listOfNotNull(tv, stored).map { it and 0xFFFF_FF00L }.distinct().map { block ->
                maxOf(block, network + 1)..minOf(block + 255, broadcast - 1)
            }
        }
        val skip = tried.mapNotNullTo(HashSet(), ::ipv4) + tv
        val near = { h: Long -> minOf(kotlin.math.abs(h - tv), stored?.let { kotlin.math.abs(h - it) } ?: Long.MAX_VALUE) }
        return ranges.asSequence().flatMap { it.asSequence() }
            .filter { it !in skip }
            .distinct()
            .sortedWith(compareBy<Long>(near).thenBy { it })
            .map(::dotted)
            .filter(KnockAddressCodec::privateIpv4)
            .toList()
    }

    /** The (host, port) pairs a search tries, in order: every host at the phone's first port, then the next. */
    fun searchPairs(hosts: List<String>): List<Pair<String, Int>> = SEARCH_PORTS.flatMap { port -> hosts.map { it to port } }

    fun searchDue(lastSearchAtMs: Long?, nowMs: Long, kind: RoundKind): Boolean {
        val gap = when (kind) {
            RoundKind.KEY -> SEARCH_KEY_GAP_MS
            RoundKind.TAIL -> SEARCH_TAIL_GAP_MS
            RoundKind.START, RoundKind.AGAIN -> SEARCH_GAP_MS
        }
        return lastSearchAtMs == null || nowMs - lastSearchAtMs >= gap
    }

    /**
     * Whether a phone whose stored address ended in [outcome] is searched for: only one that
     * never connected there. A listener that took the connection and said nothing is almost
     * certainly the phone, slow or holding its admission.
     */
    fun searchesAfter(outcome: KnockOutcome?): Boolean = outcome == null || outcome == KnockOutcome.UNREACHABLE

    /**
     * Whether a `knockOk` from a host no authenticated socket proved (one a search found) ends
     * the search: any of the three replies. Anything on the LAN can send one, so none of them
     * may hold rounds off for longer than a proven one would: a decline from such a host never
     * switches off the period's start rounds, and an ask holds them off only for its window.
     */
    fun unprovenCounts(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.ANSWERED || outcome == KnockOutcome.ASKED || outcome == KnockOutcome.DECLINED

    /** Whether such a reply's host is remembered for this process's next knocks: a phone that is connecting or asking. */
    fun unprovenFinds(outcome: KnockOutcome): Boolean = outcome == KnockOutcome.ANSWERED || outcome == KnockOutcome.ASKED

    /** Whether a search's knock that ended in [outcome] had a listener greet it. */
    fun greeted(outcome: KnockOutcome): Boolean =
        outcome == KnockOutcome.SILENT || outcome == KnockOutcome.NOT_STARTED || unprovenCounts(outcome)

    private fun ipv4(value: String): Long? {
        if (!KnockAddressCodec.privateIpv4(value)) return null
        return value.split('.').fold(0L) { acc, part -> (acc shl 8) or part.toLong() }
    }

    private fun dotted(value: Long): String = (3 downTo 0).joinToString(".") { ((value shr (it * 8)) and 0xFF).toString() }

    /**
     * Paired, unlinked phones with no stored host, which only a search can find. A phone with
     * a host and no port never had a `/library` link, so it has no doorbell to search for.
     */
    fun searchOnlyTargets(paired: Set<String>, book: Map<String, KnockAddress>, linked: Set<String>): List<String> =
        paired.filter { it !in linked && book[it]?.host == null }.sorted()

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

    /** [lastHeardAtMs]: [KnockTimes.heardAt] for that phone, on the elapsed-realtime clock. */
    fun mayRepair(lastHeardAtMs: Long?, nowMs: Long): Boolean =
        lastHeardAtMs == null || nowMs - lastHeardAtMs >= REPAIR_QUIET_MS

    /**
     * Whether a round whose best outcome was [best] may be followed by the slow tail: only one
     * that reached no listener. A phone that took the connection is there, and is knocked again
     * only by the series' own gaps.
     */
    fun tails(best: KnockOutcome?): Boolean = best == KnockOutcome.UNREACHABLE

    /** The wait before a quiet tail round, or null once the tail is past [spanMs] from the series' start. */
    fun tailWaitMs(seriesBeganAtMs: Long?, nowMs: Long, gapMs: Long = TAIL_GAP_MS, spanMs: Long = TAIL_SPAN_MS): Long? =
        seriesBeganAtMs?.takeIf { nowMs + gapMs - it <= spanMs }?.let { gapMs }

    /**
     * Why no phone heard a round, from the [details] of one phone's knocks at its stored or
     * swept addresses (never a search's): the most recently proven phone the round knocked.
     * [searchedNothing]: a search for it ran and found no listener.
     * [proofRefusals]: rounds of this series a phone closed on the proof: one alone can be a
     * phone's deadline passing, two is a phone that no longer holds this pairing.
     */
    fun reason(details: Collection<KnockDetail>, searchedNothing: Boolean, proofRefusals: Int): KnockReason {
        val connects = setOf(KnockDetail.REFUSED, KnockDetail.TIMEOUT, KnockDetail.NO_ROUTE)
        return when {
            proofRefusals >= 2 -> KnockReason.REFUSED
            details.isEmpty() -> if (searchedNothing) KnockReason.NOT_FOUND else KnockReason.GENERIC
            !details.all { it in connects } -> KnockReason.GENERIC
            KnockDetail.REFUSED in details -> KnockReason.NOT_RUNNING
            else -> KnockReason.NOT_FOUND
        }
    }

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
        asked: Boolean = false, askOver: Boolean = false, declined: Boolean = false, patient: Boolean = false,
    ): DoorbellFace {
        val unanswered = if (patient) DoorbellFace.WAKING else DoorbellFace.UNANSWERED
        return when {
            !began || linked -> DoorbellFace.QUIET
            pending > 0 -> DoorbellFace.WAKING
            answered -> if (graceOver) unanswered else DoorbellFace.WAKING
            asked -> if (askOver) DoorbellFace.QUIET else DoorbellFace.ASKING
            declined -> DoorbellFace.QUIET
            hinted -> unanswered
            else -> DoorbellFace.QUIET
        }
    }

    /**
     * [patient]'s rule: knocks made again are still to come, and either the series began under
     * [PATIENCE_MS] ago or fewer than two of its rounds have ended ([roundsDone]). A first round
     * that searched can run past 25 s, so the knock made again after it may still be out at
     * [PATIENCE_MS], and it is the one that usually links.
     */
    fun patient(followUps: Boolean, seriesBeganAtMs: Long?, nowMs: Long, roundsDone: Int = Int.MAX_VALUE): Boolean =
        followUps && seriesBeganAtMs != null && (nowMs - seriesBeganAtMs < PATIENCE_MS || roundsDone < 2)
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

    /** [knock], and how it failed when it did. */
    suspend fun knockDetailed(
        host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
        connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
    ): KnockResult = KnockResult(knock(host, port, localHost, tvId, keyId, key, connectTimeoutMs, connected, mayProve))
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
    ): KnockOutcome = knockDetailed(host, port, localHost, tvId, keyId, key, connectTimeoutMs, connected, mayProve).outcome

    override suspend fun knockDetailed(
        host: String, port: Int, localHost: String, tvId: String, keyId: String, key: String,
        connectTimeoutMs: Int, connected: () -> Unit, mayProve: () -> Boolean,
    ): KnockResult = coroutineScope {
        if (!KnockWire.keyUsable(key)) return@coroutineScope KnockResult(KnockOutcome.NO_KEY)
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
    ): KnockResult {
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(localHost), 0))
        } catch (_: Exception) {
            // The TV's own address is gone or not yet usable: after standby Wi-Fi comes back late.
            return KnockResult(KnockOutcome.NO_LAN, KnockDetail.TV_NETWORK)
        }
        try {
            socket.connect(InetSocketAddress(InetAddress.getByName(host), port), connectTimeoutMs.coerceAtLeast(1))
        } catch (e: Exception) {
            val detail = KnockErrors.ofConnect(e)
            return KnockResult(KnockErrors.outcomeOf(detail), detail)
        }
        val connectedAt = clock()
        connected()
        var proofSent = false
        return try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val hello = readLine(socket, input, KnockPolicy.HELLO_TIMEOUT_MS)
            val phoneNonce = hello.text?.let(KnockWire::parseHello)
                ?: return KnockResult(KnockOutcome.NO_HELLO, hello.detail(KnockDetail.HELLO_TIMEOUT, KnockDetail.HELLO_CLOSED, KnockDetail.HELLO_BAD))
            val tvNonce = LibraryAuth.randomNonce(random)
            val proof = KnockWire.proof(key, tvId, keyId, phoneNonce, tvNonce, host, port)
            val frame = KnockWire.knock(tvId, keyId, phoneNonce, tvNonce, proof) ?: return KnockResult(KnockOutcome.NO_KEY)
            if (!mayProve()) return KnockResult(KnockOutcome.NOT_STARTED)
            // From the first byte written the phone may have the proof, so nothing may retry it.
            proofSent = true
            socket.getOutputStream().apply {
                write((frame + "\n").toByteArray(StandardCharsets.UTF_8))
                flush()
            }
            val provedAt = clock()
            val answer = readLine(socket, input, KnockPolicy.OK_TIMEOUT_MS)
            val endedAt = clock()
            val quick = KnockPolicy.proofTurnedAway((endedAt - provedAt) / 1_000_000L, (endedAt - connectedAt) / 1_000_000L)
            val closed = if (quick) KnockDetail.PROOF_CLOSED else KnockDetail.PROOF_CLOSED_LATE
            answer.text?.let(KnockWire::reply)?.let { KnockResult(it) }
                ?: KnockResult(KnockOutcome.SILENT, answer.detail(KnockDetail.PROOF_TIMEOUT, closed, KnockDetail.REPLY_BAD))
        } catch (_: Exception) {
            if (proofSent) KnockResult(KnockOutcome.SILENT, KnockDetail.PROOF_RESET) else KnockResult(KnockOutcome.NO_HELLO, KnockDetail.HELLO_CLOSED)
        }
    }

    private enum class LineEnd { LINE, LATE, CLOSED, BAD }

    private class LineRead(val text: String?, val end: LineEnd) {
        fun detail(late: KnockDetail, closed: KnockDetail, bad: KnockDetail): KnockDetail = when (end) {
            LineEnd.LATE -> late
            LineEnd.CLOSED -> closed
            else -> bad
        }
    }

    /** One `\n`-terminated line within [budgetMs] in total; no text when it is late, long, cut off or not UTF-8. */
    private fun readLine(socket: Socket, input: InputStream, budgetMs: Long): LineRead {
        val deadline = clock() + budgetMs * 1_000_000L
        val out = ByteArrayOutputStream()
        while (true) {
            val leftMs = (deadline - clock()) / 1_000_000L
            if (leftMs <= 0) return LineRead(null, LineEnd.LATE)
            socket.soTimeout = leftMs.toInt().coerceAtLeast(1)
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return LineRead(null, LineEnd.LATE)
            }
            when {
                b < 0 -> return LineRead(null, LineEnd.CLOSED)
                b == '\n'.code -> return KnockWire.decodeLine(out.toByteArray())
                    ?.let { LineRead(it, LineEnd.LINE) } ?: LineRead(null, LineEnd.BAD)
                out.size() >= KnockWire.MAX_LINE_BYTES -> return LineRead(null, LineEnd.BAD)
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
 * A phone whose stored address reaches no listener, or that has none, is searched for across
 * the TV's own network ([lanPrefix] gives its prefix length; null turns the search off). A
 * host a search found is knocked only after the stored one. Anything on the LAN can reply
 * from there, so its ask holds rounds off no longer than its window and its decline never
 * for the period. While knocks made again are still to come the screen keeps saying it is
 * waking the phone for [KnockPolicy.PATIENCE_MS] and until one of them has ended; after the gaps a round that reached no listener is followed by a
 * slow quiet tail every [tailGapMs] (null: none), and [unansweredReason] says why the face gave up.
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
    private val lanPrefix: ((localHost: String) -> Int?)? = null,
    private val tailGapMs: Long? = KnockPolicy.TAIL_GAP_MS,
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
    private var patienceTimer: Job? = null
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

    /** When the current series of rounds began: what [KnockPolicy.PATIENCE_MS] and the tail count from. */
    private var seriesBeganAtMs: Long? = null

    /** Rounds of this series in which a phone closed on the proof. */
    private var proofRefusals = 0

    /** Start rounds owed again for the TV's own network this STARTED period. */
    private var noLanRounds = 0
    private var reason = KnockReason.GENERIC

    /** Why the owed start last waited, journaled if the STARTED period ends with it still owed. */
    private var deferredBy: String? = null
    private val skipsJournaled = HashSet<String>()
    private var roundTrigger = "start"
    private var roundKind = RoundKind.START

    /** Each phone the round knocked, in order: what the reason is read from. */
    private val roundMarks = LinkedHashMap<String, PhoneMark>()

    /** Phones with no stored host searched for this STARTED period: once is all they get. */
    private val searchedOnlyThisPeriod = HashSet<String>()

    /** Phones that answered the round out now: a found host that never linked is forgotten. */
    private val answeredKeyIds = HashSet<String>()

    /** A loud start found the TV's own network unusable and is owed again: the screen keeps waking. */
    private var lanWait = false
    private var roundPhones = 0
    private var roundSweep = SweepMark.NONE
    private var roundSearch = SweepMark.NONE
    private val roundOutcomes = ArrayList<KnockOutcome>()
    private val roundDetails = LinkedHashSet<KnockDetail>()
    private var roundBeganAtMs = 0L
    private var roundAttempts = 0
    private var roundStored = false
    private var roundHostChanged = false

    /** A phone declined at an address an authenticated socket proved: only that switches the period's starts off. */
    private var roundProvenDecline = false

    /** The (host, port) pairs that greeted this round's first search, or null before it ran: later phones knock only these. */
    private var roundGreeted: List<Pair<String, Int>>? = null

    /** Rounds of the current series that have ended: [KnockPolicy.patient] waits for a second. */
    private var seriesRoundsDone = 0

    private val _face = MutableStateFlow(DoorbellFace.QUIET)
    val face: StateFlow<DoorbellFace> = _face.asStateFlow()

    private val _reason = MutableStateFlow(KnockReason.GENERIC)

    /** What [face] blames when it is [DoorbellFace.UNANSWERED]. */
    val unansweredReason: StateFlow<KnockReason> = _reason.asStateFlow()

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
            noLanRounds = 0
            searchedOnlyThisPeriod.clear()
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
        patienceTimer?.cancel()
        patienceTimer = null
        newSeriesLocked()
        endRoundLocked()
    }

    /** Whether the control server is listening on the LAN; [rebound] when it has just (re)bound. */
    fun onServer(bound: Boolean, rebound: Boolean) {
        synchronized(lock) {
            serverReady = bound
            if (bound && rebound) {
                startOwed = true
                noLanRounds = 0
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
        val targets = targetsFor(linkedNow, RoundKind.KEY)
        val local = localHost()
        synchronized(lock) {
            if (!keyMayKnockLocked() || linkedNow.isNotEmpty() || targets.isEmpty() || local == null) return
            beginLocked(targets, linkedNow, isStart = false)
        }
        logBegin("key", targets.size)
    }

    /**
     * A phone authenticated a control socket. It is awake and talking to this TV, so whatever
     * the screen said about waking it is over, whether or not its `/library` socket follows.
     */
    fun onControlLinked(keyId: String) = synchronized(lock) {
        times.onHeard(keyId, clock())
        // Its authenticated socket proves its host from here on; a found one may be stale.
        times.forgetFound(keyId)
        if (!began) return@synchronized
        journal("knock_control_link", listOf("round_out" to (round?.isActive == true)))
        newSeriesLocked()
        times.lastAnsweredAtMs = null
        if (!rebindOwed) startOwed = false
        endRoundLocked()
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

    /**
     * The phones a round knocks: every one with a whole stored address, then those with no
     * stored host that one found earlier in this process, or that a search may look for now.
     * A phone never proven on this TV may be a pairing long gone, so it is searched for once
     * per STARTED period, and only by a start or a key.
     */
    private fun targetsFor(linkedNow: Set<String>, kind: RoundKind): List<String> {
        val paired = pairedKeyIds()
        val snapshot = book.snapshot()
        val dialable = KnockPolicy.targets(paired, snapshot, linkedNow)
        if (lanPrefix == null) return dialable
        val now = clock()
        val searchable = KnockPolicy.searchOnlyTargets(paired, snapshot, linkedNow).filter { keyId ->
            times.foundAt(keyId, snapshot[keyId]?.proven ?: 0L) != null ||
                ((kind == RoundKind.START || kind == RoundKind.KEY) &&
                    synchronized(lock) { keyId !in searchedOnlyThisPeriod } &&
                    KnockPolicy.searchDue(times.searchedAt(keyId), now, kind))
        }
        return dialable + searchable
    }

    private fun startIfDue() {
        var kind = RoundKind.START
        if (!synchronized(lock) {
                if (started && startOwed && !serverReady) deferredBy = "not_ready"
                if (againOwed && !rebindOwed) kind = RoundKind.AGAIN
                startMayBeDueLocked()
            }
        ) return
        val linkedNow = linkedKeyIds()
        val everyone = targetsFor(linkedNow, kind)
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
                publishLocked()
                return
            }
            // A rebind stays owed: the ask window's end makes it.
            if (askingLocked()) {
                if (!rebindOwed) startOwed = false
                againOwed = false
                publishLocked()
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
                publishLocked()
                return
            }
            // Still owed: the next server pass, which follows every address change, tries again.
            if (local == null) {
                deferredBy = "no_lan"
                // Nothing is knocking until then.
                if (lanWait) {
                    lanWait = false
                    publishLocked()
                }
                return
            }
            val now = clock()
            val answeredAt = times.lastAnsweredAtMs
            // A phone answering an address the TV has since re-bound away from may never arrive.
            if (!rebindOwed && answeredAt != null && KnockPolicy.stillConnecting(answeredAt, now)) {
                startOwed = false
                againOwed = false
                if (!(began && answered)) showConnectingLocked(answeredAt, now) else publishLocked()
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
            isAgain -> if (againMade > againGapsMs.size) "tail" else "again"
            rebindOwed && startMadeThisPeriod -> "rebind"
            else -> "start"
        }
        roundKind = when {
            !isStart -> RoundKind.KEY
            isAgain -> if (againMade > againGapsMs.size) RoundKind.TAIL else RoundKind.AGAIN
            else -> RoundKind.START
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
        roundSearch = SweepMark.NONE
        roundOutcomes.clear()
        roundDetails.clear()
        roundBeganAtMs = clock()
        roundAttempts = 0
        roundStored = false
        roundHostChanged = false
        roundProvenDecline = false
        roundGreeted = null
        roundMarks.clear()
        answeredKeyIds.clear()
        lanWait = false
        deferredBy = null
        // Any round knocks every phone a start would, so it makes an owed start.
        val makesStart = isStart || startOwed
        if (makesStart) startMadeThisPeriod = true
        startOwed = false
        rebindOwed = false
        linkedSkipOwed = false
        val ofRound = ++generation
        val kind = roundKind
        val wasQuiet = isAgain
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
                val (outcome, sweep, unproven) = ring(keyId, ofRound, kind)
                val next = synchronized(lock) {
                    if (!started || generation != ofRound) return@launch
                    roundSweep = maxOf(roundSweep, sweep)
                    recordLocked(keyId, outcome, ofRound, unproven)
                    KnockPolicy.triesNext(outcome)
                }
                if (!next) break
            }
            synchronized(lock) {
                if (!started || generation != ofRound) return@launch
                pending = 0
                round = null
                seriesRoundsDone++
                // A start that found no LAN address has not been made yet.
                if (makesStart && notReady) {
                    if (noLanRounds < KnockPolicy.NO_LAN_ROUNDS) {
                        noLanRounds++
                        startOwed = true
                        // One made again is owed as one made again: a new start would begin the series over.
                        if (wasQuiet) againOwed = true else lanWait = true
                    } else {
                        skipLocked("no_lan")
                    }
                }
                val best = KnockPolicy.best(roundOutcomes)
                if (best == KnockOutcome.DECLINED && roundProvenDecline) {
                    declinedThisStart = true
                    startOwed = false
                    rebindOwed = false
                }
                val mark = reasonMarkLocked()
                if (mark?.proofClosed == true) proofRefusals++
                if (best != null && KnockPolicy.hints(best)) {
                    reason = mark?.let { KnockPolicy.reason(it.details, it.searchMissed, proofRefusals) } ?: KnockReason.GENERIC
                }
                journalRoundLocked()
                // Armed before the screen is published, so it never blinks the hint while patient.
                if (KnockPolicy.knocksAgain(best)) armAgainLocked(nextAgainWaitLocked(unheard = KnockPolicy.tails(best)))
                publishLocked()
            }
            startIfDue()
        }
    }

    /**
     * The phone whose knocks say why a round failed: the first the round knocked at a stored
     * address, which is the most recently proven; else the first it searched for.
     */
    private fun reasonMarkLocked(): PhoneMark? = roundMarks.values.firstOrNull { it.stored } ?: roundMarks.values.firstOrNull()

    private fun markLocked(keyId: String): PhoneMark = roundMarks.getOrPut(keyId) { PhoneMark() }

    /** [unproven]: the reply came from a host a search found, not one an authenticated socket proved. */
    private fun recordLocked(keyId: String, outcome: KnockOutcome, ofRound: Long, unproven: Boolean) {
        roundOutcomes += outcome
        if (outcome == KnockOutcome.DECLINED && !unproven) roundProvenDecline = true
        if (outcome == KnockOutcome.ANSWERED) answeredKeyIds += keyId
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
                reason = KnockReason.NO_LINK
                // A host a search found that answered and never linked is not to be trusted again.
                answeredKeyIds.forEach(times::forgetFound)
                journal("knock_grace_over", listOf("grace_ms" to KnockPolicy.CONNECTING_GRACE_MS))
                // It heard the knock and no link followed: its dial failed, or it is busy.
                armAgainLocked(nextAgainWaitLocked(unheard = false))
                publishLocked()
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
     * The wait before the next knock made again: the series' gaps, then, only after a round no
     * phone heard ([unheard]), the slow tail. A phone that answered and never linked is not
     * tailed: each knock would have it dial again every two minutes for half an hour.
     */
    private fun nextAgainWaitLocked(unheard: Boolean): Long? =
        KnockPolicy.againWaitMs(againMade, againGapsMs)
            ?: tailGapMs?.takeIf { unheard }?.let { KnockPolicy.tailWaitMs(seriesBeganAtMs, clock(), gapMs = it) }

    /**
     * Knocks again by itself after [waitMs], unless the series is spent. The start it owes then
     * goes through every check a start does: a link, an ask or a decline meanwhile drops it.
     */
    private fun armAgainLocked(waitMs: Long?, counts: Boolean = true) {
        if (waitMs == null || !started || linked || again?.isActive == true) return
        again = scope.launch {
            delay(waitMs)
            synchronized(lock) {
                again = null
                if (!started || linked) {
                    publishLocked()
                    return@launch
                }
                // A start still owed knocks the same phones under its own name, and knocks again after.
                if (startOwed) {
                    publishLocked()
                    return@launch
                }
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
        seriesBeganAtMs = clock()
        seriesRoundsDone = 0
        proofRefusals = 0
        reason = KnockReason.GENERIC
        lanWait = false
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
        lanWait = false
        answeredKeyIds.clear()
        publishLocked()
    }

    /** One phone's part of a round: its outcome, how far a sweep got, and whether the outcome came from an unproven host. */
    private data class Rung(val outcome: KnockOutcome, val sweep: SweepMark, val unproven: Boolean = false)

    /**
     * The phone's outcome, and whether a sweep ran and whether its outcome came from a swept
     * port. Its stored, proven address goes first; a host a search found in this process only
     * when that reaches nothing, and a search only after both.
     */
    private suspend fun ring(keyId: String, ofRound: Long, kind: RoundKind): Rung {
        val entry = book.snapshot()[keyId]
        val host = entry?.host
        val port = entry?.port
        var outcome: KnockOutcome? = null
        var sweepMark = SweepMark.NONE
        if (host != null && port != null) {
            noteLocked(ofRound) {
                roundStored = true
                markLocked(keyId).stored = true
            }
            val wait = KnockPolicy.admissionWaitMs(times.connectedAt(host), clock())
            if (wait > 0) delay(wait)
            var attempt = 0
            var current: KnockOutcome
            while (true) {
                attempt++
                current = attempt(keyId, host, port, ofRound)
                if (!KnockPolicy.retries(current, attempt)) break
                delay(KnockPolicy.RETRY_GAP_MS)
            }
            FlickLog.i("doorbell", "knock end outcome=${current.name.lowercase()} attempts=$attempt")
            if (current == KnockOutcome.UNREACHABLE && repaired(keyId, host, ofRound)) {
                current = attempt(keyId, host, port, ofRound)
                FlickLog.i("doorbell", "knock repaired outcome=${current.name.lowercase()}")
            }
            if (current == KnockOutcome.UNREACHABLE) {
                sweepMark = SweepMark.MISSED
                noteLocked(ofRound) { roundSweep = maxOf(roundSweep, SweepMark.MISSED) }
                sweep(keyId, host, port, ofRound)?.let { swept ->
                    FlickLog.i("doorbell", "knock sweep outcome=${swept.name.lowercase()}")
                    current = swept
                    val fromListener = swept == KnockOutcome.SILENT || KnockPolicy.sweepFound(swept)
                    if (fromListener) sweepMark = SweepMark.FOUND
                }
            }
            outcome = current
        }
        if (!KnockPolicy.searchesAfter(outcome)) return Rung(outcome!!, sweepMark)
        knockFound(keyId, entry, ofRound)?.let { return Rung(it, sweepMark, unproven = true) }
        search(keyId, host, port, ofRound, kind)?.let { return Rung(it.first, sweepMark, unproven = it.second) }
        return Rung(outcome ?: KnockOutcome.UNREACHABLE, sweepMark)
    }

    /**
     * One knock at the host a search found for [keyId], if one is remembered and differs from
     * the stored address. Its answer counts only if it is [KnockPolicy.unprovenCounts], and the
     * host is kept only while [KnockPolicy.unprovenFinds]; any other ending forgets it. Null when
     * there was none or it did not answer.
     */
    private suspend fun knockFound(keyId: String, entry: KnockAddress?, ofRound: Long): KnockOutcome? {
        val found = times.foundAt(keyId, entry?.proven ?: 0L) ?: return null
        val host = found.host
        val port = found.port
        if (host == null || port == null || (host == entry?.host && port == entry.port)) {
            times.forgetFound(keyId)
            return null
        }
        val wait = KnockPolicy.admissionWaitMs(times.connectedAt(host), clock())
        if (wait > 0) delay(wait)
        val outcome = attempt(keyId, host, port, ofRound, forReason = false)
        FlickLog.i("doorbell", "knock found outcome=${outcome.name.lowercase()}")
        if (KnockPolicy.unprovenCounts(outcome)) {
            noteLocked(ofRound) { roundHostChanged = true }
            if (!KnockPolicy.unprovenFinds(outcome)) times.forgetFound(keyId)
            return outcome
        }
        times.forgetFound(keyId)
        // The TV's own network failing says nothing about the host; anything else is no answer.
        return outcome.takeIf { it == KnockOutcome.NO_LAN || it == KnockOutcome.NO_KEY || it == KnockOutcome.NOT_STARTED }
    }

    /** Runs [change] under the lock while round [ofRound] is still the one out. */
    private inline fun noteLocked(ofRound: Long, change: () -> Unit) = synchronized(lock) {
        if (generation == ofRound) change()
    }

    /** Whether [repair] cleared something on the way to [host]: asked once per host and series. */
    private suspend fun repaired(keyId: String, host: String, ofRound: Long): Boolean {
        val fix = repair ?: return false
        val heard = times.heardAt(keyId)
        val now = clock()
        // Too soon after the phone was last heard is not spent: a later round of the series may still ask.
        if (!KnockPolicy.mayRepair(heard, now)) {
            journal("knock_repair", listOf("skip" to "too_soon", "heard_s" to (now - (heard ?: now)) / 1_000))
            return false
        }
        if (!synchronized(lock) { started && generation == ofRound && repairedHosts.add(host) }) return false
        return fix(host)
    }

    /**
     * The other listener ports on [host], one connect each within [KnockPolicy.SWEEP_BUDGET_MS]
     * in total, until one says hello and then answers or goes silent. Null when none did. A port
     * whose knock the phone accepted becomes the stored one.
     */
    private suspend fun sweep(keyId: String, host: String, stored: Int, ofRound: Long): KnockOutcome? {
        val deadline = clock() + KnockPolicy.SWEEP_BUDGET_MS
        for (port in KnockPolicy.sweepPorts(stored)) {
            val left = deadline - clock()
            if (left <= 0) break
            val outcome = attempt(keyId, host, port, ofRound, left.coerceAtMost(KnockPolicy.CONNECT_TIMEOUT_MS.toLong()).toInt())
            if (KnockPolicy.sweepGoesOn(outcome)) continue
            if (KnockPolicy.sweepFound(outcome)) withContext(work) { book.recordPort(keyId, port) { keyFor(keyId) != null } }
            return outcome
        }
        return null
    }

    /** One knock at [host]:[port] for [keyId]; [forReason] false keeps its detail out of the reason. */
    private suspend fun attempt(
        keyId: String, host: String, port: Int, ofRound: Long, connectTimeoutMs: Int = KnockPolicy.CONNECT_TIMEOUT_MS,
        forReason: Boolean = true,
    ): KnockOutcome {
        if (!synchronized(lock) { started }) return KnockOutcome.NOT_STARTED
        // The key first: a phone forgotten mid-round is gone, not unreachable.
        val key = withContext(work) { keyFor(keyId) } ?: return KnockOutcome.NO_KEY
        val local = localHost() ?: return KnockOutcome.NO_LAN
        val result = transport.knockDetailed(
            host, port, local, tvId(), keyId, key, connectTimeoutMs,
            connected = { times.onConnected(host, clock()) },
        ) { synchronized(lock) { started } }
        noteLocked(ofRound) {
            roundAttempts++
            if (result.detail != KnockDetail.NONE) roundDetails += result.detail
            if (forReason) {
                val mark = markLocked(keyId)
                if (result.detail != KnockDetail.NONE) mark.details += result.detail
                if (result.detail == KnockDetail.PROOF_CLOSED) mark.proofClosed = true
            }
        }
        return result.outcome
    }

    /**
     * Looks for [keyId]'s listener across the TV's own network: a knock at each host,
     * [KnockPolicy.SEARCH_CONCURRENCY] at a time, within [KnockPolicy.SEARCH_BUDGET_MS], until
     * one replies ([KnockPolicy.unprovenCounts]). The proof is the identity check: any other
     * listener cannot verify it. Hosts a knock connected to under [KnockPolicy.ADMISSION_GAP_MS]
     * ago are skipped: a phone there would refuse it. The stored address goes last when no knock
     * connected to it, so a phone that wakes during the search is still reached there. A later
     * phone of the same round knocks only the pairs that greeted the round's first search.
     *
     * The reply, and whether it came from a host other than the stored one; null when no search
     * ran or nothing replied. A found host is kept in memory only, until an authenticated socket
     * proves one, and the search counts as made only once it has run to its end.
     */
    private suspend fun search(
        keyId: String, storedHost: String?, storedPort: Int?, ofRound: Long, kind: RoundKind,
    ): Pair<KnockOutcome, Boolean>? {
        val prefixOf = lanPrefix ?: return null
        if (!KnockPolicy.searchDue(times.searchedAt(keyId), clock(), kind)) return null
        val searchOnly = storedHost == null
        if (searchOnly && (kind == RoundKind.AGAIN || kind == RoundKind.TAIL)) return null
        val greeted = synchronized(lock) {
            if (!(started && generation == ofRound && !(searchOnly && keyId in searchedOnlyThisPeriod))) return null
            roundGreeted
        }
        val key = withContext(work) { keyFor(keyId) } ?: return KnockOutcome.NO_KEY to false
        val local = localHost() ?: return KnockOutcome.NO_LAN to false
        val admitting = times.admittingHosts(clock())
        val hosts = if (greeted != null) {
            emptyList()
        } else {
            KnockPolicy.searchHosts(local, withContext(work) { prefixOf(local) }, storedHost, admitting + setOfNotNull(storedHost))
        }
        val stored = storedHost?.takeIf { it !in admitting }?.let { h -> storedPort?.let { h to it } }
        val pairs = greeted?.filter { it.first != storedHost }
            ?: (KnockPolicy.searchPairs(hosts) + listOfNotNull(stored.takeIf { hosts.isNotEmpty() }))
        if (pairs.isEmpty()) return null
        val queue = java.util.concurrent.ConcurrentLinkedQueue(pairs)
        val open = java.util.concurrent.atomic.AtomicInteger()
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val hit = java.util.concurrent.atomic.AtomicReference<Pair<KnockAddress, KnockOutcome>?>()
        val hellos = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Int>>()
        val tv = tvId()
        val beganAt = clock()
        // A greeted pair was connected to moments ago: one at a time, each after the phone's gate.
        val workers = if (greeted != null) 1 else minOf(KnockPolicy.SEARCH_CONCURRENCY, pairs.size)
        withTimeoutOrNull(KnockPolicy.SEARCH_BUDGET_MS) {
            coroutineScope {
                val scope = this
                repeat(workers) {
                    launch {
                        while (hit.get() == null) {
                            val (host, port) = queue.poll() ?: break
                            if (greeted != null) {
                                val wait = KnockPolicy.admissionWaitMs(times.connectedAt(host), clock())
                                if (wait > 0) delay(wait)
                            }
                            tried.incrementAndGet()
                            val result = transport.knockDetailed(
                                host, port, local, tv, keyId, key, KnockPolicy.SEARCH_CONNECT_TIMEOUT_MS,
                                connected = {
                                    open.incrementAndGet()
                                    times.onConnected(host, clock())
                                },
                            ) { hit.get() == null && synchronized(lock) { started } }
                            if (KnockPolicy.greeted(result.outcome)) hellos += host to port
                            if (KnockPolicy.unprovenCounts(result.outcome) &&
                                hit.compareAndSet(null, KnockAddress(host, port) to result.outcome)
                            ) {
                                scope.coroutineContext.cancelChildren()
                            }
                        }
                    }
                }
            }
        }
        val found = hit.get()
        val hostChanged = found != null && found.first.host != storedHost
        synchronized(lock) {
            if (!started || generation != ofRound) return null
            roundSearch = maxOf(roundSearch, if (found != null) SweepMark.FOUND else SweepMark.MISSED)
            if (hostChanged) roundHostChanged = true
            if (found == null) markLocked(keyId).searchMissed = true
            if (greeted == null) {
                roundGreeted = hellos.distinct()
                if (searchOnly) searchedOnlyThisPeriod += keyId
            }
        }
        if (greeted == null) times.onSearched(keyId, clock())
        journal(
            "knock_search",
            listOf(
                "hosts" to (if (greeted != null) pairs.size else hosts.size), "tried" to tried.get(), "open" to open.get(),
                "found" to (found != null), "host_changed" to hostChanged, "kind" to kind.name.lowercase(),
                "greeted_only" to (greeted != null), "ms" to clock() - beganAt,
            ),
        )
        if (found == null) return null
        if (hostChanged && KnockPolicy.unprovenFinds(found.second)) {
            times.onFound(keyId, found.first, book.snapshot()[keyId]?.proven ?: 0L)
        }
        return found.second to hostChanged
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
                "ms" to clock() - roundBeganAtMs, "attempts" to roundAttempts, "stored" to roundStored,
                "host_changed" to roundHostChanged, "search" to roundSearch.name.lowercase(),
                "detail" to (roundDetails.joinToString("+") { it.wire }.ifEmpty { KnockDetail.NONE.wire }),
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

    /** Ordered: a round reports the furthest any of its phones' sweeps (or searches) got. */
    private enum class SweepMark { NONE, MISSED, FOUND }

    /** One phone's part of a round: what its knocks at a stored address said, and whether a search for it missed. */
    private class PhoneMark {
        val details = LinkedHashSet<KnockDetail>()
        var stored = false
        var searchMissed = false
        var proofClosed = false
    }

    /** Knocks made again are still to come, or one is out now. */
    private fun followUpsLocked(): Boolean = again?.isActive == true || againOwed || (quiet && pending > 0)

    private fun publishLocked() {
        val out = if (quiet) 0 else if (lanWait) maxOf(pending, 1) else pending
        val now = clock()
        val patient = KnockPolicy.patient(followUpsLocked(), seriesBeganAtMs, now, seriesRoundsDone)
        val left = KnockPolicy.PATIENCE_MS - (now - (seriesBeganAtMs ?: now))
        // Past PATIENCE_MS only a round's end can change it, and that publishes.
        if (patient && left > 0 && patienceTimer?.isActive != true) {
            patienceTimer = scope.launch {
                delay(left)
                synchronized(lock) {
                    patienceTimer = null
                    publishLocked()
                }
            }
        }
        val next = KnockPolicy.face(out, answered, graceOver, linked, began, hinted, asked, askOver, declined, patient)
        if (next == DoorbellFace.UNANSWERED && _face.value != DoorbellFace.UNANSWERED) {
            journal("knock_face", listOf("face" to "unanswered", "reason" to reason.wire))
        }
        _reason.value = reason
        _face.value = next
    }
}
