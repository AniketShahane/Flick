package com.flick.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UiErrorTest {

    @Test fun theLineNamesTheScreenTheStringAndTheCause() {
        val line = JournalLine.format(0L, "ui_error", UiError.fields("find_subtitles", "find_subtitles_error_unreachable", "Unreachable"))
        assertEquals("1970-01-01T00:00:00.000Z ui_error where=find_subtitles what=find_subtitles_error_unreachable cause=Unreachable", line)
    }

    @Test fun anEmptyCauseIsNone() {
        assertEquals("none", UiError.fields("pair", "pair_locked", "").toMap()["cause"])
    }

    @Test fun aCauseIsTheExceptionsSimpleName() {
        assertEquals("IllegalStateException", UiError.causeOf(IllegalStateException("with a path /sdcard/x")))
        assertEquals("none", UiError.causeOf(null))
        val anonymous = object : RuntimeException() {}
        assertEquals("none", UiError.causeOf(anonymous))
    }

    /** Every string wired to `ui_error` fits the token grammar, so none is ever written as `invalid`. */
    @Test fun everyWiredEntryNameIsAValidToken() {
        for (name in WIRED) {
            val line = JournalLine.format(0L, "ui_error", UiError.fields("x", name, "none"))
            assertFalse(name, line.contains(JournalLine.INVALID))
        }
    }

    private companion object {
        val WIRED = listOf(
            "error_video_codec_title", "error_video_format_title", "error_hdr_title", "error_container_title",
            "error_malformed_title", "error_decoder_title", "error_decoder_taken_title", "error_audio_output_title",
            "error_startup_title", "error_refused_title", "error_not_serving_title", "error_unreachable_title",
            "error_unreachable_title_beforestart", "error_link_lost_title", "error_tv_network_title",
            "error_picture_stopped_title", "error_stopped_title",
            "idle_wake_hint", "idle_wake_hint_not_running", "idle_wake_hint_not_found", "idle_wake_hint_refused",
            "idle_wake_hint_no_link",
            "find_subtitles_error_phone_too_old", "find_subtitles_error_unreachable", "find_subtitles_error_no_key",
            "find_subtitles_error_offline", "find_subtitles_error_bad_key", "find_subtitles_error_rate",
            "find_subtitles_error_quota", "find_subtitles_error_link", "find_subtitles_error_too_large",
            "find_subtitles_error_not_saved", "find_subtitles_error_unreadable", "find_subtitles_error_busy",
            "find_subtitles_error_stale", "find_subtitles_error_unavailable",
            "audio_silent_title", "notice_audio_restart_title", "notice_subtitle_dropped_title",
            "notice_turn_unavailable_description", "notice_reconnecting_title", "buffering_stalled_title",
            "pair_save_failed_title", "pair_locked", "pair_sealed_title", "pair_resume_failed_title",
            "pair_bind_failed_title", "pair_not_site_local_title", "pair_not_discoverable",
            "rename_save_failed", "settings_open_blocked", "update_settings_fallback",
            "update_failed_check", "update_failed_storage", "update_failed_timeout", "update_failed_cancelled",
            "update_failed_install", "update_failed_stopped", "update_blocked_title",
            "libui_failed_not_on_phone", "libui_failed_setting_off", "libui_failed_busy", "libui_failed_cant_open",
            "libui_failed_background", "libui_failed_no_answer", "libui_failed_did_not_start", "libui_failed_offline",
            "libui_reconnecting",
        )
    }
}
