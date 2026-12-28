package com.flick.sender.logs

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.flick.sender.R
import com.flick.sender.library.LibraryLink
import com.flick.sender.net.ControlClient
import com.flick.sender.net.PairingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.ZoneId

/** What [TvLogs] needs of the coordinator. */
internal interface TvLogsPhone {
    /** The endpoint control v2 last verified, and only while it is authenticated. */
    fun verifiedEndpoint(): ControlClient.AuthenticatedEndpoint?

    /** The pairing key for exactly that endpoint's tvId and keyId, or null. */
    fun pairingKey(endpoint: ControlClient.AuthenticatedEndpoint): String?

    /** A cast is starting or playing, or a TV update, TV setup or this phone's own update holds the TV: the refresh waits. */
    fun tvBusy(): Boolean

    /** Every paired TV, in the store's order. */
    fun pairings(): List<PairingStore.Pairing>

    /** The coordinator's own snapshot keys (contract §4, phone): control, casting and the settings. */
    fun snapshot(): List<Pair<String, Any?>>
}

/** One paired TV on the Diagnostics sheet. [name] is the person's own name for it, for this screen only. */
data class TvLogsRow(val tvId: String, val name: String, val status: TvLogsStatus)

sealed interface TvLogsStatus {
    data object Connected : TvLogsStatus
    data class Copied(val copiedAtMs: Long) : TvLogsStatus
    data object NoCopy : TvLogsStatus

    /** This TV's Flick has no `/logs`. */
    data object TooOld : TvLogsStatus
}

/** [tvs] pairs each paired TV's id with what the phone holds of its logs, in pairing-store order. */
internal class CollectedTvLogs(
    val tvs: List<Pair<String, LogBundle.Tv>>,
    val names: Map<String, Int>,
    val app: List<Pair<String, Any?>>,
    /** Names of TVs seen in the last 30 days that no paired TV carries now. */
    val formerNames: Set<String> = emptySet(),
)

data class TvLogsState(val tvs: List<TvLogsRow> = emptyList(), val collecting: Boolean = false)

/**
 * The phone's side of sharing logs (contract §5–7, §9): the TVs' copies and their refresh,
 * the live fetch on share, and the shared file. Main-confined.
 */
internal class TvLogs(
    private val context: Context,
    private val scope: CoroutineScope,
    private val phone: TvLogsPhone,
    private val log: (String) -> Unit,
    private val dialer: TvLogsDialer = TvLogsLink { log(it) },
) {
    private val copies = TvLogCopies(File(context.noBackupFilesDir, TvLogCopies.DIR))
    private val seenNames = TvNameMemory(File(context.noBackupFilesDir, TvNameMemory.FILE))
    private val dial = Mutex()
    private var afterCast: Job? = null

    // Contract §5.1: after a 404 the phone leaves that TV's /logs alone until its next authentication.
    private val tooOld = HashSet<String>()

    private val _state = MutableStateFlow(TvLogsState())
    val state: StateFlow<TvLogsState> = _state.asStateFlow()

    private val _shares = MutableSharedFlow<Intent>()

    /** The share sheet to open, once a bundle is written. Lost when nothing is collecting. */
    val shares: SharedFlow<Intent> = _shares.asSharedFlow()

    private val refresh = TvLogRefresh(
        scope = scope,
        clock = System::currentTimeMillis,
        host = object : TvLogRefresh.Host {
            override fun tvBusy() = phone.tvBusy()
            override suspend fun copiedAtMs(tvId: String) = withContext(Dispatchers.IO) { copies.record(tvId)?.copiedAtMs }
            override suspend fun fetch(tvId: String) {
                val endpoint = phone.verifiedEndpoint()?.takeIf { it.tvId == tvId } ?: return
                fetchFrom(endpoint)
            }
        },
    )

    /** Every change of control v2's connection; [authenticated] is a CONNECTED with a verified endpoint. */
    fun onControl(authenticated: Boolean) {
        val endpoint = if (authenticated) phone.verifiedEndpoint() else null
        endpoint?.let { tooOld.remove(it.tvId) }
        refresh.onControl(endpoint?.tvId)
        reload()
    }

    fun sheetOpened() = reload()

    fun onCastStarting() {
        afterCast?.cancel()
        afterCast = null
        refresh.onCastStarting()
        castStartListener?.invoke()
    }

    /** Told of every cast start, after the refreshes here have given way. */
    var castStartListener: (() -> Unit)? = null

    /** "Share logs". Ignored while one is being collected. */
    fun share() {
        if (_state.value.collecting) return
        _state.value = _state.value.copy(collecting = true)
        scope.launch {
            try {
                val collected = collect(live = true)
                val intent = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val text = LogBundle.build(
                        now, ZoneId.systemDefault(), PhoneLogs.bundlePhone(), PhoneLogs.report(context, collected.app),
                        collected.tvs.map { it.second }, collected.names, collected.formerNames,
                    )
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    val file = write(bytes, LogBundle.fileName(now, ZoneId.systemDefault()))
                    log("share tvs=${collected.tvs.size} bytes=${bytes.size}")
                    sendIntent(file)
                }
                _shares.emit(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("share failed ${e.javaClass.simpleName}")
            } finally {
                _state.value = _state.value.copy(collecting = false)
                reload()
            }
        }
    }

    /**
     * Every paired TV's logs in pairing-store order, the masking names and the coordinator's
     * snapshot keys. With [live], the authenticated TV is fetched first (8 s budget).
     */
    suspend fun collect(live: Boolean): CollectedTvLogs {
        val endpoint = phone.verifiedEndpoint()
        val fetched = endpoint?.takeIf { live }?.let { target ->
            val outcome = withTimeoutOrNull(SHARE_FETCH_MS) { fetchFrom(target) }
            if (outcome == null) log("fetch outcome=broken:budget ms=$SHARE_FETCH_MS")
            (outcome as? LogsOutcome.Fetched)?.let { target.tvId to LogBundle.Tv.Live(it.logs) }
        }
        val pairings = phone.pairings()
        val names = LinkedHashMap<String, Int>()
        pairings.forEachIndexed { index, pairing -> names[pairing.name] = index + 1 }
        endpoint?.let { e -> pairings.indexOfFirst { it.tvId == e.tvId }.takeIf { it >= 0 }?.let { names[e.tv] = it + 1 } }
        val app = phone.snapshot()
        val unsupported = tooOld.toSet()
        val former = withContext(Dispatchers.IO) { seenNames.remember(names.keys) - names.keys }
        val tvs = withContext(Dispatchers.IO) {
            copies.prune(pairings.mapTo(HashSet()) { it.tvId })
            pairings.map { pairing ->
                if (fetched != null && fetched.first == pairing.tvId) return@map pairing.tvId to fetched.second
                val copy = copies.read(pairing.tvId)
                pairing.tvId to when {
                    pairing.tvId in unsupported -> LogBundle.Tv.TooOld(copy)
                    copy != null -> LogBundle.Tv.Copy(copy)
                    else -> LogBundle.Tv.NoCopy
                }
            }
        }
        return CollectedTvLogs(tvs, names, app, former)
    }

    /**
     * Log-upload contract §6.1: 60 s after a cast ends, a copy older than 2 minutes is
     * refreshed, so a film's lines reach the phone soon after it.
     */
    fun onCastEnded() {
        afterCast?.cancel()
        afterCast = scope.launch {
            delay(AFTER_CAST_MS)
            if (phone.tvBusy()) return@launch
            val endpoint = phone.verifiedEndpoint() ?: return@launch
            val copiedAt = withContext(Dispatchers.IO) { copies.record(endpoint.tvId)?.copiedAtMs }
            if (copiedAt != null && System.currentTimeMillis() - copiedAt <= AFTER_CAST_STALE_MS) return@launch
            fetchFrom(endpoint)
        }
    }

    private suspend fun fetchFrom(endpoint: ControlClient.AuthenticatedEndpoint): LogsOutcome {
        if (endpoint.tvId in tooOld) return LogsOutcome.Unsupported
        val key = phone.pairingKey(endpoint) ?: run {
            log("fetch outcome=skipped:no_key ms=0")
            return LogsOutcome.Broken(NO_KEY)
        }
        val target = LibraryLink.Target(endpoint.tvId, endpoint.keyId, key, endpoint.peerIp, endpoint.host, endpoint.port)
        return dial.withLock {
            val startedAt = SystemClock.elapsedRealtime()
            val outcome = withContext(Dispatchers.IO) { dialer.fetch(target) }
            val name = when (outcome) {
                is LogsOutcome.Fetched -> "live"
                LogsOutcome.Unsupported -> "unsupported"
                LogsOutcome.Denied -> "denied"
                is LogsOutcome.Broken -> "broken:${outcome.reason}"
            }
            log("fetch outcome=$name ms=${SystemClock.elapsedRealtime() - startedAt}")
            when (outcome) {
                is LogsOutcome.Fetched -> withContext(Dispatchers.IO) {
                    copies.save(endpoint.tvId, outcome.logs, System.currentTimeMillis())
                }
                LogsOutcome.Unsupported -> tooOld += endpoint.tvId
                else -> Unit
            }
            reload()
            outcome
        }
    }

    private fun reload() {
        val pairings = phone.pairings()
        val endpoint = phone.verifiedEndpoint()
        val connected = endpoint?.tvId
        val unsupported = tooOld.toSet()
        scope.launch {
            val records = withContext(Dispatchers.IO) {
                // Every name the sheet sees is kept a while, so it stays masked after a rename or a forget.
                seenNames.remember(pairings.map { it.name } + listOfNotNull(endpoint?.tv))
                pairings.associate { it.tvId to copies.record(it.tvId) }
            }
            val rows = pairings.map { pairing ->
                val status = when {
                    pairing.tvId in unsupported -> TvLogsStatus.TooOld
                    pairing.tvId == connected -> TvLogsStatus.Connected
                    else -> records[pairing.tvId]?.let { TvLogsStatus.Copied(it.copiedAtMs) } ?: TvLogsStatus.NoCopy
                }
                TvLogsRow(pairing.tvId, pairing.name, status)
            }
            _state.value = _state.value.copy(tvs = rows)
        }
    }

    /** Writes the bundle under the cache's share folder, the only folder the provider serves, and drops older ones. */
    private fun write(bytes: ByteArray, name: String): File {
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.name != name) it.delete() }
        val file = File(dir, name)
        file.writeBytes(bytes)
        return file
    }

    private fun sendIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, context.getString(R.string.diagnostics_share_chooser))
    }

    companion object {
        /** Contract §6: the live fetch on share. */
        const val SHARE_FETCH_MS = 8_000L
        const val AFTER_CAST_MS = 60_000L
        const val AFTER_CAST_STALE_MS = 2 * 60_000L
        const val SHARE_DIR = "shared-logs"
        const val AUTHORITY_SUFFIX = ".logs"
        private const val NO_KEY = "no_key"
    }
}
