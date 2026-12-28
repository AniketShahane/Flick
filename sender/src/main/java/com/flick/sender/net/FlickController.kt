package com.flick.sender.net

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.flick.sender.BuildConfig
import com.flick.sender.CastServerService
import com.flick.sender.CastTransportCommands
import com.flick.sender.CastTransportSnapshot
import com.flick.sender.CastTransportState
import com.flick.sender.ChangeLatch
import com.flick.sender.MediaMeta
import com.flick.sender.R
import com.flick.sender.OnlineSubtitleRoutes
import com.flick.sender.ServerStateHolder
import com.flick.sender.ServerStatus
import com.flick.sender.ServerUiState
import com.flick.sender.SourceFault
import com.flick.sender.SourceServerTerminalKind
import com.flick.sender.preferredTerminalCode
import com.flick.sender.SubtitleServingState
import com.flick.sender.TransferTelemetry
import com.flick.sender.library.KnockReply
import com.flick.sender.library.LateResumeHint
import com.flick.sender.library.LibraryPhone
import com.flick.sender.library.OpenResumePolicy
import com.flick.sender.library.SilentResumeKind
import com.flick.sender.library.TvConnectMode
import com.flick.sender.library.TvLibrary
import com.flick.sender.library.TvReadyService
import com.flick.sender.library.TvWakeStatus
import com.flick.sender.library.TvWakeStatusPolicy
import com.flick.sender.WifiAssociationMonitor
import com.flick.sender.currentProcessImportance
import com.flick.sender.currentVideoAccess
import com.flick.sender.foregroundStartAllowed
import com.flick.sender.mediaServerListening
import com.flick.sender.media.AudioDelayMemoryStore
import com.flick.sender.media.AudioDelayRecorder
import com.flick.sender.media.AudioDelayWrite
import com.flick.sender.media.AudioTrackMemoryPolicy
import com.flick.sender.media.AudioTrackMemoryStore
import com.flick.sender.media.rememberedAudioTrack
import com.flick.sender.media.LibraryFolder
import com.flick.sender.media.LibraryFolderChoice
import com.flick.sender.media.LibraryFolderId
import com.flick.sender.media.LibraryFolderStore
import com.flick.sender.media.LibraryFolders
import com.flick.sender.media.LibraryReloadPolicy
import com.flick.sender.media.LibraryScope
import com.flick.sender.media.LibrarySort
import com.flick.sender.media.LibrarySortController
import com.flick.sender.media.LibrarySortStore
import com.flick.sender.media.MediaAccess
import com.flick.sender.media.MediaLibrary
import com.flick.sender.media.MediaLibraryLoadGate
import com.flick.sender.media.PlaybackMediaFingerprint
import com.flick.sender.media.PlaybackProgressMutation
import com.flick.sender.media.PlaybackProgressRecorder
import com.flick.sender.media.PlaybackProgressState
import com.flick.sender.media.PlaybackProgressStore
import com.flick.sender.media.PlaybackProgressWrite
import com.flick.sender.media.PublishedRead
import com.flick.sender.media.PlaybackResumePolicy
import com.flick.sender.media.SubtitleFiles
import com.flick.sender.media.SubtitleMemoryStore
import com.flick.sender.media.collectSettledAudioDelay
import com.flick.sender.media.rememberedAudioDelayMs
import com.flick.sender.media.rememberedSubtitle
import com.flick.sender.media.resumePositionMs
import com.flick.sender.media.FilmPosterPreferenceController
import com.flick.sender.media.FilmPosterPreferenceStore
import com.flick.sender.media.VideoNamePreferenceController
import com.flick.sender.media.VideoNamePreferenceStore
import com.flick.sender.media.VideoNames
import com.flick.sender.media.labelResource
import com.flick.sender.model.CastErrorKind
import com.flick.sender.model.CastFailure
import com.flick.sender.model.ConnectionStatus
import com.flick.sender.model.DiscoveredTv
import com.flick.sender.model.MediaItem
import com.flick.sender.model.PlaybackPhase
import com.flick.sender.ui.prefetchFilmArt
import com.flick.sender.model.TerminalOrigin
import com.flick.sender.model.TvAvailability
import com.flick.sender.model.VideoRotation
import com.flick.sender.support.SupportCatalog
import com.flick.sender.support.SupportPromptStore
import com.flick.sender.update.AssetCarriedTvBuild
import com.flick.sender.selfupdate.SelfUpdateController
import com.flick.sender.selfupdate.SelfUpdatePhase
import com.flick.sender.selfupdate.SelfUpdatePhone
import com.flick.sender.selfupdate.SelfUpdates
import com.flick.sender.logs.TvLogs
import com.flick.sender.logs.TvLogsPhone
import com.flick.sender.logs.upload.LogUploadController
import com.flick.sender.logs.upload.LogUploadPhone
import com.flick.sender.logs.upload.LogUploads
import com.flick.sender.update.TvUpdateController
import com.flick.sender.update.TvUpdateLink
import com.flick.sender.update.TvUpdatePhone
import com.flick.sender.update.TvUpdateState
import com.flick.sender.tvsetup.NsdAdbDiscovery
import com.flick.sender.tvsetup.PlatformTvSetupBackend
import com.flick.sender.tvsetup.DiscoveredAdbService
import com.flick.sender.tvsetup.KnownTv
import com.flick.sender.tvsetup.TvSetupController
import com.flick.sender.tvsetup.TvSetupInputError
import com.flick.sender.tvsetup.TvSetupPhone
import com.flick.sender.tvsetup.TvSetupState
import com.flick.sender.util.FlickLog
import com.flick.sender.util.IncidentJournal
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

sealed interface Route { data object Connect : Route; data object Library : Route; data object Settings : Route; data class Detail(val item: MediaItem) : Route; data object Connecting : Route; data object NowPlaying : Route; data class Failure(val kind: CastErrorKind, val failure: CastFailure) : Route }
data class PairedTv(val name: String, val host: String, val port: Int, val tvId: String)
enum class PairErrorKind {
    CODE_MISMATCH, UNREACHABLE, INVALID_QR, UPDATE_REQUIRED, INVALID_ENTRY, PAIRING_REQUIRED, LOCAL_STORAGE,
    TIMED_OUT, REJECTED, CODE_EXPIRED, TV_SURFACE, LOCKED, TV_STORAGE, REPAIR_NEEDED, ENDPOINT_CHANGED,
    REFUSED, NO_ROUTE, NO_ANSWER, NO_NETWORK, ADDRESS_UNSUPPORTED,
}

/**
 * What a finished dial leaves the pairing form able to say.
 *
 * The four dial faults are separated here rather than in [ControlTransportFailure],
 * which decides absorb-vs-rethrow for a live socket and must not carry a UI taxonomy.
 * [sameSubnet] reaches exactly one arm: silence from a TV on this phone's own /24 rules
 * the Wi-Fi out, and that is the one thing the shipped copy got backwards.
 *
 * [offNetwork] is the evidence for the opposite claim, and it is required for the same
 * reason: "this phone isn't on a Wi-Fi network" is a statement about the phone, so it may
 * be made only where the phone was actually asked.
 */
internal fun pairErrorFor(
    result: ControlClient.Result,
    sameSubnet: Boolean,
    offNetwork: Boolean,
): PairErrorKind = when (result) {
    is ControlClient.Result.Unreachable -> pairErrorForFault(result.fault, sameSubnet, offNetwork)
    // A code that left the phone means the receiver was reached and a person did not
    // answer — a different fact from a dial that never landed, and the only one of the
    // two the shipped TIMED_OUT copy is about.
    is ControlClient.Result.TimedOut ->
        if (result.pairCodeSent) PairErrorKind.TIMED_OUT else pairErrorForFault(result.fault, sameSubnet, offNetwork)
    is ControlClient.Result.RejectedByTv -> PairErrorKind.REJECTED
    // Past the upgrade every typed field is demonstrably correct, so asking the user to
    // retype three of them is the textbook wrong instruction.
    is ControlClient.Result.ProtocolError -> PairErrorKind.UPDATE_REQUIRED
    ControlClient.Result.UpdateRequired -> PairErrorKind.UPDATE_REQUIRED
    else -> PairErrorKind.INVALID_ENTRY
}

/**
 * One fault, two vocabularies: the pairing form's, and the cast error face's.
 *
 * [DialFault.NO_NETWORK] is the arm [offNetwork] exists for. It is mapped from a bare
 * `SocketException`, which also covers a VPN refusing LAN traffic, a torn-down socket and
 * an exhausted descriptor table — states a phone reaches while sitting on the Wi-Fi its
 * TV is on. Telling that user to join the network they are already on is the instruction
 * this whole taxonomy was built to stop giving.
 */
internal fun pairErrorForFault(
    fault: DialFault,
    sameSubnet: Boolean,
    offNetwork: Boolean,
): PairErrorKind = when (fault) {
    DialFault.REFUSED -> PairErrorKind.REFUSED
    DialFault.NO_ROUTE -> PairErrorKind.NO_ROUTE
    DialFault.NO_NETWORK -> if (offNetwork) PairErrorKind.NO_NETWORK else PairErrorKind.UNREACHABLE
    // Silence is the one outcome the phone cannot resolve on its own. A shared /24 is the
    // only thing that lets it rule the Wi-Fi out rather than send the user to rejoin it.
    DialFault.NO_ANSWER -> if (sameSubnet) PairErrorKind.NO_ANSWER else PairErrorKind.UNREACHABLE
    DialFault.REJECTED -> PairErrorKind.REJECTED
}

/**
 * The same fault as a local terminal code. None of these is on the wire —
 * `ControlFrameSchema.failureCodes` is an inbound allow-list — so they cost nothing
 * there and `castErrorFace` is their only consumer.
 */
internal fun controlFaultCode(fault: DialFault, offNetwork: Boolean): String = when (fault) {
    DialFault.REFUSED -> "control_refused"
    DialFault.NO_ROUTE -> "control_no_route"
    DialFault.NO_ANSWER -> "control_no_answer"
    // Same evidence rule as the pairing vocabulary above: the no-Wi-Fi face may not be
    // drawn for a `SocketException` raised on a phone that holds a link and an address.
    DialFault.NO_NETWORK -> if (offNetwork) "control_no_network" else "control_unreachable"
    // The upgrade completed and the receiver then closed. That proves the TV is awake and
    // its Flick is running, which is the one thing the residual "unreachable" face — "check
    // the TV is awake" — states the opposite of.
    DialFault.REJECTED -> "control_rejected"
}

/**
 * Whether a finished dial may state where this phone and the TV sit relative to each other.
 *
 * [DialFault.NO_ROUTE] is the one fault whose face names the router, and naming it takes
 * two facts: the kernel's EHOSTUNREACH, and a TV that is demonstrably there to be kept
 * apart from. The platform's NSD stack answers a resolve out of its own cache, so a TV
 * switched off minutes ago is still advertised and the router would wear a fault that was
 * never its. [freshlyAdvertised] is a record re-resolved in this same pass; without it the
 * face falls back to the copy that convicts nobody.
 *
 * Every other fault is unchanged. [DialFault.REFUSED] carries an RST, which is proof the
 * path forwards, and its face never names the router at all.
 */
internal fun dialPlacesTv(fault: DialFault, freshlyAdvertised: Boolean): Boolean =
    fault != DialFault.NO_ROUTE || freshlyAdvertised

/**
 * Whether a route is one a re-handshake nobody asked for may run under.
 *
 * [Route.Connect] and [Route.Connecting] are in flight or being read: that screen is the
 * app's only reader of the control connection status, so a background dial arrives on it
 * as a pairing that is — the manual sheet raises its progress state and refuses submit,
 * the connected row drops its tick, and the reconnect fires the confirm haptic with no
 * press behind it.
 *
 * [Route.Failure] is the face the block window lives behind, and the reason is not
 * cosmetic. A refresh reaches the pairing gate like every other caller and stands that
 * window down, while its own dial is silent by design and re-arms nothing — so a rename
 * advertised mid-block would end a twenty-minute wait milliseconds after it armed. mDNS
 * keeps crossing while the block runs, which is exactly when such a record arrives.
 */
internal fun routeIdleForNameRefresh(route: Route): Boolean =
    route != Route.Connect && route != Route.Connecting && route !is Route.Failure

/**
 * Whether a route change stands the block-wait window down.
 *
 * The window lives behind the face its own loss raised and spends every dial from there,
 * so a viewer who leaves that face has answered. [waiting] is what keeps this to the
 * window: a sweep is in flight for seconds at a time — longer where candidates run their
 * dial bound out — and both of its endings publish a route of their own, the error face
 * again or the film starting on the TV. Either would land over the screen the viewer just
 * asked for, and the first of them re-arms the very gate the next tick reads as idle.
 */
internal fun blockWaitStandsDown(from: Route, to: Route, waiting: Boolean): Boolean =
    waiting && from is Route.Failure && to !is Route.Failure

/**
 * Whether a flick is still on its way to a cast. A film is queued only while the run carrying
 * it is alive: a run that ends without clearing it has dropped it, and the page that showed
 * it as sending must give the pad back.
 */
internal object CastQueuePolicy {
    fun queued(pending: Boolean, probeRunning: Boolean, runActive: Boolean): Boolean =
        probeRunning || (pending && runActive)
}

/** A secret-free, monotonic result signal for a manual pairing form. */
internal data class ManualPairAttemptEvent(
    val startedGeneration: Long = 0L,
    val terminalGeneration: Long? = null,
)

/**
 * Keeps a manual form from mistaking a cancelled older attempt for its own result.
 *
 * The published [ManualPairAttemptEvent] changes even when the user sees the same
 * [PairErrorKind] twice, so a StateFlow collector cannot conflate away that outcome.
 */
internal class ManualPairAttemptLedger {
    private var nextGeneration = 0L
    var event: ManualPairAttemptEvent = ManualPairAttemptEvent()
        private set

    fun begin(): Long {
        val generation = ++nextGeneration
        event = ManualPairAttemptEvent(startedGeneration = generation)
        return generation
    }

    fun complete(generation: Long): Boolean {
        if (event.startedGeneration != generation) return false
        event = event.copy(terminalGeneration = generation)
        return true
    }
}
/**
 * [host]/[port] are the QR's untrusted prefill hint — never dialed without a code.
 *
 * [codeInHand] says the scanner also read the four digits off that QR, so the user
 * confirms a TV instead of typing them. The code itself is deliberately NOT a field here:
 * this value is published state that any screen may render and any dump may print, and
 * the secret lives in the coordinator's own memory until a confirmation spends it.
 */
data class PendingPairLaunch(
    val eventId: Long,
    val host: String? = null,
    val port: Int? = null,
    val codeInHand: Boolean = false,
)

/**
 * The library and everything the folder scope derives from it, published as one value.
 *
 * They travel together because they describe each other: the selected folder and its
 * scoped list must come from one read, or a screen could show one folder name above
 * another folder's media while the library refreshes.
 *
 * [items] is the whole library and stays that way — the access-level empty states are
 * decided from it, so a chosen folder can never be mistaken for a gallery Flick was
 * never let into.
 */
data class LibraryView(
    val items: List<MediaItem> = emptyList(),
    val folders: List<LibraryFolder> = emptyList(),
    val scope: LibraryScope = LibraryScope.All,
    val scoped: List<MediaItem> = emptyList(),
)
/**
 * A sideloaded subtitle the user picked, either by a one-shot SAF document pick or by
 * a filename match inside a folder they granted. [displayName] is already normalized
 * to the label that goes on the wire; [language] is a validated BCP-47 tag, or null
 * when it is genuinely unknown so the field is omitted rather than guessed.
 */
/** [format] is read from the file's own name before [displayName] is cut to fit the wire. */
data class SelectedSubtitle(val uri: Uri, val displayName: String, val language: String?, val format: String? = null)
sealed interface CastStartState { data object Idle : CastStartState; data class ConnectingControl(val castId: String) : CastStartState; data class StartingSource(val castId: String) : CastStartState; data class AwaitingAcceptance(val castId: String) : CastStartState; data class AwaitingFirstFrame(val castId: String) : CastStartState; data class Active(val castId: String) : CastStartState; data class Failed(val castId: String, val code: String) : CastStartState }
/** [tappedAtMs] is the person's tap, on the elapsed-realtime clock; 0 for a cast this phone began itself. */
internal data class CastRequest(val item: MediaItem, val startMs: Long, val startOver: Boolean = false, val tappedAtMs: Long = 0L)
internal data class RetryStart(val startMs: Long, val startOver: Boolean)

internal object CastRetryPolicy {
    /**
     * [durationMs] is the TV-confirmed container duration, which decides eligibility;
     * [wireDurationMs] is MediaStore's, which is what the retry's `loadMedia` actually
     * carries. The two disagree on a mis-scanned or VFR file, and the receiver answers
     * startMs > durationMs by closing the control socket — a non-retryable disconnect
     * that would cost the user the whole cast. The start is clamped to what the
     * receiver will see, never to the value that merely decided it.
     */
    fun start(
        originalStartMs: Long,
        originalStartOver: Boolean,
        active: Boolean,
        confirmedMs: Long,
        durationMs: Long,
        wireDurationMs: Long,
    ): RetryStart = if (active) {
        val resumed = PlaybackResumePolicy.livePosition(confirmedMs, durationMs) ?: 0L
        RetryStart(
            if (wireDurationMs > 0L) resumed.coerceAtMost(wireDurationMs) else resumed,
            startOver = false,
        )
    } else {
        RetryStart(originalStartMs, originalStartOver)
    }
}

/**
 * Whether a transport verb sent right now would reach a TV player. An Active cast on a
 * connected socket is the only state in which one does: before that the receiver has
 * adopted no media, and after a terminal there is no cast left to command.
 *
 * The cast id is compared, not merely present: an `Active` published for a cast this
 * phone has already superseded would otherwise keep answering yes for its successor.
 */
internal fun castCommandable(
    castStart: CastStartState,
    castId: String?,
    connection: ConnectionStatus,
): Boolean = castId != null && (castStart as? CastStartState.Active)?.castId == castId &&
    connection == ConnectionStatus.CONNECTED

/**
 * Whether a failure may carry a Retry action. [retryable] is the receiver's verdict on
 * the code, but a retry is re-cast of a specific item: a terminal that lands after the
 * cast record was cleared has nothing to hand [CastCoordinator.flickToTv], and offering
 * the button then leaves the user tapping the only control on the screen for no effect.
 */
internal fun castRetryOffered(retryable: Boolean, hasCastRecord: Boolean): Boolean =
    retryable && hasCastRecord

/**
 * Terminal codes that indict the FILE rather than the link, the TV's state or this
 * phone's server — the only ones allowed to mark an item unplayable. Every member is a
 * verdict a receiver reached with the bytes in front of it: the badge they raise says a
 * TV refused this file, so nothing may enter that a TV cannot emit.
 *
 * `decoder_init` is deliberately absent: the TV has the decoder and failed to start it,
 * which is usually another app still holding it, and a file marked on that evidence would
 * be libelled for something that was never about it. `http_rejected`, `media_unreachable`
 * and their neighbours are the network having a bad minute. `source_unavailable` is not a
 * receiver code at all — `CastFailureCode` has no such constant and this phone raises it in
 * `startCast` before a byte leaves, so marking on it would badge a file for a TV that was
 * never asked.
 */
private val FileFaultCodes = setOf(
    "unsupported_container",
    "unsupported_video_codec",
    "unsupported_video_format",
    "unsupported_hdr_profile",
    "malformed_media",
)

/**
 * The one code that indicts neither the file nor the TV on its own, and both together on
 * the second try. Named because three places now have to agree on it.
 */
internal const val DecoderFaultCode = "decoder_init"

/**
 * [repeatedDecoderFault] is the second consecutive `decoder_init` for the same file with
 * no first frame in between.
 *
 * One is not evidence about the file, for the reason [FileFaultCodes] gives. Two running
 * is: a decoder another app was holding is released when that app lets go, so it does not
 * survive a fresh attempt, while a decoder this TV cannot stand up for this file's format
 * fails identically every time. Verified on the Google TV Streamer with a 4K H.264 file —
 * it failed, the TV was rebooted so nothing could still be holding a codec, and it failed
 * again the same way, while a 1080p file cast immediately afterwards. The TV's own codec
 * table declares that file supported, so no capability query would have caught it; only
 * trying it twice does.
 */
internal fun marksFileUnplayable(code: String, repeatedDecoderFault: Boolean = false): Boolean =
    code in FileFaultCodes || (repeatedDecoderFault && code == DecoderFaultCode)

/**
 * Files that have failed to find a decoder once, waiting to see whether it happens again.
 *
 * This exists because the sheet used to promise "will direct-play at full quality" on
 * every visit to a file that had never once played: `decoder_init` marks nothing, so
 * there was no evidence for the sheet to change its mind with, and the promise repeated
 * forever. A file in here has broken that promise once — enough to stop making it, not
 * enough to call the file unplayable.
 *
 * Bounded and process-lived, for the reasons [UnplayableMemory] gives about persistence.
 */
internal class DecoderFaultLedger(private val limit: Int = 32) {
    private val seen = LinkedHashSet<String>()

    /** Records a fault and answers whether this file has now failed twice running. */
    fun record(key: String): Boolean {
        if (!seen.add(key)) return true
        while (seen.size > limit) seen.remove(seen.first())
        return false
    }

    /** A frame reached the screen, so whatever was holding the decoder is gone. */
    fun forget(key: String) {
        seen.remove(key)
    }

    fun suspects(): Set<String> = seen.toSet()
}

/** A completed first-frame cast may earn the one-time invitation only from an Active session. */
internal fun supportInvitationEligibleForNormalCompletion(
    castId: String,
    currentCastId: String?,
    state: CastStartState,
): Boolean = currentCastId == castId && (state as? CastStartState.Active)?.castId == castId

/**
 * Files a receiver refused, held for the life of the process and no longer.
 *
 * Persisting this would be a much larger promise than the evidence supports: one bad
 * container read, one TV, one moment — and the file would wear the badge on every launch
 * forever, including after the user remuxed it or bought a different TV. A relaunch is
 * the cheapest amnesty there is. [limit] bounds a library the user could cast at all day;
 * the oldest verdict is the one worth forgetting first.
 */
internal class UnplayableMemory(private val limit: Int = 64) {
    private val marks = LinkedHashMap<String, String>()

    fun mark(key: String, code: String): Map<String, String> {
        marks.remove(key)
        marks[key] = code
        while (marks.size > limit) marks.remove(marks.keys.first())
        return snapshot()
    }

    /** Proof the verdict is stale — a cast of this file that reached the first frame. */
    fun clear(key: String): Map<String, String> {
        marks.remove(key)
        return snapshot()
    }

    fun snapshot(): Map<String, String> = LinkedHashMap(marks)
}

/**
 * Files a receiver played without sound, against the audio format it could not decode.
 *
 * Held for the life of the process and no longer, for the reason [UnplayableMemory] gives
 * and one more of its own: this is one file on one TV in one moment, and the sound is the
 * half of it most easily changed by something outside the app — a soundbar plugged in, a
 * Bluetooth speaker left behind, a different TV entirely. A relaunch is the cheapest
 * amnesty there is, and this fact deserves it sooner than a refusal does.
 *
 * The value is the mime the receiver named, which is `unknown` when it could not name one.
 */
internal class SilentAudioMemory(private val limit: Int = 64) {
    private val marks = LinkedHashMap<String, String>()

    fun mark(key: String, mime: String): Map<String, String> {
        marks.remove(key)
        marks[key] = mime
        while (marks.size > limit) marks.remove(marks.keys.first())
        return snapshot()
    }

    /** A fresh cast of this file, which will say so again if it is still silent. */
    fun clear(key: String): Map<String, String> {
        marks.remove(key)
        return snapshot()
    }

    fun snapshot(): Map<String, String> = LinkedHashMap(marks)
}

/** Application-scoped owner of pairing, control, service state and cast generations. */
class CastCoordinator(private val appContext: Context, private val scope: CoroutineScope) {
    val nsd = NsdDiscovery(appContext)
    val control = ControlClient(scope)
    val session = PlaybackSession(control, scope, appContext.getString(R.string.media_title_generic))
    private val haptics = FlickHaptics(appContext)
    private val store = PairingStore(appContext)
    private val supportPromptStore = SupportPromptStore(appContext)
    private val playbackProgressStore = PlaybackProgressStore(appContext, scope)
    private val playbackProgressRecorder = PlaybackProgressRecorder()
    private val audioDelayStore = AudioDelayMemoryStore(appContext, scope)
    private val audioDelayRecorder = AudioDelayRecorder()
    private val audioTrackStore = AudioTrackMemoryStore(appContext, scope)
    private val subtitleMemoryStore = SubtitleMemoryStore(appContext, scope)
    private val libraryFolderStore = LibraryFolderStore(appContext)
    private val librarySortStore = LibrarySortStore(appContext)
    private val librarySortPreference =
        LibrarySortController(librarySortStore.order(), librarySortStore::save)
    private val videoNameStore = VideoNamePreferenceStore(appContext)
    private val videoNamePreference =
        VideoNamePreferenceController(videoNameStore.simplified(), videoNameStore::save)
    private val filmPosterStore = FilmPosterPreferenceStore(appContext)
    private val filmPosterPreference =
        FilmPosterPreferenceController(filmPosterStore.enabled(), filmPosterStore::save)
    private val deviceLabel = ControlProtocolV2.normalizedLabel(Build.MODEL, 80)
        ?: appContext.getString(R.string.sender_device_generic)
    // Whether the activity is started. Written on main only; volatile because the doorbell's
    // listener thread reads it to choose a knock's reply.
    @Volatile private var foreground = false
    // Ahead of every setter that writes it.
    private val _castQueued = MutableStateFlow<String?>(null)
    // Every dial, resume and name refresh runs here; its run keeps discovery wanted, except
    // [knockResumeJob]'s: a silent resume dials stored addresses only and reads no browse.
    private var pairingJob: Job? = null
        set(value) {
            field = value
            trackDiscoveryDemand(value)
            refreshCastQueued()
            // A run can end without clearing the film queued behind it — superseded, or a
            // resume that ends on the repair face — and the flag may not outlive it.
            value?.invokeOnCompletion { refreshCastQueued() }
        }
    private var knockResumeJob: Job? = null
    private var knockResumeTvId: String? = null
    // The silent resume running now. Volatile because the doorbell's listener thread reads its
    // tvId to choose a knock's reply; [SilentResumeRun.lateHint] is main-only.
    @Volatile private var silentRun: SilentResumeRun? = null
    // When the last connect-on-open resume started, on elapsedRealtime; null before the first.
    private var lastOpenResumeAtMs: Long? = null
    private var castJob: Job? = null
    private var directLinkWatch: Job? = null
    private var directLinkReleasedFor: ControlClient.OutstandingPing? = null
    private var echoWatch: Job? = null
    private val echoTrust = DirectLinkEchoTrust()
    private val finishedCast = FinishedCastTimeout()
    // Read once: a subtitle send is recorded on the main thread.
    private val cacheDirPath: String? by lazy { runCatching { appContext.cacheDir.path }.getOrNull() }
    private val castSummary = CastSummaryRecorder(
        clockMs = SystemClock::elapsedRealtime,
        servedBytes = TransferTelemetry::processBytes,
    )

    // The running echo watch's cadence, for the ping watch to weigh its proof against.
    private var echoCadence: EchoCadenceState? = null

    // Every release path stamps and checks this one clock, so no combination of them
    // releases twice inside [DirectLinkEchoPolicy.RELEASE_DEDUPE_MS].
    private var lastDirectLinkReleaseAtMs = 0L

    // The last answered echo, on the clock pings are stamped with: a ping sent before it
    // proves nothing the echo has not since disproved. See [DirectLinkWatchPolicy.releasesFor].
    private var lastEchoAnsweredAtMs = 0L
    private var echoSkippedFor: ControlClient.OutstandingPing? = null

    // When the current startup began: a release at or after it earns the startup's one retry.
    private var castStartedAtMs = 0L
    private var libraryJob: Job? = null
    private var subtitleJob: Job? = null
    private var progressResolutionJob: Job? = null
    private var subtitleRecallJob: Job? = null
    private var heldLineCheck: Job? = null

    /**
     * The pairing attempt a pre-cast liveness check is running under, or null. Held as the
     * attempt rather than as a flag because [invalidatePairingAttempt] is how Cancel reaches
     * the check, and a flag cleared by the check's own teardown would lag that by a dispatch.
     */
    private var castProbeAttempt: Long? = null
        set(value) {
            val cleared = field != null && value == null
            field = value
            if (cleared) tvLibrary.onCastQueueCleared()
            refreshCastQueued()
        }
    private val _subtitleOwnerKey = MutableStateFlow<String?>(null)

    /**
     * Which film [selectedSubtitle] belongs to, as that film's identity and nothing else.
     *
     * The selection is one per app and not one per film: a live cast owns it, so browsing
     * to another film mid-cast leaves the casting film's subtitle attached while the screen
     * in front of the viewer is showing something else entirely. A screen that names the
     * selection has to answer that before it draws anything, and this key is all it needs
     * to — never the owning item, which is more than the question asks for.
     *
     * A flow because a recall lands after the sheet is already drawn: the copy is proven on
     * disk while the user is still reading it.
     */
    val subtitleOwnerKey: StateFlow<String?> = _subtitleOwnerKey.asStateFlow()

    // The item and not its Uri: a Uri cannot produce a fingerprint, and the subtitle
    // memory is filed under the same identity the resume checkpoint is.
    private var subtitleOwner: MediaItem? = null
        set(value) {
            field = value
            // Published from the setter rather than written beside each assignment: a key
            // that had drifted from the owner would let one film's screen name another
            // film's subtitle, which is the one thing the owner exists to prevent.
            _subtitleOwnerKey.value = value?.uriKey
        }
    private val pairingGate = PairingAttemptGate()
    private val tvNameRefreshGate = TvNameRefreshGate()
    private val manualPairAttemptLedger = ManualPairAttemptLedger()
    private val pairCodeReset = PairCodeReset()
    private val castGate = CastGenerationGate()
    private val libraryGate = MediaLibraryLoadGate()
    private var currentCastId: String? = null
    private var accepted: CompletableDeferred<JSONObject>? = null
    private var ready: CompletableDeferred<JSONObject>? = null
    // Both this and [castProbeAttempt] hold the TV library's catalog pushes back while set,
    // and many paths clear them without a cast ever starting, so the library hears it here.
    private var pendingCast: CastRequest? = null
        set(value) {
            val cleared = field != null && value == null
            field = value
            if (cleared) tvLibrary.onCastQueueCleared()
            refreshCastQueued()
        }
    private var retryItem: CastRequest? = null
    private var currentRequest: CastRequest? = null
    private var loadSentCastId: String? = null

    /**
     * The last address this phone actually dialed, held so a failure can be measured
     * against this phone's own /24. The authenticated endpoint is torn down by the time
     * a face composes, and the paired record's host is where the TV was last SEEN — a
     * resume may have reached it somewhere else.
     *
     * Provenance rides with the address because the measurement is worthless without it:
     * see [LanProximity.sameSubnetClaim].
     */
    private var dialedHost: DialedHost? = null
    // The four digits a scanned v4 QR carried, held here rather than in the published
    // launch so the only way to reach them is to spend them. Cleared with the launch.
    private var pendingPairCode: String? = null
    private val unplayableMemory = UnplayableMemory()
    private val silentAudioMemory = SilentAudioMemory()
    private val decoderFaults = DecoderFaultLedger()
    private val linkMonitor = LinkCapacityMonitor { SystemClock.elapsedRealtime() }
    private val wifiAssociations = WifiAssociationMonitor(appContext)

    // The last moment this phone provably put bytes on the media socket, off the same
    // 1 Hz readings the capacity monitor measures on. It is the second witness a control
    // link that has gone quiet is judged against — see [ControlRecoveryPolicy].
    private var lastServedByteAtMs = 0L
    private var controlRecoveries = 0
    private var lastControlRecoveryAtMs = 0L
    // Spent by [beginStartupRetry] and returned only by [beginUserCast]: a recovery re-cast
    // or a block-wait dial is still the viewer's one cast, and may not buy it a second retry.
    private var startupRetries = 0
    // Set while a retry's dial is on its way to an accept: what it met there is still the
    // original failure's to explain. See [CastStartupPolicy.busyFaceCode].
    private var startupRetrying: StartupRetryReason? = null
    // The failure a retry was started by, where its reason alone does not name it. Read only
    // beside [startupRetrying], and written by every retry.
    private var startupRetryFaceCode: String? = null

    /**
     * The window this phone spends waiting a router block out, and the film it is holding.
     *
     * Its own [Job], never [pairingJob]: that one is shared by resume(), refreshTvName()
     * and runPairing(), and [invalidatePairingAttempt] cancels it — including from inside
     * the dial this window itself asks for.
     *
     * [blockVerdict] and [blockAdvertised] are how the sweep's answer reaches the loop, and
     * it takes both: they are the two facts [ControlRecoveryPolicy.waitsOn] weighs. Neither
     * survives the sweep that produced them — the fault exists only where the candidate walk
     * ends (see resume()), where it is flattened into a code, and the re-resolve is asked
     * for there and nowhere else.
     *
     * [blockDialing] marks this window's OWN dial, which passes through
     * [beginPairingAttempt] like every other and would otherwise cancel the window from
     * inside it.
     */
    private var blockJob: Job? = null
        set(value) { field = value; trackDiscoveryDemand(value) }
    private var blockRequest: CastRequest? = null
    private var blockArmedAtMs = 0L
    private var blockVerdict: DialFault? = null
    private var blockAdvertised = false
    private var blockDialing = false

    /** Set only around a dial the person started, so [resume] may give it a second sweep. */
    private var userDialing = false

    /**
     * The control link this phone is putting back under a cast the TV is still playing.
     *
     * Its own [Job] for [blockJob]'s reason, and it dials through [ControlClient.resume]
     * directly rather than through [resume]: that one passes [beginPairingAttempt], moves the
     * route and raises faces, and this is invisible but for the banner [reattaching] draws.
     * [reattachCastId] is set for exactly as long as the job runs, and every failed dial it
     * makes reports DISCONNECTED to [onControlLost], which reads it to stay out of the way.
     */
    private var reattachJob: Job? = null
        set(value) { field = value; trackDiscoveryDemand(value) }
    private var reattachCastId: String? = null
    /** When each recent reattach began, newest last — see [ControlReattachPolicy.attempt]. */
    private val reattachStartsMs = ArrayDeque<Long>()
    private var lastReattachAtMs = 0L

    // A subtitle chosen while the link was being put back: a receiver that re-adopts ignores
    // every field of the reattach load but the cast id and URL, so the change is re-sent once
    // it lands.
    private var subtitleOwedCastId: String? = null

    // Recorded while the address is still on it: a blip removes the address first, and
    // nothing could find the interface by that address afterwards.
    private var servedInterface: String? = null

    // The title the cast's own load carried, so the reattach load names the film the same.
    private var castTitle: String? = null

    private val _reattaching = MutableStateFlow(false)

    /** Whether the Now Playing banner says the link is being put back under a film the TV still holds. */
    val reattaching: StateFlow<Boolean> = _reattaching.asStateFlow()

    private val _route = MutableStateFlow<Route>(if (store.last() == null) Route.Connect else Route.Library)
    val route: StateFlow<Route> = _route.asStateFlow()
    private val _pendingPairLaunch = MutableStateFlow<PendingPairLaunch?>(null)
    val pendingPairLaunch: StateFlow<PendingPairLaunch?> = _pendingPairLaunch.asStateFlow()
    private val _showQualitySheet = MutableStateFlow(false); val showQualitySheet = _showQualitySheet.asStateFlow()
    private val _showDiagnostics = MutableStateFlow(false); val showDiagnostics = _showDiagnostics.asStateFlow()
    private val _showSupportSheet = MutableStateFlow(false); val showSupportSheet = _showSupportSheet.asStateFlow()
    private val _showSupportInvitation = MutableStateFlow(false); val showSupportInvitation = _showSupportInvitation.asStateFlow()
    val devices = nsd.devices
    // Read here, at construction, rather than by the screen: the first library this
    // publishes is already narrowed, so a scoped library never opens on everything and
    // then visibly drops the files the user scoped away.
    private var libraryFolder: LibraryFolderChoice? = libraryFolderStore.choice()
    private var libraryResolved = false
    // The last MediaStore read [publishLibrary] was given, so a resume that reads the same rows
    // republishes nothing and leaves the art walk already running alone.
    private var publishedRead: PublishedRead<MediaItem>? = null
    private val _library = MutableStateFlow(
        LibraryView(scope = LibraryFolders.scope(libraryFolder, emptyList(), resolved = false)),
    )
    val library = _library.asStateFlow()

    /**
     * Whether the last MediaStore walk reached the end of its cursor, or null where no
     * walk has answered yet.
     *
     * The empty state and the grid's advisory both need it, and neither may infer it from
     * the list: a read that stopped partway looks exactly like a short library. Null is
     * the seed rather than false because false is itself a finding — "Android stopped
     * answering" — and a read still in flight has found nothing of the sort.
     */
    private val _libraryComplete = MutableStateFlow<Boolean?>(null)
    val libraryComplete = _libraryComplete.asStateFlow()
    /**
     * The order the grid deals its tiles in. Read at construction like the folder above, so
     * the first grid a launch paints is already in the order this phone's owner chose — a
     * library that opened newest-first and then visibly re-dealt itself would be a worse
     * answer than not remembering at all.
     *
     * The list itself is NOT sorted here: applying it is the grid's, because the scoped list
     * this publishes is what the library's search index is keyed on, and re-dealing it would
     * refold every name in the library on the tap that changed the order.
     */
    val librarySort = librarySortPreference.order
    private val _libraryLoading = MutableStateFlow(false); val libraryLoading = _libraryLoading.asStateFlow()
    private val _mediaAccess = MutableStateFlow(MediaAccess.NONE); val mediaAccess = _mediaAccess.asStateFlow()
    val connection = control.connection

    /**
     * Whether the dial that made, or is making, the current connection was nobody's tap: a
     * knock's, an open's or a prompt's silent resume, a reattach, or a name refresh. Set when
     * each dial begins, so it is settled before control reaches CONNECTED.
     */
    private val _connectSilent = MutableStateFlow(false); val connectSilent = _connectSilent.asStateFlow()
    private val _connectedTv = MutableStateFlow(store.last()?.let { PairedTv(it.name, it.host, it.port, it.tvId) }); val connectedTv = _connectedTv.asStateFlow()

    /**
     * Whether this phone had already paired with some TV before this launch — read once,
     * because it is a fact about the past and nothing in this process can change it.
     *
     * The v1 half is the whole point. [connectedTv] is seeded from the v2 record alone,
     * so a phone that paired under the old host-keyed scheme and has not re-paired since
     * reads as never-paired — which would be a lie told to the one user who most
     * demonstrably knows better. A v1 record is retired only by a visible v2 pair at the
     * same host (see [PairingStore.save]), so consulting both is what makes this durable
     * across that migration rather than only after it.
     */
    val pairedBeforeThisLaunch: Boolean =
        _connectedTv.value != null || store.legacyLast() != null
    private val _pairTarget = MutableStateFlow<DiscoveredTv?>(null); val pairTarget = _pairTarget.asStateFlow()
    private val _pairError = MutableStateFlow<PairErrorKind?>(null); val pairError = _pairError.asStateFlow()
    private val _manualPairAttempt = MutableStateFlow(ManualPairAttemptEvent())
    internal val manualPairAttempt: StateFlow<ManualPairAttemptEvent> = _manualPairAttempt.asStateFlow()
    private val _connectFromLibrary = MutableStateFlow(false); val connectFromLibrary = _connectFromLibrary.asStateFlow()
    private val _castingItem = MutableStateFlow<MediaItem?>(null); val castingItem = _castingItem.asStateFlow()
    private val tvSubtitleBroker =
        appTvSubtitleBroker(AppTvSubtitlePort(appContext, ::tvSubtitleCast, ::adoptTvSubtitle))

    /** What the media server's `/o/{token}/…` routes answer from (tv-subtitle-search.md). */
    val tvSubtitleRoutes: OnlineSubtitleRoutes = tvSubtitleRoutes(tvSubtitleBroker)
    // The film a startup retry is re-dialing, for the connecting screen alone: between the
    // retry's teardown and the new cast there is no cast, and [castingItem] must say so to
    // everything that reads it as one — the dock, the busy face.
    private val _startupRetryItem = MutableStateFlow<MediaItem?>(null); val startupRetryItem = _startupRetryItem.asStateFlow()
    private val _castStart = MutableStateFlow<CastStartState>(CastStartState.Idle); val castStart = _castStart.asStateFlow()

    /**
     * The film ([MediaItem.uriKey]) of a flick accepted but still behind a dial or a liveness
     * check, both of which leave [castStart] Idle for up to seconds; null when none is. That
     * film's detail page reads it as already sending. Another film's page does not: flicking
     * it replaces the queued one, as it always has.
     */
    val castQueued: StateFlow<String?> get() = _castQueued
    private val _castFailure = MutableStateFlow<CastFailure?>(null); val castFailure = _castFailure.asStateFlow()
    // The failed cast's item outlives the cast record the terminal tears down: the error
    // face offers to play it here, and both the tile and the detail sheet remember it.
    private val _failureItem = MutableStateFlow<MediaItem?>(null); val failureItem = _failureItem.asStateFlow()
    private val _unplayableFiles = MutableStateFlow<Map<String, String>>(emptyMap()); val unplayableFiles = _unplayableFiles.asStateFlow()
    /** Files the TV played silently, each against the audio mime it could not decode. */
    private val _silentAudioFiles = MutableStateFlow<Map<String, String>>(emptyMap()); val silentAudioFiles = _silentAudioFiles.asStateFlow()
    /** Files that have failed to find a decoder once. The sheet stops promising for these. */
    private val _decoderSuspects = MutableStateFlow<Set<String>>(emptySet()); val decoderSuspects = _decoderSuspects.asStateFlow()
    private val _selectedSubtitle = MutableStateFlow<SelectedSubtitle?>(null); val selectedSubtitle = _selectedSubtitle.asStateFlow()
    val simplifiedVideoNames = videoNamePreference.simplified
    val filmPosters = filmPosterPreference.enabled
    val playback = session.state; val pulses = session.pulses

    /**
     * Whether the TV can be driven right now. The same guard the media notification
     * arms its transport with, published so an in-app surface can decide whether to
     * OFFER a control at all rather than leave one that silently does nothing.
     *
     * Written from [publishTransport], not derived from the two flows it reads: the
     * current cast id is a plain field, and a `combine` would keep answering for a
     * cast the coordinator has already torn down.
     */
    private val _commandable = MutableStateFlow(false); val commandable = _commandable.asStateFlow()

    /** The A/V nudge in force for this cast. Nothing on the wire reports it back. */
    val audioDelayMs = session.audioDelayMs

    /** The TV's audio tracks for this cast; null while no listing is held (an older TV). */
    val audioTracks = session.audioTracks
    internal val playbackProgress = playbackProgressStore.state

    /** What this phone has proven about the link carrying the live cast. Never terminal. */
    val linkVerdict: StateFlow<LinkVerdict> = linkMonitor.verdict

    /** The stalling card: raised by the rebuffer count alone, dismissible, never blocking. */
    val linkStall: StateFlow<LinkStall> = linkMonitor.stall

    // Captured at the terminal, before teardown resets the monitor: the error face has to
    // read the link as it was when the cast died, not as an idle phone reads it after.
    private val _failureLinkVerdict = MutableStateFlow<LinkVerdict>(LinkVerdict.Unknown)
    val failureLinkVerdict: StateFlow<LinkVerdict> = _failureLinkVerdict.asStateFlow()

    /**
     * Whether this phone and the TV it was talking to shared a /24 when the cast died.
     *
     * Null is the honest third answer and not a default: this phone could not place
     * itself next to the TV — no address of its own, no Wi-Fi link for the copy to make
     * its claim about, an address it only remembered rather than met on the network it is
     * on now, or a TV that answered no fresh advertisement and is therefore not provably
     * on that network at all — so neither "you are on the same network" nor its opposite
     * may be claimed. See [sameSubnetAs] and [dialPlacesTv]. Captured at the terminal for
     * [failureLinkVerdict]'s reason — by the time the face composes the endpoint is gone.
     */
    private val _failureSameSubnet = MutableStateFlow<Boolean?>(null)
    val failureSameSubnet: StateFlow<Boolean?> = _failureSameSubnet.asStateFlow()

    /**
     * Whether this phone is still checking behind the error face on screen.
     *
     * Live rather than frozen with the failure, because it is the only claim that face
     * makes about the future: the window closes on its own, and the sentence promising it
     * has to close with it.
     */
    private val _waitingOutBlock = MutableStateFlow(false)
    val waitingOutBlock: StateFlow<Boolean> = _waitingOutBlock.asStateFlow()

    /**
     * The phone's media notification, spending the same verbs the remote does.
     *
     * Every one of these republishes synchronously, because [CastRemotePlayer] reads the
     * published snapshot back the instant a hook returns: a value that only arrived a
     * dispatch later would hand the platform the pre-command state and flicker the
     * play/pause button back to what it was.
     *
     * The guard is the same one that decides what the notification offers, restated here
     * because a hardware media key can arrive at any moment and does not consult a button.
     */
    private val transportCommands = object : CastTransportCommands {
        override fun togglePlaying() {
            if (transportCommandable()) session.togglePlayPause()
            publishTransport()
        }

        override fun setPlaying(play: Boolean) {
            if (transportCommandable() && session.state.value.playing != play) {
                session.togglePlayPause()
            }
            publishTransport()
        }

        override fun skip(deltaMs: Long) {
            if (transportCommandable()) session.skip(deltaMs)
            publishTransport()
        }

        override fun seekTo(positionMs: Long) {
            if (transportCommandable()) session.seekTo(positionMs)
            publishTransport()
        }

        override fun stop() {
            // Deliberately ungated: Stop is the source service's own teardown and has to
            // work whatever the TV is doing, which is why the notification offers it in
            // every state the others are withheld in.
            stopCast()
            publishTransport()
        }
    }

    // Set by the first [onMediaAccess]; until then [mediaAccess] is a default, not an answer.
    private var mediaAccessEvaluated = false

    /**
     * The TV library channel. Declared after every flow it reads, because it starts collecting
     * them as it is built.
     */
    private val tvLibrary = TvLibrary(appContext, scope, object : LibraryPhone {
        override val control get() = this@CastCoordinator.control
        override val library get() = this@CastCoordinator.library
        override val libraryLoading get() = this@CastCoordinator.libraryLoading
        override val libraryComplete get() = this@CastCoordinator.libraryComplete
        override val mediaAccess get() = this@CastCoordinator.mediaAccess
        override val playbackProgress get() = this@CastCoordinator.playbackProgress
        override val unplayableFiles get() = this@CastCoordinator.unplayableFiles
        override val silentAudioFiles get() = this@CastCoordinator.silentAudioFiles
        override val simplifiedVideoNames get() = this@CastCoordinator.simplifiedVideoNames
        override val filmPosters get() = this@CastCoordinator.filmPosters
        override fun pairing(tvId: String) = store.get(tvId)?.takeIf { !it.needsRepair }
        override fun tvName() = _connectedTv.value?.name
        override fun visible() = foreground
        // A play during a TV update, or while this phone installs its own update, is answered busy (update contract §9).
        override fun castStartInFlight() = this@CastCoordinator.castStartInFlight() || tvUpdate.holdsCasts() ||
            tvSetup.holdsCasts() || selfUpdate?.holdsCasts() == true
        override fun castLive() = currentCastId != null || castProbeRunning() || pendingCast != null
        override fun play(item: MediaItem, fromStart: Boolean) = if (fromStart) startOver(item) else flickToTv(item)
        override fun refreshLibrary() = refreshMediaLibrary()
        override fun rereadLibraryQuietly() = this@CastCoordinator.rereadLibraryQuietly()
        override fun subtitleLabel(item: MediaItem): String? =
            _selectedSubtitle.value?.takeIf { subtitleOwner?.uri == item.uri }?.displayName
                ?: rememberedSubtitle(subtitleMemoryStore.state.value, PlaybackMediaFingerprint.of(item))?.displayName
        override fun readyPairing() = store.last()?.takeIf { !it.needsRepair }
        override fun mediaAccessGranted() = currentVideoAccess(appContext) != MediaAccess.NONE
        override fun ensureMediaAccess() {
            if (!mediaAccessEvaluated) onMediaAccess(currentVideoAccess(appContext))
        }
        override fun dialing() = pairingJob?.isActive == true || blockJob?.isActive == true ||
            _pairTarget.value != null || _pendingPairLaunch.value != null
        override fun dialInFlight() = pairingJob?.isActive == true || blockJob?.isActive == true ||
            knockResumeJob?.isActive == true
        override fun knockResumingTv() = knockResumeTvId?.takeIf { knockResumeJob?.isActive == true }
        override fun silentResume(pairing: PairingStore.Pairing, hintHost: String?, kind: SilentResumeKind) =
            this@CastCoordinator.silentResume(pairing, hintHost, kind)
        override fun silentResumeTv() = silentRun?.tvId
        override fun silentResumeKind() = silentRun?.kind?.takeIf { knockResumeJob?.isActive == true }
        override fun dialingBesidesSilentResume() = blockJob?.isActive == true ||
            _pairTarget.value != null || _pendingPairLaunch.value != null ||
            (pairingJob?.isActive == true && pairingJob !== knockResumeJob)
        override fun supersedeSilentResume() {
            if (knockResumeJob?.isActive == true && pairingJob === knockResumeJob) invalidatePairingAttempt()
        }
        override fun lateResumeHint(tvId: String, host: String?) {
            if (host == null || knockResumeJob?.isActive != true) return
            silentRun?.takeIf { it.tvId == tvId && LateResumeHint.accepts(it.kind) }?.let {
                it.lateHint = host
                it.knocked = true
            }
        }
        override fun hangUpControl() {
            if (currentCastId == null && pendingCast == null && !castProbeRunning()) control.close()
        }
    })

    /** "Show my library on my TV" (library channel, contract §3). */
    val tvLibraryEnabled: StateFlow<Boolean> = tvLibrary.enabled

    fun selectTvLibrary(enabled: Boolean) = tvLibrary.select(enabled)

    /** "When your TV opens Flick" (library contract §13.5). */
    val tvConnectMode: StateFlow<TvConnectMode> = tvLibrary.connectMode

    fun selectTvConnectMode(mode: TvConnectMode) = tvLibrary.selectConnectMode(mode)

    /** The `knockOk` a verified knock gets; on the doorbell's listener thread, not main. */
    internal fun knockReply(tvId: String): KnockReply = tvLibrary.knockReply(tvId)

    /** A verified doorbell knock (library contract §13), on the main thread. */
    internal fun onDoorbellKnock(tvId: String, keyId: String, peerHost: String?, reply: KnockReply) =
        tvLibrary.onKnock(tvId, keyId, peerHost, reply)

    /** "Connect" or "Not now" on the connect prompt, on the main thread. */
    internal fun onConnectPromptChoice(tvId: String, connect: Boolean) = tvLibrary.onPromptChoice(tvId, connect)

    internal fun onDoorbellPort(port: Int?) = tvLibrary.onDoorbellPort(port)

    /** The phone booted or Flick was updated. */
    internal fun onSystemStart() = tvLibrary.onSystemStart()

    internal fun readyServiceRestarted(): String? = tvLibrary.readyServiceRestarted()

    /** The ready-mode self-check alarm fired (library contract §8.1). */
    internal fun onReadySelfCheck() = tvLibrary.onReadySelfCheck()

    /** The process has just started, whatever started it. */
    internal fun onProcessStart() = tvLibrary.onProcessStart()

    /**
     * Settings' answer to whether the TV can wake this phone. [batteryExempt] and [restricted]
     * are read by the screen on each resume; the rest is read here.
     */
    internal fun tvWakeStatus(batteryExempt: Boolean, restricted: Boolean): TvWakeStatus =
        TvWakeStatusPolicy.status(
            libraryOn = tvLibrary.enabled.value,
            paired = store.last()?.takeIf { !it.needsRepair } != null,
            mediaAccess = currentVideoAccess(appContext) != MediaAccess.NONE,
            batteryExempt = batteryExempt,
            restricted = restricted,
            serviceRunning = TvReadyService.running,
            listenerBound = tvLibrary.doorbellBound(),
            onTvNetwork = TvReadyService.onTvNetwork,
        )

    /**
     * The silent resume for a knock, the app coming to the foreground, or the prompt's
     * Connect: [refreshTvName]'s shape. Nobody tapped Connect for it, so a failure is silent,
     * never marks the pairing for repair and never moves the route.
     *
     * [knockHost] proved the pairing key by knocking, and control v2 authenticates whatever
     * answers there, so it is tried at the stored port for a TV whose address changed: first
     * for a knock's own resume, which dials moments after the knock, and behind the stored
     * endpoint otherwise ([ResumeCandidates.forKnock]). Only a resume that succeeds there
     * writes it, as any resume does. A knock's resume also gives up on a silent connect sooner
     * ([SilentResumeRetry]) so it lands inside the TV's grace, and journals every dial. Every
     * way out journals once; every failure lets the knock's wake lock go,
     * since a knock that arrived meanwhile from the same TV waits on this resume.
     *
     * A resume a knock stands behind sweeps its endpoints once more ([SilentResumeRetry]),
     * after dropping a direct link the last dial proved one-sided.
     */
    private fun silentResume(pairing: PairingStore.Pairing, knockHost: String?, kind: SilentResumeKind): Boolean {
        if (pairingJob?.isActive == true) return false
        val candidates = ArrayDeque(
            ResumeCandidates.forKnock(pairing.host, pairing.port, pairing.tvId, knockHost, SilentResumeRetry.knockFirst(kind)),
        )
        val connectTimeoutMs = SilentResumeRetry.connectTimeoutMs(kind)
        val attempt = beginPairingAttempt()
        _connectSilent.value = true
        val run = SilentResumeRun(pairing.tvId, kind)
        silentRun = run
        if (kind.personActed) tvLibrary.onPersonResume(pairing.tvId)
        val job = scope.launch {
            var outcome = "failed"
            var dials = 0
            var sweep = 1
            val dialed = HashSet<Pair<String, Int>>()
            val swept = ArrayList<ResumeCandidates.Endpoint>()
            var sawTransportFailure = false
            var sawOtherFailure = false
            var unheardHost: String? = null
            try {
                sweeps@ while (true) {
                    while (true) {
                        val endpoint = candidates.removeFirstOrNull()
                            ?: LateResumeHint.endpoint(run.lateHint, pairing.port, dialed)?.also { run.lateHint = null }
                            ?: break
                        dialed += endpoint.address
                        swept += endpoint
                        dials += 1
                        val dialStartedAtMs = SystemClock.elapsedRealtime()
                        val result = control.resume(pairing, endpoint.host, endpoint.port, connectTimeoutMs)
                        if (kind == SilentResumeKind.KNOCK) {
                            IncidentJournal.record(
                                "knock_resume_dial",
                                "dial" to dials,
                                "sweep" to sweep,
                                "ms" to SystemClock.elapsedRealtime() - dialStartedAtMs,
                                "outcome" to result.javaClass.simpleName,
                                "upgraded" to ((result as? ControlClient.Result.TimedOut)?.upgraded == true),
                                "knock_host" to (endpoint.host == knockHost),
                            )
                        }
                        if (!pairingGate.isCurrent(attempt)) {
                            outcome = "superseded"
                            return@launch
                        }
                        val resumed = (result as? ControlClient.Result.Resumed)?.endpoint
                        if (resumed == null) {
                            FlickLog.w("ws", "${kind.logName} dial=$dials -> ${result.javaClass.simpleName}")
                            unheardHost = endpoint.host.takeIf { PhoneDirectLink.provesUnheard(result) }
                            when (result) {
                                is ControlClient.Result.Denied ->
                                    if (result.reason in TRANSIENT_DENIALS) sawTransportFailure = true else sawOtherFailure = true
                                is ControlClient.Result.Unreachable,
                                is ControlClient.Result.TimedOut,
                                is ControlClient.Result.RejectedByTv -> sawTransportFailure = true
                                else -> sawOtherFailure = true
                            }
                            continue
                        }
                        val committed = PairingPersistence.commit {
                            store.commitVerifiedEndpoint(pairing.tvId, resumed.tv, endpoint.host, endpoint.port)
                        }
                        if (!committed) {
                            control.close()
                            outcome = "commit"
                            return@launch
                        }
                        _connectedTv.value = PairedTv(resumed.tv, endpoint.host, endpoint.port, pairing.tvId)
                        _connectedTv.value?.let(::seedEchoTrust)
                        publishTransport()
                        outcome = "ok"
                        return@launch
                    }
                    val again = SilentResumeRetry.sweepsAgain(
                        sweep = sweep,
                        knocked = kind.knockBacked || run.knocked,
                        transportOnly = sawTransportFailure && !sawOtherFailure,
                        onWifi = com.flick.sender.NetworkUtils.getWifiLinkInfo(appContext) != null,
                    )
                    if (!again) break@sweeps
                    // A knock that just crossed the LAN and a dial that then went unheard is the
                    // one-sided direct link; a stream still flowing proves the link instead.
                    val released = !servedWithin(PhoneDirectLink.SERVING_PROOF_MS) &&
                        unheardHost?.let { releaseDirectLink(it, "knock_unanswered") } == true
                    // The first sweep may have used most of the knock's lock, and the wait below
                    // does not count down while the phone sleeps.
                    TvReadyService.extendKnockWake()
                    delay(SilentResumeRetry.pauseMs(kind, released))
                    if (!pairingGate.isCurrent(attempt)) {
                        outcome = "superseded"
                        return@launch
                    }
                    sweep++
                    FlickLog.i("ws", "${kind.logName} sweep=$sweep")
                    candidates += swept
                    swept.clear()
                    dialed.clear()
                    sawTransportFailure = false
                    unheardHost = null
                }
            } finally {
                // A dial the person started cancels this one through the same gate.
                if (outcome == "failed" && !pairingGate.isCurrent(attempt)) outcome = "superseded"
                // A prompt's tap that replaced this run holds the knock's wake lock for itself now.
                val replaced = silentRun.let { it != null && it !== run }
                if (silentRun === run) silentRun = null
                val ok = outcome == "ok"
                IncidentJournal.record(
                    kind.journalEvent, "ok" to ok, "reason" to outcome, "dials" to dials, "sweeps" to sweep,
                )
                // On success the library holds it until the TV's first catalog, and gets the
                // whole of it however long the dials took.
                if (ok) TvReadyService.extendKnockWake() else if (!replaced) TvReadyService.releaseKnockWake()
            }
        }
        knockResumeJob = job
        knockResumeTvId = pairing.tvId
        pairingJob = job
        return true
    }

    /**
     * A start the viewer could still be waiting on: anything from the first dial to the
     * first frame, including a cast queued behind a liveness check or the progress read.
     */
    private fun castStartInFlight(): Boolean {
        val stage = _castStart.value
        val starting = stage is CastStartState.ConnectingControl || stage is CastStartState.StartingSource ||
            stage is CastStartState.AwaitingAcceptance || stage is CastStartState.AwaitingFirstFrame
        return starting || castProbeRunning() || pendingCast != null || progressResolutionJob?.isActive == true
    }

    init {
        // Here rather than beside a cast: the interval this answers about begins before any
        // cast is started and outlasts every one that fails.
        wifiAssociations.start()
        CastTransportState.attach(transportCommands)
        scope.launch { control.frames.collect(::onFrame) }
        scope.launch { FilmPosters.retries.drop(1).collect { warmFilmArt(_library.value.items) } }
        scope.launch { FilmPosters.unmeteredArrivals.drop(1).collect { warmFilmArt(_library.value.items) } }
        scope.launch { session.haptics.collect { haptics.play(it) } }
        // The offset the viewer stopped on, and none of the ones the blade or the walk
        // passed through getting there. The recorder decides whether it is worth a write;
        // this only decides when one is worth considering.
        scope.launch {
            collectSettledAudioDelay(session.audioDelayMs) { delayMs ->
                audioDelayRecorder.settled(delayMs)?.let(::enqueueAudioDelay)
            }
        }
        scope.launch {
            TransferTelemetry.samples.collect { sample ->
                // A sample that carried nothing says only that the TV's buffer was full;
                // one that carried bytes is the TV proving it is still there.
                if (sample.bytes > 0L) lastServedByteAtMs = SystemClock.elapsedRealtime()
                linkMonitor.onSample(sample)
            }
        }
        scope.launch { session.state.collect(linkMonitor::onPlayback) }
        // The TV's own frames are what move the notification's scrubber and flip its
        // play/pause face; the service re-posts only when what it renders actually changed.
        scope.launch { session.state.collect { publishTransport() } }
        // Only the transitions: Marginal republishes every second with a fresh measurement,
        // and 200 lines of ring buffer is the whole phone-side diagnostics channel.
        scope.launch {
            var lastKind: String? = null
            linkMonitor.verdict.collect { verdict ->
                val kind = verdict.javaClass.simpleName
                if (kind == lastKind) return@collect
                lastKind = kind
                val detail = when (verdict) {
                    is LinkVerdict.Proven -> " peakBps=${verdict.peakBps}"
                    is LinkVerdict.Marginal -> " measuredBps=${verdict.measuredBps} requiredBps=${verdict.requiredBps}"
                    is LinkVerdict.Starved -> " measuredBps=${verdict.measuredBps} requiredBps=${verdict.requiredBps}"
                    LinkVerdict.Unknown -> ""
                }
                FlickLog.i("cast", "link verdict=$kind$detail")
            }
        }
        scope.launch {
            ServerStateHolder.terminalEvent.collect { event ->
                event?.takeIf { it.castId == currentCastId }?.let(::onSourceTerminal)
            }
        }
        // A file that stopped being readable mid-play. It is a terminal in its own right:
        // the bytes have stopped and the TV will run out of buffer, but only this phone
        // knows why, and waiting for the receiver's guess would spend that knowledge.
        scope.launch {
            ServerStateHolder.sourceFault.collect { event ->
                event?.takeIf { it.castId == currentCastId }?.let { terminal(it.castId, it.code) }
            }
        }
        scope.launch { control.connection.collect { status ->
            if (status == ConnectionStatus.CONNECTED) session.onConnected()
            if (status == ConnectionStatus.DISCONNECTED) currentCastId?.let(::onControlLost)
            publishTransport()
            requestDiscoveryReconcile()
        } }
        // A rename on the TV is the one fact about the receiver that reaches this phone
        // over neither channel it holds: the control wire is frozen and carries no name
        // change, and its session survives the app being backgrounded, so it is never
        // re-established on its own. An advertisement is the only cue left — a cue and
        // never the value, which is what [TvNameRefreshGate] is for.
        //
        // Combined with the cast stage and the route because a cue met while this phone is
        // busy is deferred rather than dropped, and every reason to defer it ends on one of
        // those two rather than on another advertisement. mDNS need not re-resolve a record
        // it already holds, so without them a hint met mid-cast — or met while the viewer
        // was reading the Connect screen — could wait for a rename that never comes.
        scope.launch {
            combine(nsd.devices, _castStart, _route) { discovered, _, _ -> discovered }
                .collect(::considerTvNameRefresh)
        }
    }

    /**
     * The control socket went down under a live cast.
     *
     * It used to be a terminal on sight, and that cost a viewer a film it had no business
     * costing them: Ktor's ping watchdog reports a lost link after 30 s of missing pong,
     * and the phone was still serving the TV tens of megabits a second the whole time.
     * A WebSocket that went quiet is one witness; the media socket is the other, and
     * [ControlRecoveryPolicy] is where the two are weighed. Where the bytes stopped too,
     * the TV really has gone and the terminal below is unchanged.
     *
     * Before any of that, a cast the TV was playing is reattached rather than re-cast
     * ([ControlReattachPolicy]): the receiver keeps an orphaned cast playing for a grace
     * period and re-adopts it for this phone's load of the same cast and URL, so the film
     * never stops. Only a reattach that does not land reaches [recoverOrFail].
     */
    private fun onControlLost(castId: String) {
        // A reattach dials, fails and drops sockets of its own, and each of those reports
        // DISCONNECTED here; the reattach owns what happens to the cast until it ends.
        if (reattachCastId == castId) return
        // A cast queued behind a liveness check is replacing this one, so the loss ends it
        // here and nothing more: a recovery would re-cast the film the viewer just walked
        // away from over the one they chose, and a terminal would raise a face for it in
        // between. The socket is gone, so no remote stop is sent.
        if (castProbeRunning()) {
            FlickLog.w("cast", "control lost castIdFp=${FlickLog.fp(castId)} superseded=true")
            castSummary.outcome(castId, CastSummaryRecorder.SUPERSEDED)
            castJob?.cancel()
            cleanup(castId, stopRemoteIfLoaded = false)
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        val serving = ControlRecoveryPolicy.mediaPathServing(lastServedByteAtMs, nowMs)
        if (beginReattach(castId, serving, nowMs)) return
        recoverOrFail(castId, serving)
    }

    /**
     * Re-cast, wait a block out, or fail — the loss rules this phone had before reattach, run
     * unchanged where no reattach was tried and where one gave up.
     *
     * Recovery is a re-cast rather than a bare reconnect: a receiver that did not keep the
     * cast (an older one, or one whose grace ran out) has no playback on the far end for a
     * re-established link to re-adopt. What it costs the viewer is the re-buffer a seek
     * costs; what it saves them is the film.
     */
    private fun recoverOrFail(castId: String, serving: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        val request = currentRequest
        val pairing = _connectedTv.value?.let { store.get(it.tvId) }?.takeIf { !it.needsRepair }
        val reachedActive = (_castStart.value as? CastStartState.Active)?.castId == castId
        val attempt = ControlRecoveryPolicy.attempt(controlRecoveries, lastControlRecoveryAtMs, nowMs)
        val recovers = ControlRecoveryPolicy.recovers(
            reachedActive = reachedActive,
            mediaServing = serving,
            canDial = request != null && pairing != null,
            attempt = attempt,
        )
        FlickLog.w("cast", "control lost castIdFp=${FlickLog.fp(castId)} serving=$serving attempt=$attempt recovering=$recovers")
        IncidentJournal.record("control_lost", "serving" to serving, "attempt" to attempt, "recovering" to recovers, "reattach" to false)
        castSummary.onControlLost(castId)
        // A startup whose socket dropped under it is the other half of a stalled TV: one
        // that missed its own adoption budget answers the load by closing this socket. It
        // gets the one quiet re-dial before any face, from where it started.
        val startupLoss = CastStartupPolicy.reasonForControlLoss(reachedActive)
        if (request != null && startupLoss != null && startupRetryAllowed(startupLoss)) {
            castJob?.cancel()
            beginStartupRetry(castId, startupLoss, stopRemoteIfLoaded = false)
            flickToTv(request)
            return
        }
        if (!recovers || request == null) {
            // Captured HERE, above the terminal: cleanup() nulls currentRequest and
            // retryCast() spends retryItem, so nothing below this line still names the film
            // or the second it was on.
            val waited = request
                ?.takeIf {
                    ControlRecoveryPolicy.waitsOutLoss(
                        reachedActive = reachedActive,
                        canDial = pairing != null,
                    )
                }
                ?.let { pending ->
                    val start = resumedStartFor(pending, active = reachedActive)
                    pending.copy(startMs = start.startMs, startOver = start.startOver, tappedAtMs = 0L)
                }
            // Retryable now, whatever the reason. A link that dropped says nothing about
            // the file, and the error face has to be able to offer the film back — which
            // for this code it could not, so the cast simply ended.
            terminal(castId, "control_disconnected", retryable = true)
            // After the face, never instead of it. The window is a second chance behind a
            // terminal the viewer can already act on, and its first dial is what decides
            // whether this was the measured block or a TV that has gone.
            if (waited != null) armBlockWait(waited)
            return
        }
        controlRecoveries = attempt
        lastControlRecoveryAtMs = nowMs
        castSummary.outcome(castId, CastSummaryRecorder.RECOVERED)
        val resumed = resumedStartFor(request, active = true)
        // The face before the dial: this cast is being re-established rather than failing,
        // and the connecting screen is the only one that says so.
        publishCastStart(CastStartState.ConnectingControl(castId))
        _route.value = Route.Connecting
        // Then the dead cast, in full, BEFORE the re-dial. Every failure path inside a
        // resume assumes this coordinator holds no cast, and one left standing would keep
        // a foreground server and a media notification alive behind an error face. No
        // remote stop is sent: the socket that would carry it is the one that just went.
        cleanup(castId, clearStart = false, stopRemoteIfLoaded = false)
        flickToTv(request.copy(startMs = resumed.startMs, startOver = resumed.startOver, tappedAtMs = 0L))
    }

    /** The server state while it is serving [castId] with a URL the TV can hold, or null. */
    private fun servingState(castId: String): ServerUiState? =
        ServerStateHolder.state.value.takeIf {
            it.castId == castId && it.status == ServerStatus.RUNNING && it.videoUrl != null && it.lanIp != null
        }

    /** Where [served] stands on the interface this cast is served on. */
    private fun servedAddress(served: String): ServedAddress = ControlReattachPolicy.address(
        served = served,
        servedOwned = com.flick.sender.NetworkUtils.isOwnedLanIpv4(served),
        interfaceAddress = servedInterface?.let(com.flick.sender.NetworkUtils::siteLocalIpv4On),
    )

    /**
     * Start putting the control link back under [castId], answering whether that is what
     * happens. False leaves the loss to [recoverOrFail] exactly as before.
     *
     * Nothing is torn down: the media server, its token, the foreground service and its
     * locks, the playback state and the Now Playing screen all stay, because the film is
     * still playing on the TV and the URL it holds is still this phone's.
     */
    private fun beginReattach(castId: String, servingAtLoss: Boolean, nowMs: Long): Boolean {
        val server = servingState(castId)
        val pairing = _connectedTv.value?.let { store.get(it.tvId) }?.takeIf { !it.needsRepair }
        val reachedActive = (_castStart.value as? CastStartState.Active)?.castId == castId
        val attempt = ControlReattachPolicy.attempt(reattachStartsMs, nowMs)
        val address = server?.lanIp?.let(::servedAddress) ?: ServedAddress.ABSENT
        val reattach = ControlReattachPolicy.reattaches(
            reachedActive = reachedActive,
            serverRunning = server != null,
            canDial = currentRequest != null && pairing != null,
            address = address,
            attempt = attempt,
        )
        if (!reattach) return false
        while (reattachStartsMs.size >= ControlReattachPolicy.MAX_ATTEMPTS) reattachStartsMs.removeFirst()
        reattachStartsMs.addLast(nowMs)
        lastReattachAtMs = nowMs
        reattachCastId = castId
        _reattaching.value = true
        _connectSilent.value = true
        FlickLog.w(
            "cast",
            "control lost castIdFp=${FlickLog.fp(castId)} serving=$servingAtLoss reattach=true attempt=$attempt " +
                "address=${address.name.lowercase()} atMs=$nowMs",
        )
        IncidentJournal.record("control_lost", "serving" to servingAtLoss, "attempt" to attempt, "reattach" to true, "address" to address)
        castSummary.onControlLost(castId)
        publishTransport()
        reattachJob = scope.launch {
            runReattach(castId, servingAtLoss, nowMs)
            // Every way out that has more to do clears this itself; one that found the cast
            // already gone must not leave the banner up behind it.
            if (reattachCastId == castId) clearReattach()
        }
        return true
    }

    /**
     * Re-dial with capped backoff until the cast is re-adopted, the window closes, or the TV
     * answers with something a further dial would only repeat.
     *
     * Every tick re-reads where this phone's own address stands. A phone that blipped has
     * none for a moment, and dialing from none only fails, so the tick polls instead; when
     * the same address comes back the listener is checked before anything else, because the
     * TV's player is already retrying the URL that names it.
     */
    private suspend fun runReattach(castId: String, servingAtLoss: Boolean, armedAtMs: Long) {
        // Each dial picks from the advertised records, which a moved TV refreshes.
        nsd.ensureBrowsing()
        var dials = 0
        var absent = false
        var sawGap = false
        var linkReleases = 0
        var lastLinkReleaseAtMs = 0L
        var pastWindow = false
        var lastAnswer: String? = null
        while (true) {
            val waitMs = ControlReattachPolicy.delayWithinWindowMs(
                ControlReattachPolicy.nextDelayMs(dials, absent),
                armedAtMs,
                SystemClock.elapsedRealtime(),
            )
            delay(waitMs)
            val nowMs = SystemClock.elapsedRealtime()
            if (currentCastId != castId) return
            val tvPulling = servedWithin(ControlReattachPolicy.PULLING_WINDOW_MS)
            if (!ControlReattachPolicy.continues(armedAtMs, nowMs, tvPulling)) {
                return fallBackFromReattach(castId, servingAtLoss, "window", dials, windowClosed = true)
            }
            if (!pastWindow && !ControlReattachPolicy.open(armedAtMs, nowMs)) {
                pastWindow = true
                FlickLog.i("cast", "reattach window passed, tv still pulling castIdFp=${FlickLog.fp(castId)} dials=$dials")
                IncidentJournal.record("reattach_extended", "dials" to dials)
            }
            val server = servingState(castId) ?: return fallBackFromReattach(castId, servingAtLoss, "server", dials)
            val host = server.lanIp ?: return fallBackFromReattach(castId, servingAtLoss, "server", dials)
            val address = servedAddress(host)
            if (address == ServedAddress.CHANGED) return fallBackFromReattach(castId, servingAtLoss, "address", dials)
            absent = address == ServedAddress.ABSENT
            if (absent) sawGap = true
            if (!ControlReattachPolicy.dials(address)) continue
            if (sawGap) {
                sawGap = false
                ensureMediaListening(castId, host)
                if (currentCastId != castId) return
            }
            val pairing = _connectedTv.value?.let { store.get(it.tvId) }?.takeIf { !it.needsRepair }
                ?: return fallBackFromReattach(castId, servingAtLoss, "unpaired", dials)
            dials += 1
            val candidates = ResumeCandidates.ordered(pairing.host, pairing.port, pairing.tvId, devices.value)
            val candidate = candidates[(dials - 1) % candidates.size]
            val result = control.resume(pairing, candidate.host, candidate.port)
            if (currentCastId != castId) return
            val answer = result.javaClass.simpleName
            if (ControlReattachPolicy.logsDial(dials, sameAnswer = answer == lastAnswer)) {
                FlickLog.i("ws", "reattach dial=$dials ${candidate.host}:${candidate.port} -> $answer")
            }
            lastAnswer = answer
            if (PhoneDirectLink.provesUnheard(result) && !servedWithin(PhoneDirectLink.SERVING_PROOF_MS) &&
                ControlReattachPolicy.releasesLink(linkReleases, lastLinkReleaseAtMs, SystemClock.elapsedRealtime()) &&
                releaseDirectLink(candidate.host, "reattach_unanswered")
            ) {
                linkReleases += 1
                lastLinkReleaseAtMs = SystemClock.elapsedRealtime()
            }
            when (ControlReattachPolicy.classify(result)) {
                ReattachDial.RETRY -> Unit
                ReattachDial.REFUSED -> return fallBackFromReattach(castId, servingAtLoss, "refused", dials)
                ReattachDial.RESUMED -> {
                    val endpoint = (result as ControlClient.Result.Resumed).endpoint
                    commitReattachedEndpoint(pairing, endpoint, candidate.host, candidate.port)
                    when (reloadOnReattach(castId, server, endpoint)) {
                        ReattachLoad.LOADED -> return finishReattach(castId, dials, restarted = false)
                        ReattachLoad.RESTARTED -> return finishReattach(castId, dials, restarted = true)
                        ReattachLoad.LINE_LOST -> Unit
                        ReattachLoad.ADDRESS -> return fallBackFromReattach(castId, servingAtLoss, "address", dials)
                        ReattachLoad.NOT_LISTENING -> return fallBackFromReattach(castId, servingAtLoss, "listener", dials)
                        ReattachLoad.UNANSWERED -> return fallBackFromReattach(castId, servingAtLoss, "unanswered", dials)
                        ReattachLoad.GONE -> return
                    }
                }
            }
        }
    }

    private enum class ReattachLoad { LOADED, RESTARTED, LINE_LOST, ADDRESS, NOT_LISTENING, UNANSWERED, GONE }

    /**
     * Send the cast's own load again — same cast id, URL and title — and wait for the TV
     * to take it. A receiver that kept the orphan answers both frames at once without
     * touching its player; one that did not starts the film at the position sent, which is
     * the slower half of the same two waits a startup has.
     */
    private suspend fun reloadOnReattach(
        castId: String,
        server: ServerUiState,
        endpoint: ControlClient.AuthenticatedEndpoint,
    ): ReattachLoad {
        val host = server.lanIp ?: return ReattachLoad.ADDRESS
        val url = server.videoUrl ?: return ReattachLoad.ADDRESS
        // The TV names the address it sees this phone at, and the URL it would fetch names
        // another: a phone that reached it from elsewhere has nothing at that URL to serve.
        if (endpoint.peerIp != host) return ReattachLoad.ADDRESS
        if (!ensureMediaListening(castId, host)) return ReattachLoad.NOT_LISTENING
        if (currentCastId != castId) return ReattachLoad.GONE
        val item = _castingItem.value ?: return ReattachLoad.GONE
        val title = castTitle
            ?: ControlProtocolV2.normalizedLabel(displayedVideoName(item.name), 200)
            ?: appContext.getString(R.string.media_title_generic)
        val startMs = ControlReattachPolicy.loadStartMs(session.state.value.confirmedMs, item.durationMs)
        val acceptedNow = CompletableDeferred<JSONObject>()
        val readyNow = CompletableDeferred<JSONObject>()
        accepted = acceptedNow
        ready = readyNow
        // A receiver that starts afresh refills its buffer, and that refill is not a stall.
        linkMonitor.onReload()
        if (!session.reloadLive(castId, url, title, item.durationMs, startMs)) return ReattachLoad.LINE_LOST
        tvLibrary.onLoadMedia(castId, item)
        FlickLog.i("cast", "reattach load castIdFp=${FlickLog.fp(castId)} startMs=$startMs")
        val accept = awaitUnlessLineLost(acceptedNow, CastStartupPolicy.ACCEPT_TIMEOUT_MS)
        if (accept != true) return if (accept == false) ReattachLoad.LINE_LOST else ReattachLoad.UNANSWERED
        val readied = awaitUnlessLineLost(readyNow, CastStartupPolicy.FIRST_FRAME_TIMEOUT_MS)
        if (readied != true) return if (readied == false) ReattachLoad.LINE_LOST else ReattachLoad.UNANSWERED
        if (currentCastId != castId) return ReattachLoad.GONE
        val frame = readyNow.await()
        val restarted = ControlReattachPolicy.restarted(frame.optLong("probeLatencyMs"), frame.optLong("startupMs"))
        return if (restarted) ReattachLoad.RESTARTED else ReattachLoad.LOADED
    }

    /**
     * True for [frame] arriving, false for the control link dropping first, null for
     * neither inside [timeoutMs]. A dropped link is the window's to retry; silence on a
     * link that stayed up is a TV that will not take the load.
     */
    private suspend fun awaitUnlessLineLost(frame: CompletableDeferred<JSONObject>, timeoutMs: Long): Boolean? =
        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val lost = async { control.connection.first { it != ConnectionStatus.CONNECTED } }
                try {
                    select<Boolean> {
                        frame.onAwait { true }
                        lost.onAwait { false }
                    }
                } finally {
                    lost.cancel()
                }
            }
        }

    /**
     * Make sure something accepts on [host] at the media port before a load names it.
     *
     * The probe comes first so a listener that survived the blip is left alone: restarting
     * one would cut the TV's live connection for nothing. Only a dead one is rebound, on the
     * same port with the same token, and then probed again until it answers.
     */
    private suspend fun ensureMediaListening(castId: String, host: String): Boolean {
        if (withContext(Dispatchers.IO) { mediaServerListening(host) }) return true
        FlickLog.w("bind", "media server not listening after blip castIdFp=${FlickLog.fp(castId)}")
        CastServerService.relisten(appContext, castId, host)
        repeat(RELISTEN_PROBES) {
            delay(RELISTEN_PROBE_INTERVAL_MS)
            if (currentCastId != castId) return false
            if (withContext(Dispatchers.IO) { mediaServerListening(host) }) return true
        }
        return false
    }

    /** The endpoint a reattach landed at, recorded the way [resume] records one. */
    private fun commitReattachedEndpoint(
        pairing: PairingStore.Pairing,
        endpoint: ControlClient.AuthenticatedEndpoint,
        host: String,
        port: Int,
    ) {
        val committed = PairingPersistence.commit {
            store.commitVerifiedEndpoint(pairing.tvId, endpoint.tv, host, port)
        }
        // A write that failed costs the next resume a sweep, never the film being played.
        if (!committed) FlickLog.w("pair", "reattach endpoint not saved tvId=${pairing.tvId}")
        _connectedTv.value = PairedTv(endpoint.tv, host, port, pairing.tvId)
        _connectedTv.value?.let(::seedEchoTrust)
    }

    /** The film is back under a live link; the cast never left Active. */
    private fun finishReattach(castId: String, dials: Int, restarted: Boolean) {
        val subtitleOwed = subtitleOwedCastId == castId
        clearReattach()
        FlickLog.i(
            "cast",
            "reattached castIdFp=${FlickLog.fp(castId)} dials=$dials restarted=$restarted " +
                "subtitleOwed=$subtitleOwed atMs=${SystemClock.elapsedRealtime()}",
        )
        IncidentJournal.record(
            "control_reattached",
            "dials" to dials,
            "restarted" to restarted,
            "since_loss_ms" to SystemClock.elapsedRealtime() - lastReattachAtMs,
        )
        castSummary.onReconnected(castId, SystemClock.elapsedRealtime() - lastReattachAtMs)
        val rotation = session.state.value.rotation
        if (restarted) session.onRestartedByReload()
        // The reattach load already spent the socket's inherited cast, so this repeat
        // reaches the receiver's in-place reload rather than its re-adopt.
        if (subtitleOwed) reloadArmedSubtitle(castId)
        // A receiver that started the film afresh reset its offset to in-sync and its
        // rotation to Auto; one that re-adopted already holds both, and receiving either
        // again changes nothing.
        val nudge = session.audioDelayTargetMs
        if (nudge != AudioDelayPolicy.IN_SYNC_MS) session.applyRememberedAudioDelay(nudge)
        if ((restarted || subtitleOwed) && rotation != VideoRotation.Auto) session.setRotation(rotation)
        // A TV that re-adopted the cast kept the chosen track itself; one that restarted
        // the film starts on its default, and is asked again only for a track it listed.
        if (restarted) session.reassertAudioTrack()
        session.onReattachFinished()
        publishTransport()
    }

    /**
     * The window gave up; the loss goes to the rules it would have met with no reattach.
     *
     * The reattach is cleared FIRST: every way out of [recoverOrFail] runs [cleanup], which
     * ends a running reattach — and this is still running inside it.
     */
    private fun fallBackFromReattach(
        castId: String,
        servingAtLoss: Boolean,
        reason: String,
        dials: Int,
        windowClosed: Boolean = false,
    ) {
        clearReattach()
        if (currentCastId != castId) return
        val servingNow = ControlRecoveryPolicy.mediaPathServing(lastServedByteAtMs, SystemClock.elapsedRealtime())
        FlickLog.w("cast", "reattach gave up castIdFp=${FlickLog.fp(castId)} reason=$reason dials=$dials")
        IncidentJournal.record("reattach_gave_up", "reason" to reason, "dials" to dials)
        // The window may end on a socket that authenticated and then sat silent over the
        // load; a re-cast checks a held line before trusting it, so it is left for that.
        recoverOrFail(castId, ControlReattachPolicy.fallbackServing(servingAtLoss, servingNow, windowClosed))
    }

    /** Stop a reattach without touching the cast: whatever ended it owns the cast now. */
    private fun endReattach() {
        if (reattachCastId == null && reattachJob == null) return
        reattachJob?.cancel()
        clearReattach()
    }

    private fun clearReattach() {
        reattachJob = null
        reattachCastId = null
        subtitleOwedCastId = null
        _reattaching.value = false
    }

    /**
     * Another dial is starting while a reattach runs. The two would close each other's
     * sockets, and the other one is a person doing something, so the reattached cast is
     * ended here — locally, because the only socket that could carry a stop is the one being
     * replaced. A new film reaches here through its own resume and starts in its place.
     */
    private fun abandonReattach() {
        val castId = reattachCastId ?: return
        endReattach()
        FlickLog.w("cast", "reattach abandoned castIdFp=${FlickLog.fp(castId)} reason=dial")
        castSummary.outcome(castId, CastSummaryRecorder.ABANDONED)
        if (currentCastId == castId) {
            castJob?.cancel()
            cleanup(castId, stopRemoteIfLoaded = false)
        }
    }

    /**
     * Where a re-cast of [request] should start, from what the TV last confirmed.
     *
     * One rule for both the immediate recovery and the window that waits a block out: the
     * position is clamped to the duration that goes on the wire, because the receiver
     * answers startMs > durationMs by closing the control socket.
     */
    private fun resumedStartFor(request: CastRequest, active: Boolean): RetryStart {
        val playback = session.state.value
        return CastRetryPolicy.start(
            originalStartMs = request.startMs,
            originalStartOver = request.startOver,
            active = active,
            confirmedMs = playback.confirmedMs,
            durationMs = playback.durationMs,
            wireDurationMs = request.item.durationMs,
        )
    }

    /**
     * Wait a router block out, and put the film back the moment the path returns.
     *
     * The fault this exists for was measured rather than theorised (research/03): the
     * router stops forwarding between exactly these two devices while both stay healthy on
     * the same radio, multicast keeps crossing so mDNS goes on advertising a TV no socket
     * can reach, and thirteen to twenty minutes later it clears itself. Nothing an
     * unprivileged app can do repairs it, so this does not try to. It waits.
     *
     * Three properties this window has to hold, each of them a bug someone would otherwise
     * hit:
     *
     * It is INVISIBLE while it runs. It moves no route, plays no haptic, and spends a dial
     * only from the error face this loss already put on screen — [idleForBlockRetry] is
     * [idleForNameRefresh]'s discipline applied to a louder background action, and for the
     * same reason: a dial nobody asked for arrives on the Connect screen as a pairing, and
     * a phone that buzzes at nobody is worse than the thing it was fixing.
     *
     * It holds NO LOCKS. The cast's Wi-Fi and wake locks went with `cleanup()` before this
     * opened, and no battery exemption is asked for, so Doze will defer these waits — the
     * loop is written against a monotonic deadline rather than against the delay it asked
     * for, and re-checks rather than trusting one to have fired on time.
     *
     * And what it does at the end is a NEW cast, not a reconnect: the receiver tore its own
     * session down when the control socket died, so there is nothing on the far end to
     * re-adopt. The viewer pays a re-buffer, and no copy anywhere pretends otherwise.
     */
    private fun armBlockWait(request: CastRequest) {
        blockRequest = request
        if (blockJob?.isActive == true) return
        blockArmedAtMs = SystemClock.elapsedRealtime()
        blockVerdict = null
        blockAdvertised = false
        _waitingOutBlock.value = true
        // Stamped on the same monotonic clock the association log uses, so the question
        // this whole feature exists to answer — did a re-association end the block? — is a
        // subtraction across two lines of one ring rather than a clock conversion.
        FlickLog.i(
            "cast",
            "block wait armed atMs=$blockArmedAtMs windowMs=${ControlRecoveryPolicy.BLOCK_WINDOW_MS}",
        )
        blockJob = scope.launch {
            var attempt = 0
            while (true) {
                attempt += 1
                awaitElapsed(
                    SystemClock.elapsedRealtime() +
                        ControlRecoveryPolicy.retryDelayMs(attempt, Random.nextDouble()),
                )
                val nowMs = SystemClock.elapsedRealtime()
                if (!ControlRecoveryPolicy.waiting(blockArmedAtMs, nowMs)) {
                    FlickLog.i("cast", "block wait done reason=window atMs=$nowMs attempts=$attempt")
                    break
                }
                if (!idleForBlockRetry()) {
                    FlickLog.i("cast", "block wait done reason=busy atMs=$nowMs attempts=$attempt")
                    break
                }
                val pending = blockRequest ?: break
                val pairing = _connectedTv.value?.let { store.get(it.tvId) }?.takeIf { !it.needsRepair }
                if (pairing == null) {
                    FlickLog.i("cast", "block wait done reason=unpaired atMs=$nowMs attempts=$attempt")
                    break
                }
                // Every tick, because SWEEP_BUDGET at SWEEP_PERIOD_MS is five minutes of
                // re-resolution and this window is twenty. start() is idempotent and
                // re-arms that budget.
                nsd.start()
                // A dial that lands ends in a foreground-service start, which the platform
                // answers with a throw rather than a refusal while this app is in the
                // background. The window keeps running; the attempt is simply not spent.
                if (!foregroundStartAllowed(Build.VERSION.SDK_INT, currentProcessImportance())) {
                    FlickLog.i("cast", "block retry skipped reason=background atMs=$nowMs attempt=$attempt")
                    continue
                }
                FlickLog.i("cast", "block retry attempt=$attempt atMs=$nowMs sinceArmedMs=${nowMs - blockArmedAtMs}")
                // Cleared before the dial, so a sweep that ends anywhere but the arm that
                // records one — a busy receiver, a denial, a write that failed here —
                // cannot be read as the previous attempt's fault all over again.
                blockVerdict = null
                blockAdvertised = false
                blockDialing = true
                flickToTv(pending)
                blockDialing = false
                // The sweep runs on pairingJob, and its answer is what decides whether this
                // is still worth waiting on. Joining is also what keeps the cadence honest:
                // a candidate walk can spend seconds, and those are seconds of the window.
                pairingJob?.join()
                if (!ControlRecoveryPolicy.waitsOn(
                        blockVerdict,
                        blockAdvertised,
                        blockArmedAtMs,
                        SystemClock.elapsedRealtime(),
                    )
                ) {
                    FlickLog.i(
                        "cast",
                        "block wait done reason=fault fault=${blockVerdict?.name?.lowercase() ?: "none"} " +
                            "advertised=$blockAdvertised atMs=${SystemClock.elapsedRealtime()} attempts=$attempt",
                    )
                    break
                }
            }
            clearBlockWait()
        }
    }

    /**
     * What a completed candidate sweep leaves the window: its two facts, and whether to go
     * on.
     *
     * This is the only place a finished sweep still holds a [DialFault] — past it the
     * failure is a code and a face — and [freshlyAdvertised] is the answer to the resolve
     * that sweep spent, which is asked for nowhere else. Together they are what keeps the
     * window armed for the measured layer-2 fingerprint and not for a TV that is simply
     * switched off, whose dead neighbour entry answers with the same EHOSTUNREACH.
     *
     * [request] is the cast that was queued behind the dial, read before `failPendingResume`
     * moves it into the retry slot. With nothing queued there is nothing to put back and
     * nothing to wait for.
     */
    private fun considerBlockWait(fault: DialFault?, freshlyAdvertised: Boolean, request: CastRequest?) {
        blockVerdict = fault
        blockAdvertised = freshlyAdvertised
        val nowMs = SystemClock.elapsedRealtime()
        // A window already open keeps its own deadline: twenty minutes is the outage this
        // is sized against, not the allowance of each attempt inside it.
        val armedAtMs = if (blockJob?.isActive == true) blockArmedAtMs else nowMs
        if (request == null || !ControlRecoveryPolicy.waitsOn(fault, freshlyAdvertised, armedAtMs, nowMs)) {
            endBlockWait()
            return
        }
        blockArmedAtMs = armedAtMs
        armBlockWait(request)
    }

    /**
     * Whether the window may spend a dial right now.
     *
     * [Route.Failure] is the whole of the navigation test, and it is deliberately positive:
     * this window exists behind the face its own loss raised, so anywhere else is the viewer
     * having moved on — to the library, to a film, to the Connect screen this must never
     * dial underneath.
     *
     * It answers only about the moment before the dial. A tap that lands while the sweep
     * runs is [navigate]'s to catch, because by then this loop is inside `join`.
     */
    private fun idleForBlockRetry(): Boolean =
        currentCastId == null && pendingCast == null && pairingJob?.isActive != true &&
            _pairTarget.value == null && _pendingPairLaunch.value == null &&
            _route.value is Route.Failure

    /**
     * Sleep until [dueAtMs] on the monotonic clock.
     *
     * Not one `delay`: nothing holds a wake lock across this window, so the timer behind it
     * is deferred by Doze and counts device-uptime rather than elapsed time. One wait can
     * therefore return minutes late, or — coming out of a doze — before the deadline it was
     * asked for. Only the deadline is believed.
     */
    private suspend fun awaitElapsed(dueAtMs: Long) {
        while (true) {
            val remainingMs = dueAtMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) return
            delay(remainingMs)
        }
    }

    /** The window is over: the film is back on, or the viewer moved on. */
    private fun endBlockWait() {
        val armed = blockJob?.isActive == true || blockRequest != null
        blockJob?.cancel()
        blockJob = null
        // Every cast start passes through here, so a window that was never open says
        // nothing rather than logging the end of a wait nobody was keeping.
        if (!armed) return
        FlickLog.i("cast", "block wait ended atMs=${SystemClock.elapsedRealtime()}")
        clearBlockWait()
    }

    private fun clearBlockWait() {
        blockRequest = null
        blockVerdict = null
        blockAdvertised = false
        blockArmedAtMs = 0L
        _waitingOutBlock.value = false
    }

    private fun transportCommandable(): Boolean =
        castCommandable(_castStart.value, currentCastId, control.connection.value)

    /**
     * This phone's own site-local address, or null.
     *
     * Null is proof there is no LAN to cast over. A non-null value proves the opposite
     * only in the weak sense [LanProximity] documents — a cellular rmnet 10/8 address
     * satisfies it — so nothing here may turn a non-null into a claim about Wi-Fi.
     */
    private fun ownLanIpv4(): String? = com.flick.sender.NetworkUtils.getSiteLocalIpv4()

    /**
     * Whether this phone and [dialed] sit on one /24, or null where that cannot be claimed.
     *
     * The Wi-Fi test is [LanProximity]'s documented limit rather than belt-and-braces: a
     * cellular rmnet 10/8 address satisfies the /24 comparison against an ISP-default TV
     * address, and every body this feeds rules the Wi-Fi out BY NAME. A phone that is not
     * on Wi-Fi at all is exactly the phone for which "join the right network" is the fix,
     * so it must reach the hedged copy rather than the copy that rules the network out.
     *
     * It cannot rule out a second network that happens to share the same /24 — a hotspot
     * or a neighbour's AP on the same consumer-router default range — because nothing
     * readable without a location permission distinguishes those. The claim stays "on the
     * same network", never "the network is fine". A remembered address is not even that
     * much, which is the gate [LanProximity.sameSubnetClaim] holds.
     */
    private fun sameSubnetAs(dialed: DialedHost?): Boolean? {
        if (com.flick.sender.NetworkUtils.getWifiLinkInfo(appContext) == null) return null
        return LanProximity.sameSubnetClaim(ownLanIpv4(), dialed)
    }

    /**
     * Whether this phone provably holds neither a Wi-Fi link nor a LAN address — the only
     * state in which "this phone isn't on a Wi-Fi network" is a fact rather than a guess
     * about whatever a bare `SocketException` meant.
     */
    private fun offNetwork(): Boolean =
        com.flick.sender.NetworkUtils.getWifiLinkInfo(appContext) == null && ownLanIpv4() == null

    /**
     * Republish what the media notification may say and do. Cheap and idempotent — a
     * `MutableStateFlow` drops an equal value — so every edge that could change it calls
     * this rather than each of them deciding whether it needed to.
     */
    private fun publishTransport() {
        val castId = currentCastId
        val item = _castingItem.value
        _commandable.value = transportCommandable()
        if (castId == null || item == null) {
            CastTransportState.publish(null)
            return
        }
        val playback = session.state.value
        CastTransportState.publish(
            CastTransportSnapshot(
                castId = castId,
                // The name the library shows, under the live preference — never the
                // release filename the wire and the sidecar matcher still use.
                title = displayedVideoName(item.name).ifBlank {
                    appContext.getString(R.string.media_title_generic)
                },
                deviceName = _connectedTv.value?.name,
                // MediaStore's duration is all there is until the TV confirms the
                // container's, and a scrubber needs one before the first frame lands.
                durationMs = if (playback.durationMs > 0L) playback.durationMs else item.durationMs.coerceAtLeast(0L),
                positionMs = playback.targetMs,
                bufferedMs = playback.bufferedMs,
                playing = playback.playing,
                phase = playback.phase,
                headHeld = playback.skipping || playback.scrubbing,
                commandable = transportCommandable(),
            ),
        )
    }

    fun onStart() {
        nsd.start()
        checkHeldLine()
    }

    /** The app came back in front of the viewer; the socket held while it was away may not have survived that. */
    fun onForeground() {
        foreground = true
        selfUpdate?.onForeground()
        logUpload?.onForeground()
        tvLibrary.onAppForeground()
        reconcileDiscovery()
        checkHeldLine()
        maybeOpenResume()
    }

    /**
     * Connect on open (library contract §8): with the library on, opening the app dials the
     * last TV quietly, so a TV showing its idle screen gets the library without a tap here.
     * Throttled so switching apps back and forth does not dial each time.
     */
    private fun maybeOpenResume() {
        val pairing = store.last()?.takeIf { !it.needsRepair }
        val nowMs = SystemClock.elapsedRealtime()
        val start = OpenResumePolicy.shouldResume(
            libraryEnabled = tvLibrary.enabled.value,
            readyPairing = pairing != null,
            mediaAccess = currentVideoAccess(appContext) != MediaAccess.NONE,
            controlIdle = control.connection.value == ConnectionStatus.DISCONNECTED,
            castLive = currentCastId != null || castProbeRunning() || pendingCast != null ||
                reattachCastId != null || reattachJob?.isActive == true,
            castStarting = castStartInFlight(),
            dialInFlight = pairingJob?.isActive == true || blockJob?.isActive == true ||
                knockResumeJob?.isActive == true,
            pairUiOpen = _pairTarget.value != null || _pendingPairLaunch.value != null,
            lastAttemptAtMs = lastOpenResumeAtMs,
            nowMs = nowMs,
        )
        if (!start || pairing == null) return
        if (silentResume(pairing, null, SilentResumeKind.OPEN)) lastOpenResumeAtMs = nowMs
    }

    /** The app left the viewer's sight: discovery runs on only for what still needs it. */
    fun onBackground() {
        foreground = false
        selfUpdate?.refresh()
        reconcileDiscovery()
        tvLibrary.onAppBackground()
    }

    /**
     * Keeps the mDNS browse running exactly while [DiscoveryDemand.wanted] says so. Cheap
     * and idempotent, so every edge that can change the answer asks again rather than
     * each deciding whether it did.
     */
    private fun reconcileDiscovery() {
        val wanted = DiscoveryDemand.wanted(
            foreground = foreground,
            attemptInFlight = (pairingJob?.isCompleted == false && pairingJob !== knockResumeJob) ||
                reattachJob?.isCompleted == false,
            blockWaitArmed = blockJob?.isCompleted == false,
            castLive = currentCastId != null,
            connection = control.connection.value,
        )
        if (wanted) nsd.ensureBrowsing() else nsd.stop()
    }

    /**
     * Posted rather than run inline: a job is replaced by first clearing the field, and a
     * reconcile in that gap would stop the browse the replacement is about to want.
     */
    private fun requestDiscoveryReconcile() {
        scope.launch(Dispatchers.Main) { reconcileDiscovery() }
    }

    private fun trackDiscoveryDemand(job: Job?) {
        requestDiscoveryReconcile()
        job?.invokeOnCompletion { requestDiscoveryReconcile() }
    }

    /**
     * Ask the held control socket whether anything still answers on it, and hang it up
     * quietly if nothing does.
     *
     * Quietly is the whole contract: no route, no face, no haptic, and no re-dial. The
     * phone was not asked to do anything, so the only honest outcome is a Connect screen
     * that stops calling the TV connected and a next cast that dials afresh rather than
     * handing its load to a socket nobody reads. It runs once per foregrounding and never
     * on a timer — a router block (research/03) is not repaired by asking it more often.
     */
    private fun checkHeldLine() {
        val line = control.line()
        val allowed = ControlLiveness.checksHeldLine(
            held = line != null,
            castLive = currentCastId != null,
            castQueued = castProbeRunning(),
            dialing = pairingJob?.isActive == true,
            checking = heldLineCheck?.isActive == true,
        )
        if (!allowed || line == null) return
        heldLineCheck = scope.launch {
            if (control.confirmAlive(line) != Liveness.DEAD) return@launch
            // Asked again: a cast, a queued cast or a dial begun while the ping was out owns
            // what happens to this socket now, and each of them has its own answer to a
            // dead one.
            val stillIdle = ControlLiveness.checksHeldLine(
                held = true,
                castLive = currentCastId != null,
                castQueued = castProbeRunning(),
                dialing = pairingJob?.isActive == true,
                checking = false,
            )
            if (stillIdle && control.retire(line)) {
                FlickLog.w("ws", "line retired reason=idle_unanswered")
                // The line that kept connect-on-open from dialing is gone; still in front, dial now.
                if (foreground) maybeOpenResume()
            }
        }
    }
    fun selectSimplifiedVideoNames(simplified: Boolean) =
        videoNamePreference.select(simplified)

    fun selectFilmPosters(enabled: Boolean) {
        filmPosterPreference.select(enabled)
        if (enabled) warmFilmArt(_library.value.items) else filmArtJob?.cancel()
    }

    private var filmArtJob: Job? = null

    // Whether the newest walk settled: ran to its end with nothing left unfetched. A cancelled
    // one leaves this false so an unchanged re-read can run it again; one that ended with a
    // lookup or an image failed does too, but no sooner than [filmArtRetryAtMs]. Main thread
    // only. [filmArtWalk] numbers the walks, so an older one cannot vouch for the walk that
    // replaced it.
    private var filmArtWalked = false
    private var filmArtRetryAtMs = 0L
    private var filmArtWalk = 0

    /**
     * Every load that changed the library re-runs it, so a film added since last time gets its
     * art before it is seen. Off the main thread: [scope] is Main.immediate, and the walk parses
     * every name and reads the poster cache once per title.
     */
    private fun warmFilmArt(items: List<MediaItem>) {
        filmArtJob?.cancel()
        if (!filmPosters.value) return
        val walk = ++filmArtWalk
        filmArtWalked = false
        filmArtRetryAtMs = 0L
        filmArtJob = scope.launch(Dispatchers.IO) {
            val settled = prefetchFilmArt(appContext, items)
            withContext(Dispatchers.Main.immediate) {
                if (isActive && filmArtWalk == walk) {
                    filmArtWalked = settled
                    if (!settled) filmArtRetryAtMs = SystemClock.elapsedRealtime() + FilmPosters.FAILURE_BACKOFF_MS
                }
            }
        }
    }

    // The read the activity's creation started, until the first resume after it has looked.
    private var creationReadJob: Job? = null

    /** The activity's creation-time read: the one read a resume right behind it may skip. */
    fun onCreationMediaAccess(access: MediaAccess) {
        onMediaAccess(access)
        creationReadJob = libraryJob
    }

    /**
     * The resume re-read. The activity's creation already started a read for this access a
     * moment ago, and a cold start resumes before it lands: a second query would only cancel
     * the first and repeat it. Any other read still in flight began for its own reason and
     * may predate what this resume should see, so it never stands in for this one.
     */
    fun onResumeMediaAccess(access: MediaAccess) {
        val creationRead = creationReadJob
        creationReadJob = null
        val creationReading = creationRead != null && creationRead.isActive && libraryJob === creationRead
        val inFlight = _mediaAccess.value.takeIf { creationReading }
        if (LibraryReloadPolicy.resumeReadRedundant(inFlight, access)) return
        onMediaAccess(access)
    }

    fun onMediaAccess(access: MediaAccess) = onMediaAccess(access, quiet = false)

    /**
     * [quiet]: a re-read nobody on this phone asked for, so it raises no loading note over a
     * grid that is already showing the rows it may update.
     */
    private fun onMediaAccess(access: MediaAccess, quiet: Boolean) {
        mediaAccessEvaluated = true
        val load = libraryGate.begin(access)
        libraryJob?.cancel()
        libraryJob = null
        _mediaAccess.value = access
        if (access == MediaAccess.NONE) {
            // No query is run here, so the empty list that follows is not evidence about
            // this phone's storage and must not be allowed to convict the stored folder.
            libraryResolved = false
            _libraryComplete.value = null
            publishedRead = null
            publishLibrary(emptyList())
            _libraryLoading.value = false
            return
        }
        if (!quiet) _libraryLoading.value = true
        libraryJob = scope.launch {
            val read = MediaLibrary.query(appContext)
            libraryGate.runIfLatest(load) {
                // Assigned from this read, never latched: "that folder is gone" is a claim
                // about the folders published alongside it, and a read that failed partway
                // is missing exactly the rows the newest-first sort put last. The rows it
                // did get are still published — withheld is the verdict, not the library.
                val changed = LibraryReloadPolicy.worthPublishing(publishedRead, read.items, read.complete)
                libraryResolved = read.complete
                _libraryComplete.value = read.complete
                if (changed) {
                    publishedRead = PublishedRead(read.items, read.complete)
                    publishLibrary(read.items)
                }
                _libraryLoading.value = false
                libraryJob = null
                val artWalkDue = LibraryReloadPolicy.artWalkDue(
                    changed = changed,
                    settled = filmArtWalked,
                    walking = filmArtJob?.isActive == true,
                    retryAtMs = filmArtRetryAtMs,
                    nowMs = SystemClock.elapsedRealtime(),
                )
                if (artWalkDue) warmFilmArt(read.items)
            }
        }
    }
    fun refreshMediaLibrary() {
        _mediaAccess.value.takeIf { it != MediaAccess.NONE }?.let(::onMediaAccess)
    }

    /**
     * The TV's library found MediaStore moved since the last read. Gives way to a read
     * already running, which the next look covers if it began too early. False when no read
     * started.
     */
    private fun rereadLibraryQuietly(): Boolean {
        val access = _mediaAccess.value.takeIf { it != MediaAccess.NONE } ?: return false
        if (!mediaAccessEvaluated || libraryJob?.isActive == true) return false
        onMediaAccess(access, quiet = true)
        return true
    }

    /**
     * Narrow the library to one folder, or to everything when [folder] is null — which
     * is also the repair offered when the chosen folder has gone.
     *
     * A view concern and nothing more: no cast, no served file and no resume is keyed
     * on it, and the subtitle sidecar folder is a separate grant this never reads.
     */
    fun chooseLibraryFolder(folder: LibraryFolder?) {
        val choice = folder?.let { LibraryFolderChoice(LibraryFolderId.Path(it.id), it.name) }
        if (choice == libraryFolder) return
        libraryFolder = choice
        // Applied whether or not the write lands: a preference file that refused the
        // commit costs the choice at the next launch, which is not a reason to ignore
        // the tap the user just made.
        if (choice == null) libraryFolderStore.clear() else libraryFolderStore.save(choice)
        publishLibrary(_library.value.items)
    }

    /**
     * Re-deal the grid. A view concern like the folder scope, and a smaller one: nothing is
     * re-read, nothing is re-derived, and no cast, served file or resume is keyed on it.
     */
    fun chooseLibrarySort(order: LibrarySort) = librarySortPreference.select(order)

    private fun publishLibrary(items: List<MediaItem>) {
        val folders = LibraryFolders.derive(items, MediaItem::relativePath, MediaItem::bucketId)
        val folderScope = LibraryFolders.scope(libraryFolder, folders, libraryResolved)
        // A choice stored before the chooser had a tree names a MediaStore bucket and
        // nothing else. This is the one moment the phone can prove which folder that was,
        // so the record is rewritten here rather than resolved through the bucket for
        // ever — the folder the user picked may itself be a parent, which has no bucket.
        LibraryFolders.migration(libraryFolder, folderScope)?.let { migrated ->
            libraryFolder = migrated
            libraryFolderStore.save(migrated)
        }
        _library.value = LibraryView(
            items = items,
            folders = folders,
            scope = folderScope,
            scoped = LibraryFolders.scoped(items, folderScope, MediaItem::relativePath, MediaItem::bucketId),
        )
    }
    /**
     * A route the viewer chose.
     *
     * Every navigation a person can make goes through here because of the one face that has
     * a dial running behind it. The block window's sweep is cancelled through the pairing
     * generation and through nothing else — a route assignment leaves it in flight, and it
     * publishes its own ending over the screen that was just asked for. See
     * [blockWaitStandsDown].
     */
    private fun navigate(route: Route) {
        if (blockWaitStandsDown(_route.value, route, blockJob?.isActive == true)) invalidatePairingAttempt()
        _route.value = route
    }
    fun openConnect() { nsd.start(); _connectFromLibrary.value = true; navigate(Route.Connect) }
    fun openLibrary() { navigate(Route.Library) }
    fun openSettings() { navigate(Route.Settings) }
    fun openDetail(item: MediaItem) {
        // A sideloaded subtitle belongs to the title it was picked for. Browsing to a
        // different one drops it, but only while nothing is casting: a live cast owns
        // the served subtitle and must not lose it because the user opened Library.
        if (currentCastId == null && subtitleOwner?.uri != item.uri) {
            // Dropped before the new owner is published, which is the order startCast
            // already keeps: the selection and its owner are two flows, so a reader that
            // catches them mid-swap has to find no selection rather than the previous
            // film's under this film's name.
            _selectedSubtitle.value = null
            subtitleOwner = item
            recallSubtitle(item)
        }
        navigate(Route.Detail(item))
    }

    /**
     * Put back the subtitle this film was last watched with, while the sheet is being read.
     *
     * The half of the recall that costs nothing: the copy is proven on disk while the user
     * is still looking at the sheet, so a film opened with nothing casting reaches the
     * Flick button already carrying its cues. It deliberately does not run while a cast is
     * live, because that cast owns the selection — which is why [recalledSubtitleFor]
     * exists to answer for the film that is about to replace it.
     *
     * The record is read WITHOUT waiting, for the audio delay's reason: the store starts
     * reading at launch and fails open to Ready, and a recall that lost a race with the
     * disk on one launch is a subtitle the viewer re-attaches in one tap — while holding
     * a screen transition for a decoration is a stutter they see every time.
     */
    private fun recallSubtitle(item: MediaItem) {
        subtitleRecallJob?.cancel()
        val fingerprint = PlaybackMediaFingerprint.of(item)
        val record = rememberedSubtitle(subtitleMemoryStore.state.value, fingerprint) ?: return
        subtitleRecallJob = scope.launch {
            val uri = subtitleMemoryStore.recall(fingerprint, record) ?: return@launch
            // The film may have been navigated away from, or a cast started, while the
            // copy was being proven — a stale recall must never land on either.
            if (currentCastId != null || subtitleOwner?.uri != item.uri) return@launch
            if (_selectedSubtitle.value != null) return@launch
            _selectedSubtitle.value = SelectedSubtitle(uri, record.displayName, record.language, SubtitleLoads.formatOf(record.extension))
            FlickLog.i("cast", "subtitle recalled lang=${record.language ?: "unknown"}")
        }
    }

    /**
     * The subtitle [item] was last watched with, for a cast that is starting right now.
     *
     * [openDetail] cannot answer for this one. A live cast owns the served selection, so
     * browsing to another film mid-cast leaves that film's memory unread — which is the
     * ordinary way of switching films, not a corner: cast one, open Library, open the next,
     * press Flick. Without this it would be cast bare and its subtitle would only come back
     * on some later launch that happened to open its sheet first.
     *
     * The record is read from the StateFlow WITHOUT waiting, exactly as the remembered
     * audio delay in [startCast] is. What this does add to the startup path is a stat and a
     * length on an app-private file, and not the provider round-trip that rule exists to
     * keep out of it.
     */
    private suspend fun recalledSubtitleFor(
        item: MediaItem,
        castId: String,
        generation: Long,
    ): SelectedSubtitle? {
        val fingerprint = PlaybackMediaFingerprint.of(item)
        val record = rememberedSubtitle(subtitleMemoryStore.state.value, fingerprint) ?: return null
        val uri = subtitleMemoryStore.recall(fingerprint, record) ?: return null
        // The cast may have been superseded while the copy was being proven, and a stale
        // recall must land on neither the file being served nor the selection the sheet
        // shows — including one the viewer picked themselves in the meantime.
        if (!castGate.isCurrent(castId, generation) || currentCastId != castId) return null
        if (_selectedSubtitle.value != null) return null
        val selection = SelectedSubtitle(uri, record.displayName, record.language, SubtitleLoads.formatOf(record.extension))
        // Published as well as served: this is what the sheet names and what clearSubtitle
        // takes back off, so a recall the viewer cannot see is one they cannot refuse.
        _selectedSubtitle.value = selection
        FlickLog.i("cast", "subtitle recalled lang=${record.language ?: "unknown"}")
        return selection
    }

    /**
     * Adopt [uri] as the external subtitle for the next (or current) cast. While a
     * cast is Active this re-arms the `/s/{token}` capability and re-issues the load
     * so the TV attaches the track; the load resumes at the position the TV last
     * confirmed, so the swap costs a re-buffer and nothing else.
     */
    fun selectSubtitle(uri: Uri, displayName: String, language: String?) {
        // A pick outranks a recall that is still proving its copy on disk.
        subtitleRecallJob?.cancel()
        val selection = SelectedSubtitle(
            uri,
            ControlProtocolV2.normalizedLabel(displayName, ControlProtocolV2.SUBTITLE_LABEL_MAX)
                ?: appContext.getString(R.string.subtitle_label_generic),
            ControlProtocolV2.languageTag(language),
            SubtitleLoads.formatOf(displayName),
        )
        // The sheet names the casting item as what it is matching against, so that is
        // the title this pick belongs to; openDetail cannot bind it while a cast owns
        // the selection.
        _castingItem.value?.let { subtitleOwner = it }
        _selectedSubtitle.value = selection
        // Neither the URI nor the file name is ever logged: a subtitle path names the
        // film and the user's storage layout.
        FlickLog.i("cast", "subtitle selected lang=${selection.language ?: "unknown"}")
        retargetSubtitle(selection)
        rememberSubtitle(uri, displayName, selection)
    }

    /**
     * Keep a copy of this pick so the film can be opened with it again.
     *
     * [uri] is handed to the serving path above untouched and this copies it a second
     * time, rather than the two sharing one file. The working path carries a 4K
     * direct-play and it already reads a source both the picker and OpenSubtitles proved
     * readable; making it depend on a copy that could still be running would put an IO
     * step this feature owns in front of the one thing the app exists to do.
     *
     * The extension comes from the RAW name and not from the stored label: the label went
     * through `normalizedLabel`, which truncates, and a name long enough to lose its
     * extension there would be remembered as a file Media3 cannot parse.
     */
    private fun rememberSubtitle(uri: Uri, displayName: String, selection: SelectedSubtitle) {
        val owner = subtitleOwner ?: return
        val extension = SubtitleFiles.extensionOf(displayName)
            ?.takeIf { it in SubtitleFiles.SubtitleExtensions } ?: return
        // Launched and not held: the store serialises its own mutations in call order, and
        // cancelling one from here is what would let a later removal overtake it. The write
        // waits on the copy — a copy that fails writes no record — and neither outcome is
        // ever visible to the film being served.
        scope.launch {
            subtitleMemoryStore.remember(
                fingerprint = PlaybackMediaFingerprint.of(owner),
                source = uri,
                displayName = selection.displayName,
                language = selection.language,
                extension = extension,
            )
        }
    }

    /** The cast being served, with the video token its URL carries; null when none is. */
    private fun tvSubtitleCast(): Pair<TvSubtitleCast, MediaItem>? {
        val castId = currentCastId ?: return null
        val item = _castingItem.value ?: return null
        val server = ServerStateHolder.state.value
        if (server.status != ServerStatus.RUNNING || server.castId != castId) return null
        val token = server.token ?: return null
        return TvSubtitleCast(castId, token, item.uri.toString(), item.name, item.sizeBytes) to item
    }

    /** A TV pick, adopted exactly as a tap on the phone sheet is, while its cast still runs. */
    private fun adoptTvSubtitle(cast: TvSubtitleCast, ready: SubtitleFetchOutcome.Ready): Boolean {
        if (tvSubtitleCast()?.first != cast) return false
        selectSubtitle(ready.uri, ready.displayName, ready.language)
        return true
    }

    /** Drop the external subtitle and revoke its token so the old `/s/{token}` 404s. */
    fun clearSubtitle() {
        subtitleRecallJob?.cancel()
        if (_selectedSubtitle.value == null) return
        _selectedSubtitle.value = null
        FlickLog.i("cast", "subtitle cleared")
        retargetSubtitle(null)
        forgetSubtitle()
    }

    /**
     * Detaching is the audio delay's in-sync: the absence of a record, not a record of
     * an absence. A viewer who takes the subtitle off is saying do not bring it back.
     *
     * Only this path forgets. [openDetail] and [startCast] drop `_selectedSubtitle` by
     * direct assignment rather than through [clearSubtitle], which is exactly why browsing
     * to another film — or casting one that owns no selection — leaves the memory alone.
     */
    private fun forgetSubtitle() {
        val owner = subtitleOwner ?: return
        scope.launch { subtitleMemoryStore.forget(PlaybackMediaFingerprint.of(owner)) }
    }

    private fun retargetSubtitle(selection: SelectedSubtitle?) {
        val castId = currentCastId ?: return
        if (_castingItem.value == null) return
        // Only a cast that already reached Active has a load to re-issue; a startup
        // still in flight picks the selection up from startCast instead.
        if (_castStart.value !is CastStartState.Active) return
        subtitleJob?.cancel()
        subtitleJob = scope.launch {
            val before = SubtitleServingState.revision()
            CastServerService.setSubtitle(appContext, castId, selection?.uri)
            val served = withTimeoutOrNull(SUBTITLE_RETARGET_MS) {
                SubtitleServingState.state.first { it != null && it.castId == castId && it.revision > before }
            }
            if (currentCastId != castId || _castStart.value !is CastStartState.Active) return@launch
            val server = ServerStateHolder.state.value
            val videoUrl = server.videoUrl?.takeIf { server.castId == castId } ?: return@launch
            // A retarget that never landed leaves the load with no subtitle rather than
            // a URL that would 404 on the TV; the video is never at risk either way.
            val subUrl = subtitleUrlFor(videoUrl, served?.url)
            control.armLoadSubtitle(castId, subUrl, selection?.displayName, selection?.language)
            // Armed and not sent while the link is being put back: a load with no socket
            // would only reset the clock on screen. The reattach re-sends it once it lands.
            if (reattachCastId == castId) {
                subtitleOwedCastId = castId
                recordSubtitleSend(selection, subUrl, served?.url != null, owed = true)
                return@launch
            }
            if (control.connection.value != ConnectionStatus.CONNECTED) {
                recordSubtitleSend(selection, subUrl, served?.url != null, notConnected = true)
                return@launch
            }
            recordSubtitleSend(selection, subUrl, served?.url != null)
            reloadArmedSubtitle(castId)
        }
    }

    /** Re-issue the live cast's own load so the subtitle armed for it reaches the TV. */
    private fun reloadArmedSubtitle(castId: String) {
        val item = _castingItem.value ?: return
        val server = ServerStateHolder.state.value
        val videoUrl = server.videoUrl?.takeIf { server.castId == castId } ?: return
        val title = ControlProtocolV2.normalizedLabel(displayedVideoName(item.name), 200)
            ?: appContext.getString(R.string.media_title_generic)
        // MediaStore's duration and the container's can disagree by a frame, so near
        // the end of a film the TV-confirmed position can exceed the value that goes
        // on the wire as durationMs. The receiver answers startMs > durationMs by
        // closing the control socket, which would cost the user the whole cast.
        val resumeMs = session.state.value.confirmedMs.coerceAtLeast(0L)
            .let { if (item.durationMs > 0L) it.coerceAtMost(item.durationMs) else it }
        linkMonitor.onReload()
        if (session.loadMedia(castId, videoUrl, title, item.durationMs, resumeMs)) tvLibrary.onLoadMedia(castId, item)
    }

    /**
     * `subtitle_load` step `send`: [subUrl] is what the load carries, null when the subtitle
     * never got a servable URL. Taking a subtitle off is not a send.
     */
    private fun recordSubtitleSend(
        selection: SelectedSubtitle?,
        subUrl: String?,
        served: Boolean,
        withFilm: Boolean = false,
        owed: Boolean = false,
        notConnected: Boolean = false,
    ) {
        selection ?: return
        val outcome = SubtitleLoads.sendOutcome(subUrl != null, served, owed, notConnected)
        SubtitleLoads.record(
            source = SubtitleLoads.sourceOf(selection.uri, cacheDirPath),
            step = SubtitleLoads.SEND,
            format = selection.format ?: SubtitleLoads.formatOf(selection.displayName),
            result = outcome.first,
            cause = outcome.second,
            "language" to SubtitleLoads.languageToken(selection.language),
            "with_film" to withFilm,
        )
    }

    /** The subtitle URL is only ever emitted when it shares the media URL's origin. */
    private fun subtitleUrlFor(videoUrl: String, subUrl: String?): String? {
        if (subUrl == null) return null
        if (ControlProtocolV2.sameHttpOrigin(videoUrl, subUrl)) return subUrl
        FlickLog.w("cast", "subtitle dropped reason=origin")
        return null
    }
    fun back() {
        when (SenderNavigationPolicy.backDisposition(_route.value, _connectFromLibrary.value)) {
            BackDisposition.SYSTEM -> Unit
            BackDisposition.CANCEL_CAST -> cancelCast()
            BackDisposition.CLOSE_PAIRING -> {
                cancelPairing()
                _route.value = Route.Library
            }
            BackDisposition.SHOW_LIBRARY -> navigate(Route.Library)
        }
    }
    fun minimizeNowPlaying() {
        if (_route.value == Route.NowPlaying && canRestoreNowPlaying()) _route.value = Route.Library
    }
    fun restoreNowPlaying() {
        if (canRestoreNowPlaying()) _route.value = Route.NowPlaying
    }
    fun toggleQualitySheet(show: Boolean) {
        _showQualitySheet.value = show
        if (show) {
            _showDiagnostics.value = false
            _showSupportSheet.value = false
        }
    }
    fun toggleDiagnostics(show: Boolean) {
        _showDiagnostics.value = show
        if (show) {
            _showQualitySheet.value = false
            _showSupportSheet.value = false
        }
    }
    fun toggleSupportSheet(show: Boolean) {
        _showSupportSheet.value = show
        if (show) {
            _showQualitySheet.value = false
            _showDiagnostics.value = false
            dismissSupportInvitation()
        }
    }
    fun dismissSupportInvitation() { _showSupportInvitation.value = false }

    /**
     * A launch this app did not read itself — a deep link from any installed app, or a
     * browser hand-off. [IncomingPairEvent] has no field a code could arrive in, which is
     * how this ingress stays incapable of auto-pairing: whatever a v4 QR carried, the
     * endpoint is a prefill and the user still types the digits off the TV.
     */
    fun acceptPairLaunch(event: IncomingPairEvent) =
        applyPairLaunch(event.eventId, event.result, code = null)

    /**
     * The in-app scanner's ingress, and the only one that may arrive holding a code: the
     * camera is in this process, so the payload came off a QR that was in front of the
     * user rather than out of an Intent any app on the phone can fire.
     */
    fun acceptScannedPair(eventId: Long, scanned: ScannedPairLaunch) =
        applyPairLaunch(eventId, scanned.result, scanned.code)

    private fun applyPairLaunch(eventId: Long, result: PairLaunchParseResult, code: String?) {
        invalidatePairingAttempt()
        val launch = result as? PairLaunchParseResult.Valid
        _pairError.value = if (launch != null) null else PairErrorKind.INVALID_QR
        // A code is only ever held alongside the endpoint it was printed with, so a stale
        // one cannot outlive its launch and be spent against the next TV.
        pendingPairCode = code?.takeIf { launch?.host != null && launch.port != null }
        _pendingPairLaunch.value = launch?.let {
            PendingPairLaunch(eventId, it.host, it.port, codeInHand = pendingPairCode != null)
        }
        FlickLog.i("pair", "launch result=${result.javaClass.simpleName} hasEndpoint=${launch?.host != null} hasCode=${pendingPairCode != null} eventId=$eventId")
        _pairTarget.value = null
        // invalidatePairingAttempt() is already a no-op while authenticated, so a QR
        // scanned mid-cast must not yank the user out of playback either.
        if (_route.value != Route.NowPlaying && _route.value != Route.Connecting && currentCastId == null) {
            navigate(Route.Connect)
        }
    }

    /**
     * Spend the code the scanned QR carried, against the endpoint it was printed beside.
     * The confirmation the user tapped is the authorisation, so this goes through the
     * same submission every typed pairing does rather than around it.
     *
     * A failed attempt leaves both in place: the card stays up carrying the reason, and
     * the one thing that answers "that code is no longer current" is scanning the TV
     * again — which arrives as a new launch and replaces this one wholesale.
     */
    fun confirmScannedPair(eventId: Long) {
        val launch = _pendingPairLaunch.value?.takeIf { it.eventId == eventId } ?: return
        val host = launch.host ?: return
        val port = launch.port ?: return
        val code = pendingPairCode ?: return
        submitTvDisplayedPair(eventId, host, port.toString(), code)
    }

    fun dismissPairLaunch(eventId: Long) {
        if (_pendingPairLaunch.value?.eventId == eventId) {
            invalidatePairingAttempt()
            clearPendingLaunch()
        }
    }

    /** The launch and the code it arrived with are one value; neither outlives the other. */
    private fun clearPendingLaunch() {
        pendingPairCode = null
        _pendingPairLaunch.value = null
    }

    /** Discovery is advisory until a stored key completes a proof. */
    fun selectDevice(tv: DiscoveredTv) {
        if ((tv.protocolVersion ?: 0) < ControlProtocolV2.VERSION) { _pairError.value = PairErrorKind.UPDATE_REQUIRED; _route.value = Route.Connect; return }
        val paired = store.last()?.takeIf { it.tvId == tv.tvId && !it.needsRepair }
        if (paired != null) { resume(paired, userDial = true); return }
        // The sheet's spinner follows control's state, which a quiet open or prompt resume holds at CONNECTING.
        if (silentRun?.kind?.let(LateResumeHint::accepts) == true && knockResumeJob?.isActive == true) {
            invalidatePairingAttempt()
        }
        // The tapped row is the only component that knows the TV's live control
        // endpoint; keep it so the code sheet can dial it without the user retyping.
        if (tv.tvId != null) {
            _pairTarget.value = tv; _pairError.value = null
        } else {
            _pairTarget.value = null; _pairError.value = PairErrorKind.PAIRING_REQUIRED
        }
        _route.value = Route.Connect
    }
    fun cancelPairing() {
        invalidatePairingAttempt(); clearPendingLaunch(); _pairTarget.value = null; _pairError.value = null
    }

    /**
     * Pairs with the exact TV record the user confirmed in the code sheet. Discovery is
     * re-snapshotted immediately before dialing so a receiver that rebound between the
     * tap and the typed code is still reached — but only the PORT may move. mDNS is
     * unauthenticated, so re-deriving the host from it would let a LAN advertiser that
     * claims the same service name / tvId collect a code the user authorized for a
     * different address; the confirmed host is the only one ever dialed.
     */
    fun submitDiscoveredPair(tv: DiscoveredTv, code: String) {
        val tvId = tv.tvId
        val reject = when {
            tvId == null -> "device"
            !PairLaunch.isCanonicalIpv4(tv.host) || tv.port !in 1..65535 -> "endpoint"
            !PairLaunch.isCode(code) -> "code"
            else -> null
        }
        if (reject != null || tvId == null) {
            FlickLog.w("pair", "submit rejected reason=$reject")
            // Nothing was reached because nothing was dialed. An advertised endpoint this
            // build cannot use is a fact about the address, never about the TV's presence.
            _pairError.value = when (reject) {
                "code" -> PairErrorKind.INVALID_ENTRY
                "endpoint" -> PairErrorKind.ADDRESS_UNSUPPORTED
                else -> PairErrorKind.PAIRING_REQUIRED
            }
            return
        }
        val attempt = beginPairingAttempt(); _pairError.value = null
        nsd.ensureBrowsing()
        pairingJob = scope.launch {
            val fresh = nsd.refresh(tvId)
            if (fresh != null && fresh.host != tv.host) {
                // The advertisement moved hosts under the open sheet. Re-present it at the
                // new address for an explicit second confirmation instead of dialing it.
                FlickLog.w("pair", "submit aborted reason=host_changed")
                if (pairingGate.isCurrent(attempt)) {
                    if (PairLaunch.isCanonicalIpv4(fresh.host) && fresh.port in 1..65535) _pairTarget.value = fresh
                    _pairError.value = PairErrorKind.ENDPOINT_CHANGED
                }
                return@launch
            }
            // Only a record still at the confirmed host may supply a rebound port.
            val port = fresh?.port?.takeIf { it in 1..65535 } ?: tv.port
            FlickLog.i("pair", "submit host=${tv.host} port=$port codeLen=${code.length}")
            runPairing(attempt, tv.host, port, code, liveVerified = nsd.confirmedAt(tvId, tv.host))
        }
    }

    fun submitTvDisplayedPair(
        eventId: Long,
        host: String,
        port: String,
        code: String,
        manualSubmission: Boolean = false,
    ): Long? {
        if (eventId != 0L && _pendingPairLaunch.value?.eventId != eventId) return null
        // The code itself is never logged, at any level: a 4-digit secret is trivially
        // recovered from a hash, so only its length is recorded.
        FlickLog.i("pair", "submit host=$host port=$port codeLen=${code.length}")
        val reject = when {
            !PairLaunch.isCanonicalIpv4(host) -> "host"
            !PairLaunch.isCanonicalPort(port) -> "port"
            !PairLaunch.isCode(code) -> "code"
            else -> null
        }
        if (reject != null) {
            FlickLog.w("pair", "submit rejected reason=$reject")
            _pairError.value = PairErrorKind.INVALID_ENTRY
            return null
        }
        val attempt = beginPairingAttempt()
        val manualGeneration = if (manualSubmission) beginManualPairAttempt() else null
        _pairError.value = null
        pairingJob = scope.launch { runPairing(attempt, host, port.toInt(), code, manualGeneration) }
        return manualGeneration
    }

    private suspend fun runPairing(
        attempt: Long,
        host: String,
        port: Int,
        code: String,
        manualGeneration: Long? = null,
        liveVerified: Boolean = true,
    ) {
        val legacyAtExactHost = store.legacyForHost(host)
        // Live by default: an address a person is reading from the TV's own screen as they
        // spend it is no memory of where the TV used to be. An advertisement is live only
        // once resolved since discovery last stopped ([NsdDiscovery.confirmedAt]).
        dialedHost = DialedHost(host, liveVerified)
        val sameSubnet = sameSubnetAs(dialedHost) == true
        val first = control.pair(host, port, deviceLabel, code)
        // Refused before a single byte of the code left the phone is the dead-port
        // fingerprint of a receiver that rebound. Retry the SAME host only — a rogue
        // advertiser must never be able to redirect a first pair to another address.
        val result = if (first is ControlClient.Result.Unreachable && !first.pairCodeSent) {
            retryAtSameHost(host, port, code) ?: first
        } else first
        FlickLog.i("pair", "result=${result.javaClass.simpleName}")
        if (!pairingGate.isCurrent(attempt)) return
        when (result) {
            is ControlClient.Result.Paired -> {
                persistPaired(result.key, result.endpoint, host, result.endpoint.port, legacyAtExactHost?.host)?.let { pairing ->
                    _connectedTv.value = PairedTv(pairing.name, host, pairing.port, pairing.tvId)
                    _connectedTv.value?.let(::seedEchoTrust)
                    clearPendingLaunch(); _pairTarget.value = null; _route.value = Route.Library
                }
                finishManualPairAttempt(manualGeneration)
            }
            is ControlClient.Result.PairedBusy -> {
                val pairing = persistPaired(result.key, result.endpoint, host, result.endpoint.port, legacyAtExactHost?.host)
                if (pairing != null) {
                    _connectedTv.value = PairedTv(pairing.name, host, pairing.port, pairing.tvId)
                    _connectedTv.value?.let(::seedEchoTrust)
                    clearPendingLaunch(); _pairTarget.value = null
                    if (PairResultPolicy.clearCode(result)) clearEnteredCode()
                    publishBusyFailure()
                }
                finishManualPairAttempt(manualGeneration)
            }
            is ControlClient.Result.Denied -> {
                if (PairResultPolicy.clearCode(result)) clearEnteredCode()
                applyDenied(result.reason)
                finishManualPairAttempt(manualGeneration)
            }
            ControlClient.Result.UpdateRequired -> {
                _pairError.value = PairErrorKind.UPDATE_REQUIRED
                finishManualPairAttempt(manualGeneration)
            }
            is ControlClient.Result.Unreachable,
            is ControlClient.Result.TimedOut,
            is ControlClient.Result.RejectedByTv,
            is ControlClient.Result.ProtocolError,
            -> {
                if (PairResultPolicy.clearCode(result)) clearEnteredCode()
                _pairError.value = pairErrorFor(result, sameSubnet, offNetwork())
                finishManualPairAttempt(manualGeneration)
            }
            ControlClient.Result.Busy -> {
                if (PairResultPolicy.clearCode(result)) clearEnteredCode()
                publishBusyFailure()
                finishManualPairAttempt(manualGeneration)
            }
            else -> {
                _pairError.value = PairErrorKind.INVALID_ENTRY
                finishManualPairAttempt(manualGeneration)
            }
        }
    }

    /**
     * Same-host-only rebind sweep, bounded in both candidate count and wall time.
     *
     * The budget gates STARTING another candidate rather than wrapping the whole sweep,
     * and the difference is load-bearing now that a first pair can stop on a person: a
     * candidate that reached the receiver is no longer a search, it is the attempt, and
     * an enclosing wall clock would cancel it mid-confirmation and report the TV as
     * unreachable while its own screen was still asking about this phone. Each candidate
     * carries its own six-second dial bound inside `ControlClient.open`, so the sweep
     * stays bounded either way — it just no longer cuts across an attempt that landed.
     */
    private suspend fun retryAtSameHost(host: String, typedPort: Int, code: String): ControlClient.Result? {
        val deadlineMs = System.nanoTime() / 1_000_000L + PAIR_REBIND_BUDGET_MS
        var ports = rebindPorts(host, typedPort)
        if (ports.isEmpty()) {
            nsd.ensureBrowsing()
            withTimeoutOrNull(NSD_RESNAPSHOT_MS) {
                devices.first { list -> list.any { it.host == host && it.port != typedPort } }
            }
            ports = rebindPorts(host, typedPort)
        }
        var last: ControlClient.Result? = null
        for (candidate in ports) {
            if (System.nanoTime() / 1_000_000L >= deadlineMs) break
            val outcome = control.pair(host, candidate, deviceLabel, code)
            FlickLog.i("ws", "pair candidate $host:$candidate -> ${outcome.javaClass.simpleName}")
            last = outcome
            if (outcome !is ControlClient.Result.Unreachable || outcome.pairCodeSent) return outcome
        }
        return last
    }

    private fun rebindPorts(host: String, typedPort: Int): List<Int> =
        devices.value.filter { it.host == host && it.port != typedPort && it.port in 1..65535 }
            .map { it.port }.distinct().sorted().take(MAX_PAIR_REBIND_CANDIDATES)

    private fun applyDenied(reason: String?) {
        if (reason == "busy") { publishBusyFailure(); return }
        _pairError.value = when (reason) {
            "expired" -> PairErrorKind.CODE_EXPIRED
            "surface" -> PairErrorKind.TV_SURFACE
            "locked" -> PairErrorKind.LOCKED
            "storage" -> PairErrorKind.TV_STORAGE
            "proof", "unknown" -> PairErrorKind.REPAIR_NEEDED
            // "code" and a receiver that sends no reason at all.
            else -> PairErrorKind.CODE_MISMATCH
        }
    }

    private fun resume(pairing: PairingStore.Pairing, userDial: Boolean = false, afterResume: (() -> Unit)? = null) {
        val attempt = beginPairingAttempt()
        pairingJob = scope.launch {
            var sawUntrustedFailure = false
            var sawTransportFailure = false
            // The LAST candidate's answer, not the first: the queue walks from the stored
            // endpoint outwards, so the address the phone tried most recently is the one
            // whose kernel answer the user is owed an explanation of.
            //
            // Null rather than a NO_ANSWER seed, because the seed was itself a claim: a
            // sweep whose every candidate came back DENIED for a transient reason met a TV
            // that answered, and reporting "got no answer at all" about it is the exact
            // false sentence this taxonomy exists to stop.
            var lastFault: DialFault? = null
            var sweep = 1
            var awaitedNsd = false
            var lastDialUnheard = false
            sweeps@ while (true) {
                val candidates = ResumeCandidateQueue(pairing.host, pairing.port, pairing.tvId, MAX_RESUME_CANDIDATES)
                while (true) {
                    var candidate = candidates.next(devices.value)
                    if (candidate == null && sawTransportFailure && candidates.hasCapacity() && !awaitedNsd) {
                        awaitedNsd = true
                        nsd.ensureBrowsing()
                        withTimeoutOrNull(NSD_RESNAPSHOT_MS) {
                            devices.first(candidates::hasNext)
                        }
                        candidate = candidates.next(devices.value)
                    }
                    if (candidate == null) break
                    // A record held across a discovery stop is a memory until re-confirmed.
                    dialedHost = DialedHost(candidate.host, candidate.discovered && nsd.confirmedAt(pairing.tvId, candidate.host))
                    val result = control.resume(pairing, candidate.host, candidate.port)
                    lastDialUnheard = PhoneDirectLink.provesUnheard(result)
                    FlickLog.i("ws", "resume candidate ${candidate.host}:${candidate.port} -> ${result.javaClass.simpleName}")
                    when (result) {
                        is ControlClient.Result.Resumed -> if (pairingGate.isCurrent(attempt)) {
                            if (!PairingPersistence.commit { store.commitVerifiedEndpoint(pairing.tvId, result.endpoint.tv, candidate.host, candidate.port) }) {
                                control.close()
                                // The dial succeeded end to end and a write to this phone
                                // failed. `persistPaired` has said so honestly for years; this
                                // path used to report the TV as unreachable instead.
                                failPendingResume(
                                    "pairing_store_failed",
                                    pairError = PairErrorKind.LOCAL_STORAGE,
                                )
                                return@launch
                            }
                            _connectedTv.value = PairedTv(result.endpoint.tv, candidate.host, candidate.port, pairing.tvId)
                            _connectedTv.value?.let(::seedEchoTrust)
                            IncidentJournal.record("redial", "outcome" to "resumed", "sweep" to sweep)
                            _route.value = Route.Library
                            afterResume?.invoke()
                            return@launch
                        }
                        ControlClient.Result.Busy -> if (pairingGate.isCurrent(attempt)) { publishBusyFailure(); return@launch }
                        // A policy close is not proof the stored key is bad; only a
                        // credential-shaped denial may cost the pairing its trust.
                        is ControlClient.Result.Denied ->
                            if (result.reason in TRANSIENT_DENIALS) sawTransportFailure = true else sawUntrustedFailure = true
                        is ControlClient.Result.ProtocolError -> sawUntrustedFailure = true
                        is ControlClient.Result.Unreachable -> {
                            lastFault = result.fault
                            sawTransportFailure = true
                        }
                        is ControlClient.Result.TimedOut -> {
                            lastFault = result.fault
                            sawTransportFailure = true
                        }
                        is ControlClient.Result.RejectedByTv -> {
                            lastFault = DialFault.REJECTED
                            sawTransportFailure = true
                        }
                        else -> sawUntrustedFailure = true
                    }
                    if (!pairingGate.isCurrent(attempt)) return@launch
                }
                if (sawUntrustedFailure || !sawTransportFailure) break@sweeps
                val onWifi = com.flick.sender.NetworkUtils.getWifiLinkInfo(appContext) != null
                if (!ResumeRetryPolicy.sweepsAgain(sweep, userDial, onWifi)) break@sweeps
                if (lastDialUnheard) dialedHost?.let { releaseDirectLink(it.host, "dial_unanswered") }
                sweep++
                FlickLog.i("ws", "resume sweep=$sweep after fault=${lastFault?.name?.lowercase() ?: "denied"}")
                delay(ResumeRetryPolicy.RETRY_DELAY_MS)
                if (!pairingGate.isCurrent(attempt)) return@launch
                sawTransportFailure = false
                lastFault = null
            }
            if (pairingGate.isCurrent(attempt)) {
                // A single spoofed/expired candidate must not poison a durable pairing.
                if (sawUntrustedFailure) {
                    FlickLog.w("pair", "marked needs_repair tvId=${pairing.tvId}")
                    store.markNeedsRepair(pairing.tvId)
                    // The user typed no code here, so "that code didn't match" names a
                    // field they never filled in. `markNeedsRepair` on the line above is
                    // the app stating this same diagnosis to itself.
                    _pairError.value = PairErrorKind.REPAIR_NEEDED
                    _route.value = Route.Connect
                    endStartupDial()
                } else if (sawTransportFailure) {
                    val fault = lastFault
                    // Asked before the face composes and only where the answer changes it:
                    // the router may be named for EHOSTUNREACH only against a TV that
                    // answered a resolve in this same pass. See [dialPlacesTv].
                    // The window weighs the same answer, for the same reason: at socket
                    // level a router that will not forward and a TV that has gone are one
                    // errno apiece and the same one. See [ControlRecoveryPolicy.waitsOn].
                    if (fault == DialFault.NO_ROUTE) nsd.ensureBrowsing()
                    val advertised = fault == DialFault.NO_ROUTE && nsd.advertisedNow(pairing.tvId)
                    if (!pairingGate.isCurrent(attempt)) return@launch
                    // The re-resolve just confirmed a record the dial could only remember;
                    // the copy `failPendingResume` freezes must weigh that proof.
                    if (advertised) {
                        dialedHost = dialedHost?.let { it.copy(liveVerified = it.liveVerified || nsd.confirmedAt(pairing.tvId, it.host)) }
                    }
                    // Read before `failPendingResume`, which moves it into the retry slot.
                    val queued = pendingCast
                    if (fault != null) {
                        failPendingResume(
                            controlFaultCode(fault, offNetwork()),
                            fault,
                            placesTv = dialPlacesTv(fault, advertised),
                        )
                    } else {
                        // Nothing but transient denials: every candidate ANSWERED, and
                        // said why. That is the same fact the post-upgrade close carries.
                        failPendingResume("control_rejected", DialFault.REJECTED)
                    }
                    considerBlockWait(fault, advertised, queued)
                }
            }
        }
    }

    /**
     * The stale name a rename on the TV leaves on every surface that names the receiver —
     * the library pill, the detail CTA, the media notification, the error copy — because
     * [_connectedTv] is written only where a proof lands and nothing re-proves an idle link.
     *
     * Acting on the advertisement is a re-handshake and NOT a name change: the name that
     * arrives is the one the receiver signed, which is why an unauthenticated cue can
     * safely drive it.
     */
    private fun considerTvNameRefresh(discovered: List<DiscoveredTv>) {
        val shown = _connectedTv.value ?: return
        // Read before the gate, so a record that could not be resumed at all never spends
        // the single hint this advertised name gets.
        val pairing = store.get(shown.tvId)?.takeIf { !it.needsRepair } ?: return
        if (!tvNameRefreshGate.refreshes(pairing.tvId, shown.name, idleForNameRefresh(), discovered)) return
        FlickLog.i("nsd", "tv name refresh tvId=${pairing.tvId}")
        refreshTvName(pairing)
    }

    /**
     * Whether a re-handshake would cost this phone nothing it is in the middle of. A resume
     * closes the control session before it dials, so a live cast, a cast queued behind a
     * dial, a pairing already running and a code sheet waiting on the receiver each outrank
     * a cosmetic name.
     *
     * The routes that outrank it are [routeIdleForNameRefresh]'s, and not one of them is in
     * flight: a phone that buzzes at nobody, and a wait this refresh would silently end, are
     * both worse than the stale name this exists to correct.
     */
    private fun idleForNameRefresh(): Boolean =
        currentCastId == null && pendingCast == null && pairingJob?.isActive != true &&
            _pairTarget.value == null && _pendingPairLaunch.value == null &&
            routeIdleForNameRefresh(_route.value)

    /**
     * Re-proves the pairing at the endpoint this phone last authenticated at, and takes the
     * name out of the answer.
     *
     * That endpoint alone, rather than [ResumeCandidates]' sweep: nothing but an
     * unauthenticated advertisement asked for this, so it may not choose which address the
     * phone dials. A LAN advertiser claiming the paired id can then cost at most one
     * re-handshake with the TV this phone already trusts, and can never redirect it.
     *
     * Every failure is silent for the same reason. A resume the user asked for may mark the
     * pairing for repair, raise an error face and move the route; a refresh nobody asked for
     * may do none of those — breaking a working pairing on an unauthenticated cue would be
     * a far worse bug than the stale name it set out to fix.
     */
    private fun refreshTvName(pairing: PairingStore.Pairing) {
        val attempt = beginPairingAttempt()
        _connectSilent.value = true
        pairingJob = scope.launch {
            val endpoint = (control.resume(pairing) as? ControlClient.Result.Resumed)?.endpoint
            if (endpoint == null || !pairingGate.isCurrent(attempt)) return@launch
            val committed = PairingPersistence.commit {
                store.commitVerifiedEndpoint(pairing.tvId, endpoint.tv, pairing.host, pairing.port)
            }
            if (!committed) return@launch
            _connectedTv.value = PairedTv(endpoint.tv, pairing.host, pairing.port, pairing.tvId)
            _connectedTv.value?.let(::seedEchoTrust)
            publishTransport()
        }
    }

    /**
     * Delegated rather than spelt out here: the library tile's progress line resolves
     * through the same rule, and the two must be one decision. See [resumePositionMs].
     */
    internal fun resumePosition(item: MediaItem, state: PlaybackProgressState): Long? =
        resumePositionMs(state, PlaybackMediaFingerprint.of(item), item.durationMs)

    fun flickToTv(item: MediaItem) {
        if (castHeldForTvUpdate()) return
        val tappedAtMs = SystemClock.elapsedRealtime()
        progressResolutionJob?.cancel()
        when (val progress = playbackProgress.value) {
            PlaybackProgressState.Loading -> {
                progressResolutionJob = scope.launch {
                    val ready = playbackProgress.first { it is PlaybackProgressState.Ready }
                    progressResolutionJob = null
                    beginUserCast(CastRequest(item, resumePosition(item, ready) ?: 0L), tappedAtMs)
                }
            }
            is PlaybackProgressState.Ready ->
                beginUserCast(CastRequest(item, resumePosition(item, progress) ?: 0L), tappedAtMs)
        }
    }

    fun startOver(item: MediaItem) {
        if (castHeldForTvUpdate()) return
        progressResolutionJob?.cancel()
        progressResolutionJob = null
        beginUserCast(CastRequest(item, 0L, startOver = true))
    }

    /**
     * A cast the user asked for, which is what separates this from the re-cast
     * [onControlLost] performs: a viewing they started themselves is a fresh run, and the
     * recovery budget the previous one may have spent is not theirs to inherit.
     */
    private fun beginUserCast(request: CastRequest, tappedAtMs: Long = SystemClock.elapsedRealtime()) {
        // Including the window that was waiting a block out on the viewer's behalf: they
        // are here, they have chosen, and a second cast arriving behind theirs is the one
        // thing that window may never do.
        endBlockWait()
        controlRecoveries = 0
        lastControlRecoveryAtMs = 0L
        reattachStartsMs.clear()
        lastReattachAtMs = 0L
        startupRetries = 0
        startupRetrying = null
        _startupRetryItem.value = null
        userDialing = true
        flickToTv(request.copy(tappedAtMs = tappedAtMs))
        userDialing = false
    }

    private fun flickToTv(request: CastRequest) {
        val tv = _connectedTv.value ?: run {
            // Bounced to Connect with nothing said. The Connect screen already draws
            // PairErrorCard from this flow, so naming the reason is one assignment.
            _pairError.value = PairErrorKind.PAIRING_REQUIRED
            endStartupDial()
            openConnect()
            return
        }
        // One check answers for every tap made while it runs. The latest request is the one
        // cast, and a second ping behind the first would spend budget the receiver closes
        // the socket over.
        if (castProbeRunning()) {
            pendingCast = request
            return
        }
        val line = control.line()
        if (control.authenticatedEndpoint() == null || line == null) {
            val pairing = store.get(tv.tvId)
            if (pairing == null || pairing.needsRepair) {
                _pairError.value =
                    if (pairing == null) PairErrorKind.PAIRING_REQUIRED else PairErrorKind.REPAIR_NEEDED
                endStartupDial()
                openConnect()
                return
            }
            pendingCast = request
            resume(pairing, userDial = userDialing) { pendingCast?.takeIf { control.authenticatedEndpoint() != null }?.let(::startCast) }
            return
        }
        // A live cast's own state feed has already answered for the socket, so replacing a
        // film costs nothing it did not cost before.
        if (control.heardRecently(line)) {
            startCast(request)
            return
        }
        confirmThenCast(line, request)
    }

    /**
     * Ask [line] whether anything still answers before a cast is trusted to it.
     *
     * A TV whose app was backed out of keeps this socket open, and once the platform
     * freezes or kills that app nothing reads it; a load handed to it is queued and never
     * delivered, and the cast used to fail two seconds later as a startup timeout — every
     * retry on the same dead socket until the ping watchdog noticed, up to 45 s on.
     *
     * The check runs as a pairing attempt with the cast queued behind it, exactly as a
     * resume does, so Cancel and every other dial reach it through the same invalidation.
     * A dead verdict hangs the line up and re-enters [flickToTv], which then takes the
     * resume path with the pairing checks it has always made. Any live cast is ended here
     * first: it is being replaced, and the teardown of its socket must not be read as a
     * loss to recover from.
     */
    private fun confirmThenCast(line: ControlClient.Line, request: CastRequest) {
        pendingCast = request
        val attempt = beginPairingAttempt()
        castProbeAttempt = attempt
        // Assigned before it runs: the dispatcher is immediate, so a verdict that needs no
        // wait would otherwise re-enter the resume below and have its pairingJob overwritten
        // by this one on the way out.
        val userDial = userDialing
        val probe = scope.launch(start = CoroutineStart.LAZY) {
            val verdict = control.confirmAlive(line)
            if (!pairingGate.isCurrent(attempt)) return@launch
            castProbeAttempt = null
            val queued = pendingCast ?: return@launch
            val held = control.line() === line
            if (verdict != Liveness.DEAD && held) {
                startCast(queued)
                return@launch
            }
            FlickLog.w("cast", "control line unusable before cast verdict=${verdict.name.lowercase()} held=$held redial=true")
            if (line.pongTimedOut) _connectedTv.value?.let { releaseDirectLink(it.host, "ping_unanswered") }
            pendingCast = null
            currentCastId?.let { live ->
                castSummary.outcome(live, CastSummaryRecorder.SUPERSEDED)
                castJob?.cancel()
                cleanup(live, stopRemoteIfLoaded = false)
            }
            control.retire(line)
            userDialing = userDial
            flickToTv(queued)
            userDialing = false
        }
        pairingJob = probe
        probe.start()
    }

    /**
     * A ping that must cross both directions. Released only for a pong that timed out on
     * a line still open, and not if [ready] landed meanwhile: either of those means the
     * TV did hear this phone.
     */
    private suspend fun probeDirectLink(line: ControlClient.Line?, ready: CompletableDeferred<*>?, reason: String) {
        val held = line ?: return
        val host = _connectedTv.value?.host ?: return
        control.confirmAlive(held, roundTrip = true)
        if (held.pongTimedOut && ready?.isCompleted != true) releaseDirectLink(host, reason)
    }

    /**
     * Round-trip checks for as long as [castId] plays. The phone's driver can set a direct
     * link up after the film has started, and a setup the TV never finished leaves every
     * frame from this phone lost while the film plays on from the TV's buffer — controls
     * dead, and the cast lost once the buffer or the receiver's grace runs out. Frames from
     * the TV keep arriving through the AP throughout, so only a ping it must answer shows it.
     *
     * A late pong is not proof: the receiver reads pings on the same loop that blocks up to
     * 4 s adopting a mid-film `loadMedia` (a subtitle swap, a reattach reload). So one ping
     * must stay unanswered for [DirectLinkWatchPolicy.UNANSWERED_PROOF_MS], and a second
     * ping is never sent behind it — pings stay one at a time for the receiver's PingGate.
     */
    private fun watchDirectLink(castId: String) {
        directLinkWatch?.cancel()
        directLinkWatch = scope.launch {
            delay(DirectLinkWatchPolicy.FIRST_CHECK_MS)
            // The ping this watch already held once for sparse echoes; never twice.
            var sparseHeldFor: ControlClient.OutstandingPing? = null
            var recheck = false
            while (currentCastId == castId) {
                // A rested cast's stamps are elapsedRealtime, which a sleeping CPU makes look overdue.
                if (CastRestBridge.awaitAwake()) {
                    recheck = false
                    sparseHeldFor = null
                    continue
                }
                var verdict: DirectLinkWatchPolicy.Verdict? = null
                val line = control.line()
                val host = _connectedTv.value?.host
                if (recheck && (line == null || line.outstanding !== sparseHeldFor)) {
                    // The held ping was answered or its line went: the next ping keeps the
                    // period the watch always kept.
                    recheck = false
                    delay(DirectLinkWatchPolicy.PERIOD_MS - DirectLinkWatchPolicy.SPARSE_RECHECK_MS)
                    continue
                }
                if (line != null && host != null) {
                    control.confirmAlive(line, roundTrip = true)
                    val ping = line.outstanding
                    if (line.pongTimedOut && ping != null && ping !== directLinkReleasedFor) {
                        CastRestBridge.activity(WakeReason.LINK, SystemClock.elapsedRealtime())
                        // From here the overdue ping holds the echo watch at the fast cadence,
                        // so the proof below is weighed on echoes at the usual density.
                        echoCadence?.wake(SystemClock.elapsedRealtime())
                        val waitedMs = SystemClock.elapsedRealtime() - ping.sentAtMs
                        delay((DirectLinkWatchPolicy.UNANSWERED_PROOF_MS - waitedMs).coerceAtLeast(0L))
                        // Marked only once released: a release the dedupe refused, or one held back
                        // by an echo answered after the ping was sent, is weighed again for the
                        // same ping next period, since no second ping goes out behind it.
                        val current = currentCastId == castId && control.line() === line && line.outstanding === ping
                        if (current) {
                            val cadence = echoCadence
                            val nowMs = SystemClock.elapsedRealtime()
                            val decided = DirectLinkWatchPolicy.verdict(
                                pingSentAtMs = ping.sentAtMs,
                                lastEchoAnsweredAtMs = lastEchoAnsweredAtMs,
                                echoSparse = cadence != null &&
                                    DirectLinkWatchPolicy.echoProofSparse(cadence.slow, cadence.slowEndedAtMs, nowMs),
                                echoCanRelease = cadence?.canRelease == true,
                                sparseHeldAlready = sparseHeldFor === ping,
                                nowMs = nowMs,
                            )
                            verdict = decided
                            when (decided) {
                                DirectLinkWatchPolicy.Verdict.HOLD_SPARSE -> {
                                    sparseHeldFor = ping
                                    cadence?.wake(nowMs)
                                    if (echoSkippedFor !== ping) {
                                        echoSkippedFor = ping
                                        FlickLog.i("lan", "tdls teardown held reason=cast_unanswered echo=sparse")
                                        IncidentJournal.record("link_release_held", "reason" to "cast_unanswered", "echo" to "sparse")
                                    }
                                }
                                DirectLinkWatchPolicy.Verdict.HOLD_ECHO -> if (echoSkippedFor !== ping) {
                                    echoSkippedFor = ping
                                    FlickLog.i("lan", "tdls teardown held reason=cast_unanswered")
                                    IncidentJournal.record("link_release_held", "reason" to "cast_unanswered")
                                }
                                DirectLinkWatchPolicy.Verdict.RELEASE ->
                                    if (releaseDirectLink(host, "cast_unanswered")) directLinkReleasedFor = ping
                            }
                        }
                    }
                }
                recheck = verdict == DirectLinkWatchPolicy.Verdict.HOLD_SPARSE
                delay(DirectLinkWatchPolicy.nextCheckMs(verdict))
            }
        }
    }

    /**
     * Network echoes to the TV for as long as [castId] lasts, from its load on: a one-sided
     * link released on four missed echoes rather than on a ping left unanswered for six
     * seconds. See [DirectLinkEchoPolicy]; the ping paths above stay the actors for a TV
     * that does not answer echoes.
     *
     * Probed every second, except on a film settled in pause ([DirectLinkEchoCadence]):
     * there the wait is cut short by the phase leaving pause, by any command this phone
     * sends, and by the ping watch asking for dense echoes ([EchoCadenceState.wake]).
     */
    private fun watchEcho(castId: String) {
        echoWatch?.cancel()
        val tvId = _connectedTv.value?.tvId ?: return
        val policy = DirectLinkEchoPolicy()
        val mode = ChangeLatch<EchoMode>()
        val cadence = EchoCadenceState()
        echoCadence = cadence
        echoWatch = scope.launch {
            // Remembers the probe's Wi-Fi network for as long as this watch runs.
            val networks = WifiEchoProbe.watchNetworks(appContext)
            var idleSinceMs = 0L
            val idleWatch = launch {
                session.state.collect { state ->
                    if (!DirectLinkEchoCadence.idlePhase(state.phase)) {
                        idleSinceMs = 0L
                        if (cadence.slow) cadence.interrupt.trySend(Unit)
                    } else if (idleSinceMs == 0L) {
                        idleSinceMs = SystemClock.elapsedRealtime()
                    }
                }
            }
            // A command the TV never hears changes no phase: the phone-held one-sided fault
            // leaves the film paused on the TV with this phone's controls dead.
            val commandWatch = launch {
                control.commandAttemptAtMs.collect { atMs -> if (atMs > 0L) cadence.wake(atMs) }
            }
            try {
                while (currentCastId == castId) {
                    if (CastRestBridge.resting.value) {
                        cadence.switchTo(true, SystemClock.elapsedRealtime())
                        CastRestBridge.awaitAwake()
                        policy.onRestEnded()
                        cadence.switchTo(false, SystemClock.elapsedRealtime())
                        if (currentCastId != castId) return@launch
                    }
                    val startedAtMs = SystemClock.elapsedRealtime()
                    val host = _connectedTv.value?.takeIf { it.tvId == tvId }?.host ?: return@launch
                    val probe = echoProbe(host, servingState(castId)?.lanIp)
                    val outcome = probe.outcome
                    if (currentCastId != castId) return@launch
                    if (mode.changed(probe.mode)) {
                        FlickLog.i("lan", "echo mode=${probe.mode.journalName}")
                        IncidentJournal.record("echo_mode", "mode" to probe.mode.journalName)
                    }
                    if (outcome == EchoOutcome.ANSWERED) noteEchoAnswered(tvId, "cast")
                    val nowMs = SystemClock.elapsedRealtime()
                    val decision = policy.onProbe(outcome, echoTrust.isTrusted(tvId), nowMs, lastDirectLinkReleaseAtMs)
                    if (outcome == EchoOutcome.MISSED) CastRestBridge.activity(WakeReason.LINK, nowMs)
                    actOnEcho(decision, tvId, host)
                    cadence.canRelease = policy.canRelease(echoTrust.isTrusted(tvId))
                    // An interrupt left over from the fast cadence is spent here: nothing below
                    // suspends before the slow wait starts, so no live one can be lost, and
                    // a wake that came during the probe is already in [EchoCadenceState.wokeAtMs].
                    cadence.interrupt.tryReceive()
                    val afterMs = SystemClock.elapsedRealtime()
                    val line = control.line()
                    val periodMs = DirectLinkEchoCadence.periodMs(
                        phaseIdleNow = DirectLinkEchoCadence.idlePhase(session.state.value.phase),
                        idleSinceMs = idleSinceMs,
                        wokeAtMs = cadence.wokeAtMs,
                        lastOutcome = outcome,
                        quiet = policy.quiet,
                        canRelease = cadence.canRelease,
                        pingOverdue = line != null && line.pongTimedOut && line.outstanding != null,
                        nowMs = afterMs,
                    )
                    val slow = periodMs == DirectLinkEchoCadence.IDLE_PROBE_PERIOD_MS
                    cadence.switchTo(slow, afterMs)
                    val waitMs = (periodMs - (afterMs - startedAtMs)).coerceAtLeast(0L)
                    if (!slow) {
                        delay(waitMs)
                        continue
                    }
                    if (withTimeoutOrNull(waitMs) { cadence.interrupt.receive() } == null) continue
                    val wokenAtMs = SystemClock.elapsedRealtime()
                    cadence.switchTo(false, wokenAtMs)
                    // Never closer than the fast cadence to the probe before.
                    delay((DirectLinkEchoPolicy.PROBE_PERIOD_MS - (wokenAtMs - startedAtMs)).coerceAtLeast(0L))
                }
            } finally {
                idleWatch.cancel()
                commandWatch.cancel()
                networks?.close()
                cadence.slow = false
                if (echoCadence === cadence) echoCadence = null
            }
        }
    }

    /**
     * The echo watch's cadence as the ping watch sees it; main-confined, like the watch.
     * [slowEndedAtMs] is when the paused cadence last gave way to the fast one, 0 for never;
     * [wokeAtMs] the last [wake], 0 for none; [canRelease] is
     * [DirectLinkEchoPolicy.canRelease] as of the last probe.
     */
    private class EchoCadenceState {
        var slow = false
        var slowEndedAtMs = 0L
        var wokeAtMs = 0L
        var canRelease = false
        val interrupt = Channel<Unit>(Channel.CONFLATED)
        private val journal = EchoCadenceJournalGate()

        /** Called on every probe as well as every change, so a change the journal held back is written once it persists. */
        fun switchTo(slow: Boolean, nowMs: Long) {
            if (slow != this.slow) {
                this.slow = slow
                if (!slow) slowEndedAtMs = nowMs
            }
            if (journal.journals(this.slow, nowMs)) {
                FlickLog.i("lan", "echo cadence slow=${this.slow}")
                IncidentJournal.record("echo_cadence", "slow" to this.slow)
            }
        }

        /**
         * Back to the fast cadence now, no sooner than a second after the last probe began,
         * and for a fresh settle period from [atMs].
         */
        fun wake(atMs: Long) {
            if (atMs > wokeAtMs) wokeAtMs = atMs
            if (slow) interrupt.trySend(Unit)
        }
    }

    private fun actOnEcho(decision: DirectLinkEchoPolicy.Decision, tvId: String, host: String) {
        when (decision) {
            DirectLinkEchoPolicy.Decision.Wait -> Unit
            is DirectLinkEchoPolicy.Decision.Release -> {
                FlickLog.w("lan", "echo unanswered misses=${decision.misses} attempt=${decision.attempt} release=true")
                IncidentJournal.record("echo_release", "misses" to decision.misses, "attempt" to decision.attempt)
                releaseDirectLink(host, "echo_unanswered")
            }
            is DirectLinkEchoPolicy.Decision.Deduped -> {
                FlickLog.i("lan", "echo unanswered misses=${decision.misses} attempt=${decision.attempt} release=recent")
                IncidentJournal.record("echo_release_recent", "misses" to decision.misses, "attempt" to decision.attempt)
            }
            is DirectLinkEchoPolicy.Decision.Repaired -> {
                FlickLog.i("lan", "echo answered after release outageMs=${decision.sinceFirstMissMs}")
                IncidentJournal.record("echo_repaired", "outage_ms" to decision.sinceFirstMissMs)
            }
            is DirectLinkEchoPolicy.Decision.Unrepaired -> {
                val withdrawn = echoTrust.withdraw(tvId)
                FlickLog.w("lan", "echo unrepaired misses=${decision.misses} trustWithdrawn=$withdrawn")
                IncidentJournal.record("echo_unrepaired", "misses" to decision.misses, "trust_withdrawn" to withdrawn)
            }
            DirectLinkEchoPolicy.Decision.Capped -> {
                FlickLog.w("lan", "echo releases capped perCast=${DirectLinkEchoPolicy.RELEASES_PER_CAST}")
                IncidentJournal.record("echo_capped", "per_cast" to DirectLinkEchoPolicy.RELEASES_PER_CAST)
            }
        }
    }

    /** One probe of [tv] after a handshake, so a TV that answers echoes is trusted before a cast needs it. */
    private fun seedEchoTrust(tv: PairedTv) {
        if (echoTrust.isTrusted(tv.tvId)) return
        scope.launch { if (echoProbe(tv.host, ownLanIpv4()).outcome == EchoOutcome.ANSWERED) noteEchoAnswered(tv.tvId, "seed") }
    }

    private fun noteEchoAnswered(tvId: String, source: String) {
        if (!echoTrust.answered(tvId)) return
        FlickLog.i("lan", "echo trust gained tvId=$tvId source=$source")
        IncidentJournal.record("echo_trust", "gained" to true, "source" to source)
    }

    private suspend fun echoProbe(host: String, localIp: String?): WifiEchoProbe.Result {
        val result = WifiEchoProbe.probe(appContext, host, localIp, DirectLinkEchoPolicy.PROBE_TIMEOUT_MS)
        if (result.outcome == EchoOutcome.ANSWERED) lastEchoAnsweredAtMs = SystemClock.elapsedRealtime()
        return result
    }

    /**
     * Every path's way to drop the phone's direct link, refused within
     * [DirectLinkEchoPolicy.RELEASE_DEDUPE_MS] of the last release from any of them.
     */
    private fun releaseDirectLink(host: String, reason: String): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        if (!DirectLinkEchoPolicy.releaseAllowed(lastDirectLinkReleaseAtMs, nowMs)) {
            val sinceMs = nowMs - lastDirectLinkReleaseAtMs
            FlickLog.i("lan", "tdls teardown skipped reason=$reason sinceLastMs=$sinceMs")
            IncidentJournal.record("link_release_skipped", "reason" to reason, "since_last_ms" to sinceMs)
            return false
        }
        lastDirectLinkReleaseAtMs = nowMs
        PhoneDirectLink.release(appContext, host, reason)
        return true
    }

    private fun linkReleasedThisStartup(): Boolean =
        castStartedAtMs > 0L && lastDirectLinkReleaseAtMs >= castStartedAtMs

    private fun servedWithin(windowMs: Long): Boolean =
        lastServedByteAtMs > 0L && SystemClock.elapsedRealtime() - lastServedByteAtMs <= windowMs
    private fun startCast(request: CastRequest) {
        val item = request.item
        pendingCast = null
        cancelCast(silent = true); val castId = ControlProtocolV2.randomId(); val thisGeneration = castGate.begin(castId); currentCastId = castId
        requestDiscoveryReconcile()
        currentRequest = request
        castStartedAtMs = SystemClock.elapsedRealtime()
        IncidentJournal.record("cast_start", "retry" to (startupRetrying?.logName ?: "none"))
        castSummary.begin(castId, request.tappedAtMs.takeIf { it > 0L } ?: castStartedAtMs)
        tvLogs.onCastStarting()
        _castFailure.value = null
        _failureItem.value = null
        _failureLinkVerdict.value = LinkVerdict.Unknown
        // openDetail cannot drop a selection while a cast is live — that cast owns the
        // file it is serving — so a film browsed to mid-cast reaches here still carrying
        // the previous film's subtitle. Casting it must not inherit those cues, which
        // the receiver would auto-enable under SELECTION_FLAG_DEFAULT.
        val owned = _selectedSubtitle.value?.takeIf { subtitleOwner?.uri == item.uri }
        if (owned == null) _selectedSubtitle.value = null
        subtitleOwner = item
        // Cleared as the cast starts and not when a first frame proves it, which is the
        // one thing this cannot borrow from the refusal above: the receiver decides
        // silence from the track selection, so its frame arrives BEFORE `loadReady` and a
        // clear at readiness would erase the mark this same cast had just earned. Ahead of
        // the load it is only an amnesty — a TV that is still silent says so again in
        // seconds, and a TV that has since found a decoder never does.
        _silentAudioFiles.value = silentAudioMemory.clear(item.uriKey)
        _castingItem.value = item; _route.value = Route.Connecting; publishCastStart(CastStartState.ConnectingControl(castId))
        castJob = scope.launch {
            var readyCommit = false
            // What the control socket was asked to carry, for the failures that indict it.
            var stage = StartupStage.PREPARING
            var loadLine: ControlClient.Line? = null
            var heardBeforeLoad = 0L
            // Dialed only once the finally below has run, so the dead cast is gone in full
            // before the resume that replaces it assumes this coordinator holds none.
            var redial: CastRequest? = null
            var redialHoldMs = 0L
            try {
                // Proof, not a guess: `getSiteLocalIpv4` returns null only when this phone
                // holds no site-local address at all. It is also the commonest no-LAN case
                // — Wi-Fi simply off — and the one no wire code could ever report, because
                // nothing is dialed to report it.
                // Every interface walk here runs off main: this is the jump's first frames.
                // A teardown that does not cancel this job (a terminal failure, a Stop) can
                // land while a walk is suspended; past it, nothing may act for this cast.
                fun superseded() = !castGate.isCurrent(castId, thisGeneration) || currentCastId != castId
                val ownLan = withContext(Dispatchers.Default) { ownLanIpv4() }
                if (superseded()) return@launch
                if (ownLan == null) throw CastStartupFailure(SourceFault.NO_LAN_ADDRESS)
                val endpoint = control.authenticatedEndpoint() ?: throw CastStartupFailure("control_unreachable")
                val ownsPeerIp = withContext(Dispatchers.Default) { com.flick.sender.NetworkUtils.isOwnedLanIpv4(endpoint.peerIp) }
                if (superseded()) return@launch
                // The authenticated socket is the strongest witness there is: this phone
                // completed a keyed exchange with that address moments ago.
                dialedHost = DialedHost(endpoint.host, liveVerified = true)
                if (!ownsPeerIp) throw CastStartupFailure("no_compatible_lan")
                if (item.uri.scheme != "content") throw CastStartupFailure("source_unavailable")
                // MediaStore leaves SIZE null for files its scanner never finished, and
                // MediaHttpServer stats the descriptor for its own range math regardless —
                // so refusing on the missing column would kill a cast of a file that is
                // sitting right there. Only a URI that will not open is genuinely gone,
                // which is the one thing `source_unavailable` is allowed to mean.
                val sizeBytes = item.sizeBytes.takeIf { it > 0L }
                    ?: withContext(Dispatchers.IO) { MediaMeta.resolveSize(appContext.contentResolver, item.uri) }
                if (sizeBytes <= 0L) throw CastStartupFailure("source_unavailable")
                // Container bitrate, from the only two numbers that are known before a byte
                // moves. A null here is a file this feature will never have an opinion about.
                linkMonitor.beginCast(castId, LinkCapacityPolicy.requiredBitrateBps(sizeBytes, item.durationMs))
                publishCastStart(CastStartState.StartingSource(castId))
                // Before the server is told what to serve, so a remembered subtitle rides
                // the first loadMedia rather than arriving as a retarget the TV pays for
                // with a re-buffer.
                val subtitle = owned ?: recalledSubtitleFor(item, castId, thisGeneration)
                ServerStateHolder.beginStarting(castId)
                // A refusal here is the platform declining to start a foreground service
                // from the background, which it answers with a throw. Nothing was bound and
                // no port was contested, so it may not fall through to the nine-second wait
                // below and be reported as this phone having been slow.
                if (!CastServerService.start(appContext, castId, item.uri, item.name, sizeBytes, endpoint.peerIp, subtitle?.uri)) {
                    throw CastStartupFailure(SourceFault.START_REFUSED)
                }
                // Not `startup_timeout`: this throw is strictly before `loadSentCastId` is
                // written below, so the shipped copy's claim that the TV accepted the cast
                // is provably false here — nothing was ever asked of it.
                val server = withTimeoutOrNull(9_000) { ServerStateHolder.state.first { it.castId == castId && (it.status == ServerStatus.RUNNING || it.status == ServerStatus.ERROR) } }
                    ?: throw CastStartupFailure("source_start_timeout")
                val videoUrl = server.videoUrl
                if (server.status != ServerStatus.RUNNING || videoUrl == null) {
                    // The service names its own fault where it has one; the bind failure
                    // is only the floor for a RUNNING state with no URL to serve from.
                    throw CastStartupFailure(
                        ServerStateHolder.terminalEvent.value
                            ?.takeIf { it.castId == castId }?.errorCode
                            ?: SourceFault.BIND_FAILED,
                    )
                }
                // The subtitle capability is published before RUNNING, so it is already
                // visible on the state the wait above returned.
                val subUrl = subtitleUrlFor(
                    videoUrl,
                    SubtitleServingState.state.value?.takeIf { it.castId == castId }?.url,
                )
                // endpoint() strips the path: the /v/{token} segment IS the capability.
                FlickLog.i("cast", "source ready ${FlickLog.endpoint(videoUrl)} subtitle=${subUrl != null}")
                val subtitleServed = SubtitleServingState.state.value?.takeIf { it.castId == castId }?.url != null
                val served = server.lanIp?.let { withContext(Dispatchers.Default) { com.flick.sender.NetworkUtils.interfaceOwning(it) } }
                if (superseded()) return@launch
                servedInterface = served
                accepted = CompletableDeferred(); ready = CompletableDeferred(); publishCastStart(CastStartState.AwaitingAcceptance(castId))
                loadSentCastId = castId
                val title = ControlProtocolV2.normalizedLabel(displayedVideoName(item.name), 200)
                    ?: appContext.getString(R.string.media_title_generic)
                castTitle = title
                control.armLoadSubtitle(castId, subUrl, subtitle?.displayName, subtitle?.language)
                val fingerprint = PlaybackMediaFingerprint.of(item)
                // Read without waiting. This store starts reading at launch, fails open to
                // Ready on an unreadable file, and has had the whole of pairing, the
                // library and this startup to resolve — and a nudge is a decoration on a
                // cast, so it may not hold one up. A memory missed on the one cast that
                // outran the disk is a memory the viewer re-dials in one gesture.
                val rememberedDelayMs = rememberedAudioDelayMs(audioDelayStore.state.value, fingerprint)
                loadLine = control.line()
                heardBeforeLoad = loadLine?.heard ?: 0L
                stage = StartupStage.AWAITING_ACCEPTANCE
                // A false here is certainty: the frame provably never left this phone.
                // Letting the `accepted` wait below expire instead would file
                // that certainty as the TV having stayed silent.
                if (!session.loadMedia(castId, videoUrl, title, item.durationMs, request.startMs)) {
                    throw CastStartupFailure("load_not_sent")
                }
                recordSubtitleSend(subtitle, subUrl, served = subtitleServed, withFilm = true)
                tvLibrary.onLoadMedia(castId, item)
                watchEcho(castId)
                // Back in force before the first frame is decoded, and in one frame rather
                // than a walk — see PlaybackSession.applyRememberedAudioDelay for why a
                // cast with nothing on screen yet is the one move that needs no walking.
                // The recorder is armed with the same value, so a film that is watched at
                // the offset it was left at rewrites nothing.
                rememberedDelayMs?.let(session::applyRememberedAudioDelay)
                audioDelayRecorder.activate(
                    castId,
                    fingerprint,
                    rememberedDelayMs ?: AudioDelayPolicy.IN_SYNC_MS,
                )
                val acceptWaitStartedAtMs = SystemClock.elapsedRealtime()
                withTimeoutOrNull(CastStartupPolicy.ACCEPT_TIMEOUT_MS) { accepted?.await() }
                    ?: throw CastStartupFailure(CastStartupPolicy.ACCEPT_TIMEOUT_CODE)
                val acceptWaitedMs = SystemClock.elapsedRealtime() - acceptWaitStartedAtMs
                if (CastStartupPolicy.acceptWasSlow(acceptWaitedMs)) FlickLog.w("cast", "accept waitedMs=$acceptWaitedMs")
                startupRetrying = null; _startupRetryItem.value = null
                stage = StartupStage.AWAITING_FIRST_FRAME
                publishCastStart(CastStartState.AwaitingFirstFrame(castId))
                val firstFrameWaitStartedAtMs = SystemClock.elapsedRealtime()
                (withTimeoutOrNull(CastStartupPolicy.FIRST_FRAME_PROBE_MS) { ready?.await() }
                    ?: run {
                        // Beside the wait and not ahead of it: a first frame landing while the
                        // ping is out is owed NowPlaying then, not when the pong window ends.
                        val probedLine = loadLine
                        val probedReady = ready
                        launch { probeDirectLink(probedLine, probedReady, "startup_unanswered") }
                        val leftMs = CastStartupPolicy.FIRST_FRAME_TIMEOUT_MS -
                            (SystemClock.elapsedRealtime() - firstFrameWaitStartedAtMs)
                        withTimeoutOrNull(leftMs.coerceAtLeast(1L)) { ready?.await() }
                    })
                    ?: throw CastStartupFailure("startup_timeout")
                if (!castGate.isCurrent(castId, thisGeneration) || currentCastId != castId) return@launch
                readyCommit = true
                IncidentJournal.record("cast_ready", "startup_ms" to SystemClock.elapsedRealtime() - castStartedAtMs)
                castSummary.onPlaying(castId)
                supportPromptStore.recordSuccess()
                publishCastStart(CastStartState.Active(castId))
                watchDirectLink(castId)
                // Ahead of the progress recorder, which may clear the checkpoint it backfills from.
                tvLibrary.onCastActive(castId, item)
                playbackProgressRecorder.activate(
                    castId,
                    fingerprint,
                    startOver = request.startOver,
                )?.let(::enqueueProgress)
                _route.value = Route.NowPlaying
                // A first frame is the only thing that can outrank a previous refusal.
                // It also clears the decoder suspicion: this file just found a decoder,
                // so whatever was holding one before has let go.
                _unplayableFiles.value = unplayableMemory.clear(item.uriKey)
                decoderFaults.forget(item.uriKey)
                _decoderSuspects.value = decoderFaults.suspects()
            } catch (failure: CastStartupFailure) {
                // Read before the terminal, which clears it: a failure that surfaces after
                // this cast was superseded may not judge the socket its successor is using.
                val owned = currentCastId == castId
                val silentLine = loadLine
                val heardSinceLoad = silentLine != null && silentLine.heard != heardBeforeLoad
                val retry = CastStartupPolicy.reasonForFailure(failure.code, stage, heardSinceLoad, linkReleasedThisStartup())
                    ?.takeIf { owned && startupRetryAllowed(it) }
                if (retry != null) {
                    beginStartupRetry(castId, retry, stopRemoteIfLoaded = true)
                    redial = request
                    redialHoldMs = CastStartupPolicy.redialHoldMs(retry)
                } else {
                    // The accept wait is the one local timeout a second tap is honestly
                    // likely to fix: the TV was reachable and did not get to the load.
                    terminal(castId, failure.code, retryable = failure.code == CastStartupPolicy.ACCEPT_TIMEOUT_CODE)
                }
                // After the terminal or the retry's teardown and never before either:
                // cleanup has nulled the current cast by now, so the teardown below reads as
                // no loss to recover from.
                if (owned && silentLine != null) {
                    hangUpSilentLine(silentLine, heardBeforeLoad, failure.code, stage)
                }
            }
              catch (e: Exception) {
                  // The only cast terminal that used to leave no diagnostic trace at all.
                  // The class name and nothing else: a message can carry a URI or a path.
                  FlickLog.w("cast", "cast start failed ${e.javaClass.simpleName}")
                  terminal(castId, "unknown")
              }
            finally { if (!readyCommit) cleanup(castId) }
            redial?.let { redialStartup(it, redialHoldMs) }
        }
    }

    /**
     * The retry's dial, after [holdMs] behind the connecting screen. The hold is a pairing
     * attempt with the film queued behind it, as [confirmThenCast] is, so Cancel, Stop and
     * a new film all end it through the same invalidation instead of being overtaken by it.
     */
    private fun redialStartup(request: CastRequest, holdMs: Long) {
        if (holdMs <= 0L) { flickToTv(request); return }
        pendingCast = request
        val attempt = beginPairingAttempt()
        pairingJob = scope.launch {
            delay(holdMs)
            if (!pairingGate.isCurrent(attempt)) return@launch
            val queued = pendingCast ?: return@launch
            pendingCast = null
            flickToTv(queued)
        }
    }

    /**
     * Whether a startup that failed for [reason] may be re-dialed once without a face.
     *
     * Every path that ends a cast on the viewer's word — Cancel, Stop, a new film — nulls
     * the current cast before it touches the socket, so neither caller of this is reached
     * from one of those, and nothing here has to ask.
     */
    private fun startupRetryAllowed(reason: StartupRetryReason): Boolean =
        CastStartupPolicy.retries(
            reason = reason,
            retriesSpent = startupRetries,
            canDial = _connectedTv.value?.let { store.get(it.tvId) }?.takeIf { !it.needsRepair } != null,
            phoneOnLan = ownLanIpv4() != null,
            foregroundAllowed = foregroundStartAllowed(Build.VERSION.SDK_INT, currentProcessImportance()),
        )

    /**
     * Tear [castId] down behind the connecting screen, for the caller to re-dial the same
     * request. The face stays the one this startup was already wearing: the retry is this
     * phone's business, and a face that flashed an error and withdrew it would be worse
     * than the error.
     */
    private fun beginStartupRetry(
        castId: String,
        reason: StartupRetryReason,
        stopRemoteIfLoaded: Boolean,
        faceCode: String? = null,
    ) {
        startupRetries += 1
        FlickLog.w("cast", "startup retry reason=${reason.logName} castIdFp=${FlickLog.fp(castId)}")
        IncidentJournal.record("startup_retry", "reason" to reason.logName)
        castSummary.outcome(castId, CastSummaryRecorder.RETRIED, reason.logName)
        val item = _castingItem.value
        publishCastStart(CastStartState.ConnectingControl(castId))
        _route.value = Route.Connecting
        cleanup(castId, clearStart = false, stopRemoteIfLoaded = stopRemoteIfLoaded)
        // After the cleanup, which ends the retry state of any cast it tears down.
        startupRetrying = reason
        startupRetryFaceCode = faceCode
        _startupRetryItem.value = item
    }

    /**
     * Hang up a control socket a cast startup has just proved dead, so the next tap dials
     * afresh instead of handing its load to the same socket until the ping watchdog fires.
     *
     * Only the connection goes: the paired TV stays named everywhere and its pairing stays
     * trusted, because silence is evidence about this socket and not about the key.
     */
    private fun hangUpSilentLine(line: ControlClient.Line, heardBeforeLoad: Long, code: String, stage: StartupStage) {
        val heardSinceLoad = line.heard != heardBeforeLoad
        if (!ControlLiveness.hangsUpAfterStartupFailure(code, stage, heardSinceLoad)) return
        if (control.retire(line)) FlickLog.w("ws", "line retired reason=$code heardSinceLoad=false")
    }

    private fun displayedVideoName(rawName: String): String {
        if (!simplifiedVideoNames.value) return VideoNames.safeFileName(rawName)
        val parsed = VideoNames.parse(rawName)
        val edition = parsed.edition?.let { appContext.getString(it.labelResource()) }
        return VideoNames.format(parsed, edition)
    }

    fun cancelCast() = cancelCast(silent = false)

    /**
     * Cancels the cast that is running AND the one queued behind a resume, because during
     * a control recovery the second exists without the first: the connecting screen is up,
     * its Cancel button is under the viewer's thumb, and the only thing to cancel is a
     * dial in flight. Leaving that running would restart the film after they said stop.
     *
     * The silent path is [startCast]'s own supersede, which clears [pendingCast] before
     * calling this — so a cast starting normally never reaches the pairing invalidation
     * below and the sequence it has always run is unchanged.
     */
    private fun cancelCast(silent: Boolean) {
        // Both callers end the window: the viewer pressed Cancel, or a cast is starting
        // and there is nothing left to wait for. The silent path is startCast's own
        // supersede, which is the successful end of a wait rather than the abandoned one.
        endBlockWait()
        val queued = pendingCast != null
        pendingCast = null
        val live = currentCastId
        if (live != null) {
            castSummary.outcome(live, if (silent) CastSummaryRecorder.REPLACED else CastSummaryRecorder.CANCELLED)
            castJob?.cancel()
            cleanup(live, stopRemoteIfLoaded = true)
        }
        if (queued) invalidatePairingAttempt()
        if (!silent && (queued || live != null)) _route.value = Route.Library
        if (!silent) endStartupDial()
    }

    /**
     * A dial that ended without starting a cast. A startup retry or a control recovery left
     * the connecting face on a cast id it had already torn down, and nothing after this
     * point would ever move it.
     */
    private fun endStartupDial() {
        startupRetrying = null
        _startupRetryItem.value = null
        if (CastStartupPolicy.orphanedStart(_castStart.value, currentCastId)) publishCastStart(CastStartState.Idle)
    }
    fun stopCast() = stopCast(unattended = false)

    private fun stopCast(unattended: Boolean) {
        endBlockWait()
        currentCastId?.let { castId ->
            castSummary.outcome(castId, if (unattended) CastSummaryRecorder.FINISHED else CastSummaryRecorder.STOPPED)
            control.send(ControlProtocolV2.command("stop", castId))
            completeCastToLibrary(castId, unattended)
            // A film queued behind a liveness check must not start after the viewer said
            // stop, for the same reason as the dial below.
            if (pendingCast != null) {
                pendingCast = null
                invalidatePairingAttempt()
            }
        } ?: run {
            // Stop during a control recovery finds no cast to command — the dial is still
            // in flight — and the film it would start must not arrive after the viewer
            // said stop. With nothing queued this is the no-op it has always been.
            cancelCast()
            _route.value = Route.Library
        }
    }
    private fun cleanup(castId: String, clearStart: Boolean = true, stopRemoteIfLoaded: Boolean = false) {
        // Stop, Cancel, a new film and every terminal reach here, and each of them ends the
        // reattach with the cast it was putting back.
        if (reattachCastId == castId) endReattach()
        if (currentCastId == castId) {
            directLinkWatch?.cancel(); directLinkWatch = null; echoWatch?.cancel(); echoWatch = null
            finishedCast.clear()
        }
        if (stopRemoteIfLoaded && CastCleanupPolicy.shouldSendStop(castId, loadSentCastId)) requestRemoteStop(castId)
        castGate.invalidate(castId); accepted?.cancel(); ready?.cancel(); accepted = null; ready = null
        if (loadSentCastId == castId) loadSentCastId = null
        // Before the stop: the TV library's ready window is started while this cast's own
        // foreground service still holds the process (library contract §8).
        if (currentCastId == castId) tvLibrary.onCastCleanup(castId)
        CastServerService.stop(appContext, castId)
        // Both are cast-scoped: a stale cleanup must not cancel a newer cast's
        // retarget or disarm the subtitle its load is about to carry.
        if (currentCastId == castId) {
            playbackProgressRecorder.finish(castId)?.let(::enqueueProgress)
            // Before session.clear() below, which republishes in-sync: that value belongs
            // to no film, and a recorder still active when it arrived would read it as the
            // viewer cancelling the nudge on the one that just ended.
            audioDelayRecorder.finish(castId, session.audioDelayTargetMs)?.let(::enqueueAudioDelay)
            tvSubtitleBroker.onCastEnded(castId)
            castSummary.finish(castId, tvVersion = tvUpdate.state.value.tv?.versionCode ?: -1)
            subtitleJob?.cancel(); subtitleJob = null; control.disarmLoadSubtitle(); currentCastId = null
            requestDiscoveryReconcile()
            currentRequest = null; _castingItem.value = null; session.clear(); linkMonitor.reset()
            // Whatever ended this cast, a retry of it is over: a later busy is not its own.
            startupRetrying = null; _startupRetryItem.value = null
            // Nothing one cast's socket proved may be read as evidence about the next.
            lastServedByteAtMs = 0L
            servedInterface = null
            castTitle = null
            if (clearStart) publishCastStart(CastStartState.Idle)
            // The terminal path keeps the Failed state, so it never reaches publishCastStart
            // — and the notification has to go with the cast either way.
            publishTransport()
        }
    }
    /** Normal terminals deliberately capture their Active ownership before [cleanup] clears it. */
    private fun completeCastToLibrary(castId: String, unattended: Boolean = false) {
        if (currentCastId == castId) {
            IncidentJournal.record("cast_end", "active" to ((_castStart.value as? CastStartState.Active)?.castId == castId))
        }
        val eligibleForInvitation = supportInvitationEligibleForNormalCompletion(
            castId = castId,
            currentCastId = currentCastId,
            state = _castStart.value,
        )
        cleanup(castId)
        // An unattended end leaves any other screen alone and does not spend the one-time
        // invitation: nobody asked for it.
        if (!unattended || _route.value == Route.NowPlaying) _route.value = Route.Library
        if (!unattended && eligibleForInvitation && SupportCatalog.configured() != null && supportPromptStore.consumeIfEligible()) {
            _showSupportInvitation.value = true
        }
    }
    /** Cast ids are fingerprinted, never printed: they address a live media session. */
    private fun publishCastStart(state: CastStartState) {
        val castId = when (state) {
            is CastStartState.ConnectingControl -> state.castId
            is CastStartState.StartingSource -> state.castId
            is CastStartState.AwaitingAcceptance -> state.castId
            is CastStartState.AwaitingFirstFrame -> state.castId
            is CastStartState.Active -> state.castId
            is CastStartState.Failed -> state.castId
            CastStartState.Idle -> null
        }
        FlickLog.i("cast", "state=${state.javaClass.simpleName} castIdFp=${FlickLog.fp(castId)}")
        // Called rather than collected: a conflating StateFlow can hand a collector a value
        // the coordinator has already moved past, and a stale terminal must never stop the
        // monitor measuring the cast that replaced it.
        linkMonitor.onCastStart(state)
        _castStart.value = state
        // Reaching Active is what arms the notification's transport, and leaving it is
        // what disarms it, so the stage transition is one of the edges that republishes.
        publishTransport()
    }
    /**
     * [reportedBeforeStart] is what the raising side claims about the phase. It is a claim
     * rather than the answer: this phone holds its own record of whether the TV ever
     * reported a first frame for this cast, and the copy may say "the film was playing"
     * only where both agree. The default is the honest floor for every local raise, all of
     * which happen before or during startup unless the Active record says otherwise.
     */
    private fun terminal(
        castId: String,
        reportedCode: String,
        retryable: Boolean = false,
        httpStatus: Int? = null,
        origin: TerminalOrigin = TerminalOrigin.LOCAL,
        reportedBeforeStart: Boolean = true,
    ) {
        if (currentCastId != castId) return
        startupRetrying = null
        val reachedActive = (_castStart.value as? CastStartState.Active)?.castId == castId
        // `streamSlice` is the only place in the system that knows why a body stopped, so
        // where it recorded a reason for THIS cast it outranks the receiver's guess about
        // the same silence. Every other receiver verdict was reached with the file in
        // front of it and is better evidence than anything this phone holds.
        val preferred = preferredTerminalCode(
            reportedCode,
            ServerStateHolder.sourceFault.value?.takeIf { it.castId == castId }?.code,
        )
        // A control link that went quiet under a phone holding no LAN address of its own
        // is a phone that left the network, and that is a different diagnosis with a
        // different fix — one this side can prove, and the only one of the two with a
        // control behind it.
        val code = if (preferred == "control_disconnected" && ownLanIpv4() == null) {
            "control_disconnected_no_lan"
        } else {
            preferred
        }
        // The origin follows the code it ends up carrying: a receiver frame whose verdict
        // was replaced by this phone's own record is no longer the receiver speaking, and
        // the copy that varies on origin must not say it was.
        val resolvedOrigin = if (code == reportedCode) origin else TerminalOrigin.LOCAL
        _failureLinkVerdict.value = linkMonitor.verdict.value
        _failureSameSubnet.value = sameSubnetAs(dialedHost)
        val item = _castingItem.value
        val request = currentRequest
        val offerRetry = castRetryOffered(retryable, item != null)
        retryItem = request?.takeIf { offerRetry }?.let { original ->
            val playback = session.state.value
            val retryStart = CastRetryPolicy.start(
                originalStartMs = original.startMs,
                originalStartOver = original.startOver,
                active = reachedActive,
                confirmedMs = playback.confirmedMs,
                durationMs = playback.durationMs,
                wireDurationMs = original.item.durationMs,
            )
            original.copy(startMs = retryStart.startMs, startOver = retryStart.startOver)
        }
        _failureItem.value = item
        // Only ever the file's own fault, and only ever for the file that was on the
        // wire: a marked item stays castable, so this is a memory, not a gate.
        //
        // `decoder_init` is recorded before it is judged. The first one only makes the
        // sheet stop promising; the second marks the file, because by then the TV has
        // failed the same way twice with nothing left to blame.
        if (item != null) {
            val repeatedDecoderFault = code == DecoderFaultCode && decoderFaults.record(item.uriKey)
            if (code == DecoderFaultCode) _decoderSuspects.value = decoderFaults.suspects()
            if (marksFileUnplayable(code, repeatedDecoderFault)) {
                _unplayableFiles.value = unplayableMemory.mark(item.uriKey, code)
            }
        }
        // Both witnesses have to agree before the copy may describe a film that was
        // playing: a receiver frame carries the receiver's own phase, and this phone's
        // Active record is what proves a frame ever reached the screen.
        val beforeStart = reportedBeforeStart || !reachedActive
        FlickLog.w("cast", "terminal castIdFp=${FlickLog.fp(castId)} code=$code origin=$resolvedOrigin retryable=$offerRetry beforeStart=$beforeStart httpStatus=$httpStatus")
        IncidentJournal.record("cast_failed", "code" to code, "origin" to resolvedOrigin, "before_start" to beforeStart, "http_status" to (httpStatus ?: 0))
        castSummary.outcome(castId, CastSummaryRecorder.FAILED, code)
        _castFailure.value = CastFailure(code, offerRetry, httpStatus, resolvedOrigin, beforeStart)
        publishCastStart(CastStartState.Failed(castId, code))
        cleanup(castId, clearStart = false, stopRemoteIfLoaded = true)
        _route.value = Route.Failure(errorKind(code), _castFailure.value!!)
    }
    private fun onFrame(frame: JSONObject) {
        // busy is deliberately session-level and has no castId. It must win before
        // stale-cast filtering so a second controller never appears to prepare.
        if (frame.optString("t") == "busy") {
            currentCastId?.let { terminal(it, CastStartupPolicy.busyFaceCode(startupRetrying, startupRetryFaceCode), retryable = true) } ?: run {
                publishBusyFailure()
            }
            return
        }
        session.onFrame(frame); val id = frame.optString("castId", ""); if (id != currentCastId) return
        if (frame.optString("t") == "state" && (_castStart.value as? CastStartState.Active)?.castId == id) {
            val state = session.state.value
            playbackProgressRecorder.onConfirmed(
                id,
                state.confirmedMs,
                state.durationMs,
                state.phase,
            )?.let(::enqueueProgress)
            tvLibrary.onConfirmed(id, state.confirmedMs, state.durationMs, state.phase)
            castSummary.onPhase(id, playing = state.phase == PlaybackPhase.PLAYING)
            if (endFinishedCast(id, state.phase)) return
        }
        when (frame.optString("t")) {
            "loadAccepted" -> accepted?.complete(frame)
            "loadReady" -> ready?.complete(frame)
            // The one arm that speaks for the receiver. Everything else that reaches
            // `terminal` was raised by this phone about itself.
            //
            // The frame type IS the phase: the receiver encodes a failure before its first
            // frame as `loadFailed` and one after as `error`, so the same code arrives
            // twice over meaning two different things about when it happened. Read here
            // rather than inferred, because a mid-film code that degrades to the generic
            // face would otherwise be described as a cast that never started.
            "loadFailed", "error" -> {
                if (frame.optString("t") == "loadFailed" && retryReportedStartupFailure(id, frame.getString("code"))) return
                terminal(
                    id,
                    frame.getString("code"),
                    frame.getBoolean("retryable"),
                    if (frame.has("httpStatus")) frame.getInt("httpStatus") else null,
                    TerminalOrigin.RECEIVER,
                    reportedBeforeStart = frame.optString("t") == "loadFailed",
                )
            }
            // The film is playing and stays playing: this ends no cast and fails nothing.
            // It is filed against the item the cast is serving, which the id check above
            // has already proven is this one.
            "audio_silent" -> _castingItem.value?.let { item ->
                _silentAudioFiles.value = silentAudioMemory.mark(item.uriKey, frame.getString("mime"))
            }
            "audioTracks" -> onAudioTracks(frame)
            "stopped" -> {
                castSummary.outcome(id, CastSummaryRecorder.TV_STOPPED)
                completeCastToLibrary(id)
            }
        }
    }

    /**
     * A listing for the current cast. A choice the TV has confirmed is remembered for the
     * film (and the show, for an episode); the cast's first listing is where a remembered
     * choice is put back. Both are filed against the item the cast is serving, which the id
     * check in [onFrame] has already proven is this one.
     *
     * The memory is read without waiting, as the audio delay's is: a store still loading on
     * the one cast that outran the disk costs a pick the viewer re-makes in one tap.
     */
    private fun onAudioTracks(frame: JSONObject) {
        val outcome = session.onAudioTracksFrame(frame) ?: return
        val item = _castingItem.value ?: return
        val fingerprint = PlaybackMediaFingerprint.of(item)
        val showKey = AudioTrackMemoryPolicy.showKey(item.name)
        outcome.confirmed?.let { track -> audioTrackStore.remember(fingerprint, showKey, track) }
        if (!outcome.first) return
        val tracks = session.audioTracks.value?.tracks ?: return
        val (film, show) = rememberedAudioTrack(audioTrackStore.state.value, fingerprint, showKey)
        val recall = AudioTrackMemoryPolicy.recall(tracks, film, show) ?: return
        // Not gated on Active, unlike a tap: the TV sends its first listing right behind
        // `loadReady`, before this phone's startup has published Active for it, and the
        // listing itself is the proof that this TV takes the verb for this cast.
        session.setAudioTrack(recall.index, recall.via)
    }

    /**
     * Runs only on a `state` frame, so a cast is never ended on old news: a line gone quiet
     * is the reattach's to settle, and the TV may have been told to replay meanwhile. Waits
     * while a newly picked film is queued in [pendingCast], which Stop would drop, and while
     * a reattach is in flight, when the `stop` would not reach the TV.
     */
    private fun endFinishedCast(castId: String, phase: PlaybackPhase): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        finishedCast.onConfirmed(castId, phase, nowMs)
        if (pendingCast != null || reattachCastId != null) return false
        val endedMs = finishedCast.takeExpiry(castId, nowMs) ?: return false
        IncidentJournal.record("cast_finished_timeout", "ended_ms" to endedMs)
        stopCast(unattended = true)
        return true
    }
    /**
     * A receiver's startup failure that a direct link released during this startup may
     * have caused, re-dialed once behind the connecting face as [startCast]'s own are.
     */
    private fun retryReportedStartupFailure(castId: String, code: String): Boolean {
        val request = currentRequest ?: return false
        if ((_castStart.value as? CastStartState.Active)?.castId == castId) return false
        val reason = CastStartupPolicy.reasonForReportedFailure(
            code,
            linkReleased = linkReleasedThisStartup(),
            phoneRecordedFault = ServerStateHolder.sourceFault.value?.castId == castId,
        )?.takeIf(::startupRetryAllowed) ?: return false
        castJob?.cancel()
        beginStartupRetry(castId, reason, stopRemoteIfLoaded = true, faceCode = code)
        redialStartup(request, CastStartupPolicy.redialHoldMs(reason))
        return true
    }

    private fun onSourceTerminal(event: com.flick.sender.SourceServerEvent) {
        val id = event.castId
        requestRemoteStop(id)
        when (event.kind) {
            SourceServerTerminalKind.STOPPED -> {
                // Reached for a live cast only from the notification's Stop: every other stop
                // has already ended the cast here before the service reports it.
                castSummary.outcome(id, CastSummaryRecorder.STOPPED)
                completeCastToLibrary(id)
            }
            // The service already names which of its own faults fired; the hardcoded
            // bind failure it used to be reported a port collision for a phone that had
            // simply left the Wi-Fi.
            SourceServerTerminalKind.FAILED -> terminal(id, event.errorCode ?: SourceFault.BIND_FAILED)
        }
    }
    /**
     * The coarse taxonomy, and no longer the driver of any face that has a code of its
     * own: `sender_not_serving`, `http_rejected`, `media_bind_failed`, `control_disconnected`
     * and `media_unreachable` are all matched in `castErrorFace` before this is consulted.
     * The last of those is why the kind below still says UNREACHABLE and the screen does
     * not — the TV saying it could not fetch from this phone arrives over a live socket,
     * so the only unreachable thing is this phone's own film server.
     */
    private fun errorKind(code: String) = when (code) { "no_compatible_lan", "host_mismatch", "no_lan_address", "control_no_network", "control_disconnected_no_lan" -> CastErrorKind.NO_LAN; "control_unreachable", "control_disconnected", "media_unreachable" -> CastErrorKind.UNREACHABLE; else -> CastErrorKind.GENERIC }
    fun playPause() = session.togglePlayPause(); fun skip(deltaMs: Long) = session.skip(deltaMs); fun commitPendingSkip() = session.commitPendingSkip(); fun scrubStart() = session.scrubStart(); fun scrubTo(fraction: Float) = session.scrubTo(fraction); fun scrubEnd() = session.scrubEnd(); fun setVolume(level: Float) = session.setVolume(level)

    /**
     * Gated by the same predicate that dims the control offering it, because the
     * optimistic selection is recorded downstream: a choice kept for a verb that could
     * not leave would draw a turn the picture never took.
     *
     * The drop is logged because it is otherwise the one outcome of this verb that
     * leaves no trace anywhere — the receiver never acknowledges a rotation and no
     * `state` frame carries one back, so a phone log that recorded only the sends could
     * not tell a dropped press from a TV that ignored one.
     */
    fun setRotation(choice: VideoRotation) {
        if (transportCommandable()) session.setRotation(choice)
        else FlickLog.w("cast", "setRotation drop reason=not_commandable choice=$choice")
    }
    /**
     * Gated as [setRotation] is: a pick that cannot leave must not draw a pending row.
     * True only when the pick went on the wire, which is what the sheet's haptic confirms.
     */
    fun setAudioTrack(index: Int): Boolean {
        if (transportCommandable()) return session.setAudioTrack(index, AudioTrackVia.PHONE)
        FlickLog.w("cast", "audioTrack drop reason=not_commandable index=$index via=phone")
        return false
    }
    fun dismissAudioTrackNotice() = session.dismissAudioTrackNotice()
    fun setAudioDelay(delayMs: Int) = session.setAudioDelay(delayMs); fun nudgeAudioDelay(later: Boolean) = session.nudgeAudioDelay(later); fun resetAudioDelay() = session.resetAudioDelay()
    /** The window stands down through [beginUserCast]: a tap outranks anything waiting. */
    fun retryCast() { if (castHeldForTvUpdate()) return; retryItem?.let { request -> retryItem = null; beginUserCast(request) } }
    /** "Keep watching": the card goes and stays gone for this cast. Playback never stopped. */
    fun dismissLinkStall() = linkMonitor.dismissStall()
    private fun requestRemoteStop(castId: String) { control.send(ControlProtocolV2.command("stop", castId)) }
    private fun enqueueProgress(write: PlaybackProgressWrite) {
        playbackProgressStore.enqueue(write.fingerprint, write.mutation) { success ->
            playbackProgressRecorder.acknowledge(write, success)
        }
    }
    private fun enqueueAudioDelay(write: AudioDelayWrite) {
        audioDelayStore.enqueue(write.fingerprint, write.mutation) { success ->
            audioDelayRecorder.acknowledge(write, success)
        }
    }
    /**
     * [pairError] is for the faults that are not a dial fault at all — a resume that
     * reached the TV and then failed on this phone's own storage has no [DialFault] to
     * translate, and the residual UNREACHABLE would report a disk as a missing TV.
     *
     * [placesTv] is the caller's evidence that there is a TV to be placed at all. False
     * takes the same hedged copy a phone that could not read its own address takes: an
     * mDNS record answered out of the platform's cache is not proof the receiver is on the
     * network, and "you are both on the same network" may not be said about a device that
     * has not been heard from. See [dialPlacesTv].
     */
    private fun failPendingResume(
        code: String,
        fault: DialFault? = null,
        pairError: PairErrorKind? = null,
        placesTv: Boolean = true,
    ) {
        IncidentJournal.record("redial", "outcome" to "failed", "code" to code, "fault" to (fault?.name ?: "none"))
        val request = pendingCast
        pendingCast = null
        // Frozen here for the same reason `terminal` freezes it: the addresses are gone by
        // the time the face composes, and null stays the honest third answer.
        _failureSameSubnet.value = if (placesTv) sameSubnetAs(dialedHost) else null
        if (request != null) {
            retryItem = request
            _failureItem.value = request.item
            _castFailure.value = CastFailure(code, retryable = true)
            _route.value = Route.Failure(errorKind(code), _castFailure.value!!)
        } else {
            _pairError.value = pairError
                ?: fault?.let { pairErrorForFault(it, _failureSameSubnet.value == true, offNetwork()) }
                ?: PairErrorKind.UNREACHABLE
        }
        endStartupDial()
    }
    private fun persistPaired(
        key: String,
        endpoint: ControlClient.AuthenticatedEndpoint,
        host: String,
        port: Int,
        legacyHost: String?,
    ): PairingStore.Pairing? {
        val old = store.get(endpoint.tvId)
        val pairing = PairingStore.Pairing(endpoint.tvId, endpoint.keyId, endpoint.tv, host, port, key)
        if (PairingPersistence.commit { store.save(pairing, old, legacyHost) }) return pairing
        control.close()
        clearEnteredCode()
        _pairError.value = PairErrorKind.LOCAL_STORAGE
        return null
    }
    private fun publishBusyFailure() {
        val code = CastStartupPolicy.busyFaceCode(startupRetrying, startupRetryFaceCode)
        if (startupRetrying != null) FlickLog.w("cast", "startup retry met busy face=$code")
        retryItem = pendingCast
        _failureItem.value = pendingCast?.item ?: _castingItem.value
        pendingCast = null
        _castFailure.value = CastFailure(code, retryable = retryItem != null)
        _route.value = Route.Failure(errorKind(code), _castFailure.value!!)
        endStartupDial()
    }
    private fun canRestoreNowPlaying(): Boolean {
        val active = _castStart.value as? CastStartState.Active ?: return false
        return SenderNavigationPolicy.canRestoreNowPlaying(active, _castingItem.value != null) &&
            active.castId == currentCastId
    }
    private val _pairCodeRevision = MutableStateFlow(0L); val pairCodeRevision = _pairCodeRevision.asStateFlow()
    private fun clearEnteredCode() { _pairCodeRevision.value = pairCodeReset.clear() }
    private fun castProbeRunning(): Boolean = castProbeAttempt?.let(pairingGate::isCurrent) == true
    private fun refreshCastQueued() {
        val queued = CastQueuePolicy.queued(pendingCast != null, castProbeRunning(), pairingJob?.isActive == true)
        _castQueued.value = if (queued) pendingCast?.item?.uriKey else null
    }
    private fun beginPairingAttempt(): Long {
        abandonReattach(); invalidatePairingAttempt(); _connectSilent.value = false; return pairingGate.begin()
    }
    private fun beginManualPairAttempt(): Long = manualPairAttemptLedger.begin().also {
        _manualPairAttempt.value = manualPairAttemptLedger.event
    }
    private fun finishManualPairAttempt(generation: Long?) {
        if (generation != null && manualPairAttemptLedger.complete(generation)) {
            _manualPairAttempt.value = manualPairAttemptLedger.event
        }
    }
    /**
     * [blockDialing] is the one attempt this may not stand the window down for: the
     * window's own dial reaches here through [beginPairingAttempt], and cancelling itself
     * on the way into the thing it asked for would end every wait at its first tick.
     * Every other caller is a person doing something else with this phone — the one
     * background caller left, the name refresh, is kept off the window's face by
     * [routeIdleForNameRefresh].
     */
    private fun invalidatePairingAttempt() {
        if (!blockDialing) endBlockWait()
        // A cast queued behind a liveness check dies with the check. Left set, it would read
        // as a cast still on its way to every idle test that asks after [pendingCast].
        if (castProbeRunning()) pendingCast = null
        castProbeAttempt = null
        pairingGate.invalidate(); pairingJob?.cancel(); pairingJob = null; silentRun = null; control.cancelUnauthenticated()
        refreshCastQueued()
    }
    private class CastStartupFailure(val code: String) : RuntimeException()

    /**
     * Flick on your TV (update contract §9). Declared last: it reads cast state that every
     * earlier initializer must have set, and it starts collecting as it is built.
     */
    private val tvUpdate: TvUpdateController = TvUpdateController(
        scope = scope,
        phone = object : TvUpdatePhone {
            override fun verifiedEndpoint() = control.authenticatedEndpoint()
                ?.takeIf { control.connection.value == ConnectionStatus.CONNECTED }
            override fun pairingKey(endpoint: ControlClient.AuthenticatedEndpoint) =
                store.get(endpoint.tvId)?.takeIf { !it.needsRepair && it.keyId == endpoint.keyId }?.key
            override fun castBusy() = tvWorkBlockedByCast()
            override fun setupBusy() = tvSetup.holdsCasts()
        },
        dialer = TvUpdateLink(),
        loadCarried = { withContext(Dispatchers.IO) { AssetCarriedTvBuild.load(appContext.assets) } },
        log = { FlickLog.i("update", it) },
    )

    val tvUpdateState: StateFlow<TvUpdateState> = tvUpdate.state

    fun openTvUpdatePanel() = tvUpdate.panelOpened()

    fun closeTvUpdatePanel() = tvUpdate.panelClosed()

    fun updateTv() = tvUpdate.updateTv()

    fun cancelTvUpdate() = tvUpdate.cancel()

    /** Sharing this phone's and the TVs' logs (logs contract §5–9). */
    internal val tvLogs: TvLogs = TvLogs(
        context = appContext,
        scope = scope,
        phone = object : TvLogsPhone {
            override fun verifiedEndpoint() = control.authenticatedEndpoint()
                ?.takeIf { control.connection.value == ConnectionStatus.CONNECTED }
            override fun pairingKey(endpoint: ControlClient.AuthenticatedEndpoint) =
                store.get(endpoint.tvId)?.takeIf { !it.needsRepair && it.keyId == endpoint.keyId }?.key
            override fun tvBusy() = logsBusy()
            override fun pairings() = store.all()
            override fun snapshot() = listOfNotNull(
                "paired_tvs" to store.all().size,
                "control" to control.connection.value.name,
                "casting" to (_castingItem.value != null),
                "tv_connect" to tvConnectMode.value.stored,
                selfUpdate?.let { "auto_install_updates" to it.state.value.autoInstall },
            )
        },
        log = { FlickLog.i("logs", it) },
    )

    private fun logsBusy(): Boolean = tvWorkBlockedByCast() || tvUpdate.holdsCasts() || tvSetup.holdsCasts() ||
        selfUpdate?.holdsCasts() == true

    /** The daily log upload (log-upload contract §4–7). Null in Play builds. */
    internal val logUpload: LogUploadController? = if (BuildConfig.LOG_UPLOAD) {
        LogUploads.create(appContext, scope, object : LogUploadPhone {
            // A self-update download holds the network too.
            override fun busy() = logsBusy() || selfUpdate?.state?.value?.phase is SelfUpdatePhase.Downloading
        }, tvLogs)
    } else {
        null
    }

    init {
        scope.launch {
            control.connection.collect { status ->
                tvLogs.onControl(status == ConnectionStatus.CONNECTED && control.authenticatedEndpoint() != null)
            }
        }
        tvLogs.castStartListener = { logUpload?.onCastStarting() }
        scope.launch {
            var casting = false
            _castingItem.collect { item ->
                if (casting && item == null) {
                    tvLogs.onCastEnded()
                    logUpload?.onCastEnded()
                }
                casting = item != null
            }
        }
    }

    private fun tvWorkBlockedByCast(): Boolean = currentCastId != null || pendingCast != null || castProbeRunning() ||
        reattachCastId != null || reattachJob?.isActive == true || castStartInFlight()

    /**
     * Setting up a TV over Wireless debugging. Hidden when this build carries no TV build.
     * Play builds never construct the backend, so R8 drops the adb client and its trust-all TLS.
     */
    private val tvSetup: TvSetupController = TvSetupController(
        scope = scope,
        backend = if (BuildConfig.TV_SETUP && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) PlatformTvSetupBackend() else null,
        discovery = NsdAdbDiscovery(appContext),
        phone = object : TvSetupPhone {
            override fun castBusy() = tvWorkBlockedByCast()
            override fun tvUpdateBusy() = tvUpdate.holdsCasts()
            override fun onHoldChanged() = tvUpdate.onCastActivity()
        },
        loadCarried = { withContext(Dispatchers.IO) { AssetCarriedTvBuild.load(appContext.assets) } },
        knownTvs = {
            val found = nsd.devices.value
            // The address a TV announces now wins over the one its pairing was stored with.
            val last = store.last()?.takeIf { pairing -> found.none { it.tvId == pairing.tvId } }
            (found.map { KnownTv(it.name, it.host) } + listOfNotNull(last).map { KnownTv(it.name, it.host) })
                .distinctBy { it.host }
        },
        log = { FlickLog.i("tvsetup", it) },
    )

    val tvSetupState: StateFlow<TvSetupState> = tvSetup.state

    fun openTvSetup() = tvSetup.openScreen()

    fun tvSetupShown() = tvSetup.screenShown()

    fun closeTvSetup() = tvSetup.screenClosed()

    fun setTvSetupOpenWhenDone(on: Boolean) = tvSetup.setOpenWhenDone(on)

    fun setTvSetupTurnOffWhenDone(on: Boolean) = tvSetup.setTurnOffWhenDone(on)

    fun pairTvForSetup(service: DiscoveredAdbService, code: String): TvSetupInputError? = tvSetup.pairWith(service, code)

    fun pairTvForSetupManually(host: String, port: String, code: String): TvSetupInputError? =
        tvSetup.pairManually(host, port, code)

    fun enterTvSetupConnectPort(port: String): TvSetupInputError? = tvSetup.enterConnectPort(port)

    fun confirmTvSetupReinstall() = tvSetup.confirmReinstall()

    fun declineTvSetupReinstall() = tvSetup.declineReinstall()

    fun cancelTvSetup() = tvSetup.cancel()

    fun resetTvSetup() = tvSetup.reset()

    /**
     * This phone updating itself from GitHub Releases. Null in every build but a non-Play
     * release, so R8 removes the whole of `selfupdate` from the others.
     */
    internal val selfUpdate: SelfUpdateController? = if (BuildConfig.SELF_UPDATE) {
        SelfUpdates.create(
            appContext,
            scope,
            object : SelfUpdatePhone {
                override fun busy() = tvWorkBlockedByCast() || tvUpdate.holdsCasts() || tvSetup.holdsCasts()
                override fun tvInUse() = control.connection.value == ConnectionStatus.CONNECTED ||
                    tvLibrary.linkOpen() || pairingJob?.isActive == true || blockJob?.isActive == true ||
                    knockResumeJob?.isActive == true
                override fun foreground() = this@CastCoordinator.foreground
            },
        )
    } else {
        null
    }

    /**
     * Update contract §9: while an update is sent or its outcome awaited this phone starts no
     * cast. The tap lands on Settings, whose update panel says what the TV is doing. TV setup
     * holds casts the same way, from pairing until it ends.
     */
    private fun castHeldForTvUpdate(): Boolean {
        if (selfUpdate?.holdsCasts() == true) {
            FlickLog.i("cast", "start refused reason=self_update")
            openSettings()
            return true
        }
        if (tvSetup.holdsCasts()) {
            FlickLog.i("cast", "start refused reason=tv_setup")
            openSettings()
            tvSetup.openScreen()
            return true
        }
        if (!tvUpdate.holdsCasts()) return false
        FlickLog.i("cast", "start refused reason=tv_update")
        openSettings()
        return true
    }

    init {
        scope.launch {
            control.connection.collect { status ->
                tvUpdate.onControl(status == ConnectionStatus.CONNECTED && control.authenticatedEndpoint() != null)
            }
        }
        scope.launch {
            combine(_castingItem, _castStart, _reattaching) { _, _, _ -> Unit }
                .collect { tvUpdate.onCastActivity() }
        }
        selfUpdate?.let { updater ->
            scope.launch {
                merge(_castingItem, _castStart, _reattaching, tvUpdate.state, tvSetup.state, control.connection)
                    .collect { updater.refresh() }
            }
        }
    }

    private class SilentResumeRun(val tvId: String, val kind: SilentResumeKind) {
        var lateHint: String? = null

        /** A knock, or the prompt a knock raised, reached this run after it began. */
        var knocked = false
    }

    private companion object {
        const val NSD_RESNAPSHOT_MS = 1_500L
        const val MAX_RESUME_CANDIDATES = 4
        const val MAX_PAIR_REBIND_CANDIDATES = 3
        const val PAIR_REBIND_BUDGET_MS = 4_000L
        const val SUBTITLE_RETARGET_MS = 3_000L
        /** A rebind is a stop and a start on one thread; ten looks cover it with room over. */
        const val RELISTEN_PROBES = 10
        const val RELISTEN_PROBE_INTERVAL_MS = 200L
        /** Denials that describe the TV's momentary state, not the stored credential. */
        val TRANSIENT_DENIALS = setOf("surface", "locked", "busy", "storage")
    }
}

/** Compatibility source alias for screens while all ownership is application scoped. */
typealias FlickController = CastCoordinator
