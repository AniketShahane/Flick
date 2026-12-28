package com.flick.receiver.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The audio listing, read off real Media3 [Tracks] the way `onTracksChanged` hands
 * them over, and the pick / re-application rules that run against it.
 */
class AudioTrackInfoTest {

    @Test fun everyAudioTrackIsListedInMediaOrderAcrossGroupsAndOtherTypesAreSkipped() {
        val tracks = Tracks(
            listOf(
                group(C.TRACK_TYPE_VIDEO, video()),
                group(C.TRACK_TYPE_AUDIO, audio("hi", MimeTypes.AUDIO_E_AC3, 6), selected = 0),
                group(C.TRACK_TYPE_TEXT, Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()),
                group(
                    C.TRACK_TYPE_AUDIO,
                    audio("en", MimeTypes.AUDIO_AAC, 2, label = "Director's commentary"),
                    // One group never mixes languages (TrackGroup refuses it), so the
                    // second track of a group shares the first's.
                    audio("en", MimeTypes.AUDIO_DTS, 6),
                    supported = booleanArrayOf(true, false),
                ),
            ),
        )

        val listing = audioTracksFrom(tracks)

        assertEquals(listOf(0, 1, 2), listing.map { it.index })
        assertEquals(listOf(1, 3, 3), listing.map { it.groupIndex })
        assertEquals(listOf(0, 0, 1), listing.map { it.trackIndex })
        assertEquals(listOf("hi", "en", "en"), listing.map { it.language })
        assertEquals(listOf(null, "Director's commentary", null), listing.map { it.label })
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_DTS), listing.map { it.mimeType })
        assertEquals(listOf(6, 2, 6), listing.map { it.channelCount })
        // Unsupported tracks are listed, unlike unrenderable subtitles: the viewer is
        // told the DTS commentary exists and cannot play here.
        assertEquals(listOf(true, true, false), listing.map { it.supported })
        assertEquals(listOf(true, false, false), listing.map { it.selected })
    }

    @Test fun moreThanSixteenTracksAreAllListedTheWireCapsThemNotTheReading() {
        val formats = (0 until 20).map { audio("en", MimeTypes.AUDIO_AAC, 2) }.toTypedArray()
        val listing = audioTracksFrom(Tracks(listOf(group(C.TRACK_TYPE_AUDIO, *formats, selected = 18))))
        assertEquals(20, listing.size)
        assertEquals(18, listing.single { it.selected }.index)
    }

    @Test fun absentFieldsStayAbsentRatherThanInvented() {
        // A sample MIME is what makes Media3 call the group audio at all.
        val bare = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
        val track = audioTracksFrom(Tracks(listOf(group(C.TRACK_TYPE_AUDIO, bare)))).single()
        assertNull(track.language)
        assertNull(track.label)
        assertEquals(Format.NO_VALUE, track.channelCount)
        assertFalse(track.selected)
    }

    @Test fun aFilmWithNoAudioHasAnEmptyListing() {
        assertEquals(emptyList<AudioTrackInfo>(), audioTracksFrom(Tracks.EMPTY))
        assertEquals(emptyList<AudioTrackInfo>(), audioTracksFrom(Tracks(listOf(group(C.TRACK_TYPE_VIDEO, video())))))
    }

    @Test fun atMostOneTrackIsReportedSelected() {
        val tracks = Tracks(
            listOf(
                group(C.TRACK_TYPE_AUDIO, audio("en", MimeTypes.AUDIO_AAC, 2), selected = 0),
                group(C.TRACK_TYPE_AUDIO, audio("fr", MimeTypes.AUDIO_AAC, 2), selected = 0),
            ),
        )
        assertEquals(listOf(true, false), audioTracksFrom(tracks).map { it.selected })
    }

    // --- resolving an ordinal ------------------------------------------------------

    @Test fun anOrdinalResolvesToTheGroupAndTrackMediaHoldsNow() {
        val first = TrackGroup("1", audio("hi", MimeTypes.AUDIO_E_AC3, 6))
        val second = TrackGroup("2", audio("en", MimeTypes.AUDIO_AAC, 2), audio("en", MimeTypes.AUDIO_OPUS, 2))
        val tracks = Tracks(listOf(group(C.TRACK_TYPE_VIDEO, video()), audioGroup(first), audioGroup(second)))

        assertEquals(TrackSelectionOverride(first, 0), audioTrackOverride(tracks, 0))
        assertEquals(TrackSelectionOverride(second, 0), audioTrackOverride(tracks, 1))
        assertEquals(TrackSelectionOverride(second, 1), audioTrackOverride(tracks, 2))
        assertNull(audioTrackOverride(tracks, 3))
        assertNull(audioTrackOverride(tracks, -1))
    }

    /**
     * Why the choice is held as an ordinal. A reload that merges a sideloaded subtitle
     * renames every group (`MergingMediaPeriod` prefixes the child index), and Media3
     * matches an override by `TrackGroup` equality — so the override made before the
     * reload names a group that no longer exists, while the ordinal still resolves.
     */
    @Test fun anOverrideMadeBeforeAMergingReloadNoLongerMatchesButTheOrdinalStillResolves() {
        val english = audio("en", MimeTypes.AUDIO_AAC, 2)
        val hindi = audio("hi", MimeTypes.AUDIO_AAC, 2)
        val before = Tracks(listOf(audioGroup(TrackGroup("1", english)), audioGroup(TrackGroup("2", hindi))))
        val merged = Tracks(
            listOf(
                audioGroup(TrackGroup("0:1", english.buildUpon().setId("0:1").build())),
                audioGroup(TrackGroup("0:2", hindi.buildUpon().setId("0:2").build())),
                group(C.TRACK_TYPE_TEXT, Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()),
            ),
        )

        val stale = checkNotNull(audioTrackOverride(before, 1))
        val fresh = checkNotNull(audioTrackOverride(merged, 1))
        assertNotEquals(stale.mediaTrackGroup, fresh.mediaTrackGroup)
        assertEquals("0:2", fresh.mediaTrackGroup.id)
    }

    @Test fun theParametersForceTheTrackAndPreferItsLanguage() {
        val group = TrackGroup("1", audio("hi", MimeTypes.AUDIO_AAC, 2))
        val disabled = TrackSelectionParameters.DEFAULT.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()

        val params = audioTrackParameters(disabled, TrackSelectionOverride(group, 0), "hi")

        assertFalse(C.TRACK_TYPE_AUDIO in params.disabledTrackTypes)
        assertEquals(TrackSelectionOverride(group, 0), params.overrides[group])
        assertEquals(listOf("hi"), params.preferredAudioLanguages)
    }

    @Test fun anUndeterminedLanguageIsNeverPreferred() {
        val group = TrackGroup("1", audio("und", MimeTypes.AUDIO_AAC, 2))
        val base = TrackSelectionParameters.DEFAULT
        assertEquals(emptyList<String>(), audioTrackParameters(base, TrackSelectionOverride(group, 0), "und").preferredAudioLanguages)
        assertEquals(emptyList<String>(), audioTrackParameters(base, TrackSelectionOverride(group, 0), null).preferredAudioLanguages)
        assertEquals(emptyList<String>(), audioTrackParameters(base, TrackSelectionOverride(group, 0), " ").preferredAudioLanguages)
    }

    /**
     * Hindi first, then a track with no language: the Hindi preference must go with the
     * Hindi pick, or a rebuilt player opens on Hindi and the re-application blips back.
     */
    @Test fun aPickWithNoLanguageClearsThePreviousPicksPreference() {
        val hindi = TrackGroup("1", audio("hi", MimeTypes.AUDIO_AAC, 2))
        val unnamed = TrackGroup("2", audio(null, MimeTypes.AUDIO_AAC, 2))
        val first = audioTrackParameters(TrackSelectionParameters.DEFAULT, TrackSelectionOverride(hindi, 0), "hi")
        assertEquals(listOf("hi"), first.preferredAudioLanguages)

        for (language in listOf(null, "und", "")) {
            val second = audioTrackParameters(first, TrackSelectionOverride(unnamed, 0), language)
            assertEquals("language=$language", emptyList<String>(), second.preferredAudioLanguages)
            assertEquals(TrackSelectionOverride(unnamed, 0), second.overrides[unnamed])
        }
        // A pick with a language still replaces the previous one outright.
        val english = audioTrackParameters(first, TrackSelectionOverride(unnamed, 0), "en")
        assertEquals(listOf("en"), english.preferredAudioLanguages)
    }

    /** The end of a cast takes the override AND the language with it, and nothing else. */
    @Test fun clearingRemovesTheAudioOverrideAndLanguageButNotATextOverride() {
        val audio = TrackGroup("1", audio("hi", MimeTypes.AUDIO_AAC, 2))
        val text = TrackGroup("2", Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        val chosen = audioTrackParameters(TrackSelectionParameters.DEFAULT, TrackSelectionOverride(audio, 0), "hi")
            .buildUpon().setOverrideForType(TrackSelectionOverride(text, 0)).build()

        val cleared = clearedAudioTrackParameters(chosen)

        assertNull(cleared.overrides[audio])
        assertEquals(TrackSelectionOverride(text, 0), cleared.overrides[text])
        assertEquals(emptyList<String>(), cleared.preferredAudioLanguages)
    }

    // --- picks ----------------------------------------------------------------------

    @Test fun aPickResolvesAgainstTheLiveListing() {
        val listing = listOf(
            info(0, selected = true),
            info(1),
            info(2, supported = false),
        )
        assertEquals(AudioTrackPick.APPLY, audioTrackPick(1, listing))
        assertEquals(AudioTrackPick.ALREADY_SELECTED, audioTrackPick(0, listing))
        assertEquals(AudioTrackPick.UNSUPPORTED, audioTrackPick(2, listing))
        assertEquals(AudioTrackPick.UNKNOWN_INDEX, audioTrackPick(3, listing))
        assertEquals(AudioTrackPick.UNKNOWN_INDEX, audioTrackPick(-1, listing))
        assertEquals(AudioTrackPick.UNKNOWN_INDEX, audioTrackPick(0, emptyList()))
    }

    // --- the standing choice --------------------------------------------------------

    @Test fun noChoiceOrATransientEmptyListingDecidesNothing() {
        assertEquals(AudioChoiceAction.KEEP, audioChoiceAction(null, listOf(info(0, selected = true), info(1))))
        assertEquals(AudioChoiceAction.KEEP, audioChoiceAction(AudioTrackChoice(1, "en"), emptyList()))
    }

    @Test fun aChoiceThatIsAlreadyPlayingIsLeftAloneSoReapplicationCannotLoop() {
        assertEquals(AudioChoiceAction.KEEP, audioChoiceAction(AudioTrackChoice(1, "en"), listOf(info(0), info(1, selected = true))))
    }

    @Test fun aChoiceTheReloadDroppedIsReapplied() {
        assertEquals(AudioChoiceAction.REAPPLY, audioChoiceAction(AudioTrackChoice(1, "en"), listOf(info(0, selected = true), info(1))))
        // Nothing selected at all (a rebuilt player still choosing) is the same case.
        assertEquals(AudioChoiceAction.REAPPLY, audioChoiceAction(AudioTrackChoice(1, "en"), listOf(info(0), info(1))))
    }

    @Test fun aChoiceTheRouteCanNoLongerPlayIsForgotten() {
        assertEquals(
            AudioChoiceAction.FORGET,
            audioChoiceAction(AudioTrackChoice(1, "en"), listOf(info(0, selected = true), info(1, supported = false))),
        )
    }

    @Test fun aChoiceTheListingCannotResolveIsKeptRatherThanForgotten() {
        assertEquals(AudioChoiceAction.KEEP, audioChoiceAction(AudioTrackChoice(5, "en"), listOf(info(0, selected = true), info(1))))
    }

    // --- names --------------------------------------------------------------------

    @Test fun languagesAreNamedAsTheirOwnSpeakersWriteThem() {
        assertEquals("Español", audioTrackLanguageName("es"))
        assertEquals("English", audioTrackLanguageName("en"))
        assertNull(audioTrackLanguageName("und"))
        assertNull(audioTrackLanguageName(null))
        assertNull(audioTrackLanguageName(""))
    }

    @Test fun aTitleIsOneTrimmedLineOrNothing() {
        assertEquals("Director's commentary", audioTrackTitle("  Director's\ncommentary "))
        assertNull(audioTrackTitle("   "))
        assertNull(audioTrackTitle(null))
    }

    // --- fixtures -------------------------------------------------------------------

    private fun info(index: Int, selected: Boolean = false, supported: Boolean = true) = AudioTrackInfo(
        index = index, groupIndex = index, trackIndex = 0, language = "en", label = null,
        mimeType = MimeTypes.AUDIO_AAC, channelCount = 2, supported = supported, selected = selected,
    )

    private fun video() = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()

    private fun audio(language: String?, mime: String, channels: Int, label: String? = null) = Format.Builder()
        .setSampleMimeType(mime)
        .setLanguage(language)
        .setLabel(label)
        .setChannelCount(channels)
        .build()

    private fun audioGroup(trackGroup: TrackGroup) = Tracks.Group(
        trackGroup,
        false,
        IntArray(trackGroup.length) { C.FORMAT_HANDLED },
        BooleanArray(trackGroup.length),
    )

    private fun group(
        type: Int,
        vararg formats: Format,
        selected: Int = -1,
        supported: BooleanArray = BooleanArray(formats.size) { true },
    ): Tracks.Group {
        check(MimeTypes.getTrackType(formats.first().sampleMimeType) == type || formats.first().sampleMimeType == null)
        return Tracks.Group(
            TrackGroup(*formats),
            false,
            IntArray(formats.size) { if (supported[it]) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE },
            BooleanArray(formats.size) { it == selected },
        )
    }
}

class AudioTrackJournalTest {
    @org.junit.Test fun codecTokensAndChannels() {
        org.junit.Assert.assertEquals("eac3_joc", AudioTrackJournal.codec("audio/eac3-joc"))
        org.junit.Assert.assertEquals("mp4a_latm", AudioTrackJournal.codec("audio/mp4a-latm"))
        org.junit.Assert.assertEquals("unknown", AudioTrackJournal.codec(null))
        val track = AudioTrackInfo(0, 0, 0, "en", "Main", "audio/ac3", 6, true, true)
        val fields = AudioTrackJournal.fields("apply", "remote", track).toMap()
        org.junit.Assert.assertEquals("ac3", fields["codec"])
        org.junit.Assert.assertEquals(6, fields["channels"])
        org.junit.Assert.assertFalse(AudioTrackJournal.fields("no_player", "phone", null).toMap().containsKey("channels"))
        val line = com.flick.receiver.util.JournalLine.format(0L, "audio_track", AudioTrackJournal.fields("unknown_index", "phone", null))
        org.junit.Assert.assertFalse(line, line.contains(com.flick.receiver.util.JournalLine.INVALID))
    }
}
