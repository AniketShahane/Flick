package com.flick.receiver.subtitles

import android.content.Context
import com.flick.receiver.net.OnlineSubtitleFailure
import com.flick.receiver.net.OnlineSubtitleLanguage
import com.flick.receiver.net.OnlineSubtitleResult
import com.flick.receiver.net.PhoneFetchReply
import com.flick.receiver.net.PhoneSearchReply
import com.flick.receiver.net.PhoneSubtitleClient
import com.flick.receiver.net.PhoneSubtitleRoutes
import com.flick.receiver.util.IncidentJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/** The cast the search belongs to: its id and the media URL the routes are derived from. */
data class OnlineSubtitleCast(val castId: String, val mediaUrl: String)

/** The phone side of the feature, as the state holder needs it. */
interface OnlineSubtitleSource {
    suspend fun search(mediaUrl: String, lang: String?): PhoneSearchReply
    suspend fun fetch(mediaUrl: String, id: String): PhoneFetchReply
}

class PhoneOnlineSubtitleSource(private val client: PhoneSubtitleClient = PhoneSubtitleClient()) : OnlineSubtitleSource {
    override suspend fun search(mediaUrl: String, lang: String?) = client.search(mediaUrl, lang)
    override suspend fun fetch(mediaUrl: String, id: String) = client.fetch(mediaUrl, id)
}

/** Where the TV remembers the language last chosen in the Find subtitles panel. */
interface SubtitleLanguageStore {
    fun load(): String?
    fun save(code: String)
}

class SubtitleLanguagePrefs(context: Context) : SubtitleLanguageStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun load(): String? = prefs.getString(KEY_LANGUAGE, null)

    override fun save(code: String) {
        prefs.edit().putString(KEY_LANGUAGE, code).apply()
    }

    private companion object {
        const val PREFS = "flick_subtitle_search"
        const val KEY_LANGUAGE = "language"
    }
}

/** What the Find subtitles panel is doing. */
sealed interface OnlineSubtitlePhase {
    data object Idle : OnlineSubtitlePhase
    data object Searching : OnlineSubtitlePhase
    data object Results : OnlineSubtitlePhase

    /** [duringFetch] keeps the results on screen: only the pick failed. */
    data class Failed(val reason: OnlineSubtitleFailure, val duringFetch: Boolean) : OnlineSubtitlePhase
    data class Downloading(val id: String) : OnlineSubtitlePhase
    data class Attached(val label: String?) : OnlineSubtitlePhase
}

data class OnlineSubtitleState(
    val phase: OnlineSubtitlePhase = OnlineSubtitlePhase.Idle,
    /** The language asked for: a phone code once one was chosen, else the TV's own tag. */
    val language: String = "",
    /** The phone's code for what it actually searched, once it has answered. */
    val searchedLanguage: String? = null,
    val languages: List<OnlineSubtitleLanguage> = emptyList(),
    val results: List<OnlineSubtitleResult> = emptyList(),
) {
    /** The phone's name for the language, else null while it has not said. */
    val languageName: String?
        get() = languages.firstOrNull { it.code.equals(searchedLanguage ?: language, ignoreCase = true) }?.name
}

/**
 * The TV's half of tv-subtitle-search.md §5: one search and one fetch in flight,
 * results kept per language for the rest of the cast, everything dropped when the
 * cast changes or ends.
 *
 * [currentCast] is read at every request, so a request always goes to the cast that
 * is playing now; a different cast id first resets everything held for the old one.
 * Main-thread only, like the session it reads.
 */
class OnlineSubtitleSearch(
    private val scope: CoroutineScope,
    private val source: OnlineSubtitleSource,
    private val store: SubtitleLanguageStore,
    private val currentCast: () -> OnlineSubtitleCast?,
    private val systemLanguage: () -> String = { Locale.getDefault().toLanguageTag() },
    /** Where each search's and download's `subtitle_load` goes (log-upload §3). */
    private val journal: (List<Pair<String, Any?>>) -> Unit = { IncidentJournal.record("subtitle_load", *it.toTypedArray()) },
) {
    private val mutableState = MutableStateFlow(OnlineSubtitleState(language = initialLanguage()))
    val state: StateFlow<OnlineSubtitleState> = mutableState.asStateFlow()

    private var castId: String? = null
    private val cache = mutableMapOf<String, PhoneSearchReply.Ok>()
    private var languages: List<OnlineSubtitleLanguage> = emptyList()
    private var searchJob: Job? = null
    private var fetchJob: Job? = null

    /** The panel opened: show what is cached for the language, else search it. */
    fun open() {
        val cast = syncCast() ?: return fail(OnlineSubtitleFailure.Unavailable, duringFetch = false)
        if (fetchJob?.isActive == true) return
        val language = mutableState.value.language
        val cached = cache[key(language)]
        when {
            cached != null -> showResults(cached)
            searchJob?.isActive == true -> Unit
            else -> startSearch(cast, language)
        }
    }

    /** A language picked from the panel's list: remembered on this TV, then searched. */
    fun chooseLanguage(code: String) {
        if (!PhoneSubtitleRoutes.isLanguageTag(code)) return
        if (fetchJob?.isActive == true) return
        store.save(code)
        mutableState.value = mutableState.value.copy(language = code)
        val cast = syncCast() ?: return fail(OnlineSubtitleFailure.Unavailable, duringFetch = false)
        val cached = cache[key(code)]
        if (cached != null) {
            searchJob?.cancel()
            showResults(cached)
        } else {
            startSearch(cast, code)
        }
    }

    /** Try again after a failed search: asks the phone afresh, skipping the cache. */
    fun retry() {
        if (fetchJob?.isActive == true) return
        val cast = syncCast() ?: return fail(OnlineSubtitleFailure.Unavailable, duringFetch = false)
        val language = mutableState.value.language
        cache.remove(key(language))
        startSearch(cast, language)
    }

    /** One pick at a time; a second one while a download runs is ignored. */
    fun pick(id: String) {
        if (fetchJob?.isActive == true) return
        val cast = syncCast() ?: return fail(OnlineSubtitleFailure.Unavailable, duringFetch = true)
        if (mutableState.value.results.none { it.id == id }) return
        searchJob?.cancel()
        mutableState.value = mutableState.value.copy(phase = OnlineSubtitlePhase.Downloading(id))
        val language = mutableState.value.language
        fetchJob = scope.launch {
            val reply = source.fetch(cast.mediaUrl, id)
            if (castId != cast.castId) return@launch
            journal(
                when (reply) {
                    is PhoneFetchReply.Attached -> SubtitleLoad.fields(SOURCE, "download", SubtitleLoad.formatOfLabel(reply.label), SubtitleLoad.OK)
                    is PhoneFetchReply.Failed -> SubtitleLoad.fields(SOURCE, "download", "unknown", SubtitleLoad.FAIL, reply.reason.name)
                },
            )
            when (reply) {
                is PhoneFetchReply.Attached -> mutableState.value =
                    mutableState.value.copy(phase = OnlineSubtitlePhase.Attached(reply.label))
                is PhoneFetchReply.Failed -> if (reply.reason == OnlineSubtitleFailure.UnknownId) {
                    // The phone keeps only its last few searches; this list outlived them.
                    cache.remove(key(language))
                    fetchJob = null
                    startSearch(cast, language)
                } else {
                    fail(reply.reason, duringFetch = true)
                }
            }
        }
    }

    /** The panel has acted on [OnlineSubtitlePhase.Attached]; the results stay for a reopen. */
    fun acknowledgeAttached() {
        if (mutableState.value.phase is OnlineSubtitlePhase.Attached) {
            mutableState.value = mutableState.value.copy(phase = OnlineSubtitlePhase.Results)
        }
    }

    /** The playing cast changed (or ended, with null): nothing of the old one survives. */
    fun onCastChanged(newCastId: String?) {
        if (newCastId == castId) return
        reset(newCastId)
    }

    private fun syncCast(): OnlineSubtitleCast? {
        val cast = currentCast()
        if (cast?.castId != castId) reset(cast?.castId)
        return cast
    }

    private fun reset(newCastId: String?) {
        searchJob?.cancel(); searchJob = null
        fetchJob?.cancel(); fetchJob = null
        cache.clear()
        languages = emptyList()
        castId = newCastId
        mutableState.value = OnlineSubtitleState(language = mutableState.value.language)
    }

    private fun startSearch(cast: OnlineSubtitleCast, language: String) {
        searchJob?.cancel()
        mutableState.value = mutableState.value.copy(
            phase = OnlineSubtitlePhase.Searching,
            searchedLanguage = null,
            results = emptyList(),
        )
        searchJob = scope.launch {
            val reply = source.search(cast.mediaUrl, language)
            if (castId != cast.castId || mutableState.value.language != language) return@launch
            journal(
                when (reply) {
                    is PhoneSearchReply.Ok -> SubtitleLoad.fields(
                        SOURCE,
                        "search",
                        "unknown",
                        if (reply.results.isEmpty()) SubtitleLoad.NONE else SubtitleLoad.OK,
                        SubtitleLoad.NONE,
                        "results" to reply.results.size,
                    )
                    is PhoneSearchReply.Failed -> SubtitleLoad.fields(SOURCE, "search", "unknown", SubtitleLoad.FAIL, reply.reason.name)
                },
            )
            when (reply) {
                is PhoneSearchReply.Ok -> {
                    cache[key(language)] = reply
                    cache[key(reply.lang)] = reply
                    if (reply.languages.isNotEmpty()) languages = reply.languages
                    showResults(reply)
                }
                is PhoneSearchReply.Failed -> fail(reply.reason, duringFetch = false)
            }
        }
    }

    private fun showResults(reply: PhoneSearchReply.Ok) {
        mutableState.value = mutableState.value.copy(
            phase = OnlineSubtitlePhase.Results,
            searchedLanguage = reply.lang,
            languages = languages,
            results = reply.results,
        )
    }

    private fun fail(reason: OnlineSubtitleFailure, duringFetch: Boolean) {
        val current = mutableState.value
        mutableState.value = current.copy(
            phase = OnlineSubtitlePhase.Failed(reason, duringFetch),
            results = if (duringFetch) current.results else emptyList(),
            languages = languages,
        )
    }

    private fun initialLanguage(): String =
        store.load()?.takeIf(PhoneSubtitleRoutes::isLanguageTag)
            ?: systemLanguage().takeIf(PhoneSubtitleRoutes::isLanguageTag)
            ?: "en"

    private fun key(language: String) = language.lowercase(Locale.ROOT)

    private companion object {
        const val SOURCE = SubtitleLoad.OPENSUBTITLES
    }
}
