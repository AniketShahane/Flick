package com.flick.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppStartLineTest {

    @Test fun aProcessTheActivityStartedIsCold() {
        val fields = AppStartLine.fields(AppStart.ACTIVITY, 1_000L, 1_400L, 2_250L, 512).toMap()
        assertEquals("cold", fields["kind"])
        assertEquals(1_250L, fields["first_frame_ms"])
        assertEquals(850L, fields["create_to_frame_ms"])
        assertEquals(512, fields["version_code"])
        assertFalse(fields.containsKey("first"))
    }

    @Test fun aProcessAnotherEntryStartedIsReusedAndSaysWhichOne() {
        val fields = AppStartLine.fields(AppStart.REPLACED_RECEIVER, 1_000L, 61_000L, 61_900L, 512).toMap()
        assertEquals("process_reused", fields["kind"])
        assertEquals("replaced_receiver", fields["first"])
        assertFalse("a reused process's age is not a start time", fields.containsKey("first_frame_ms"))
        assertEquals(900L, fields["create_to_frame_ms"])
    }

    @Test fun everyFieldFitsTheJournalGrammar() {
        for (entry in listOf(null, AppStart.ACTIVITY, AppStart.SERVICE, AppStart.WAKE_ACTIVITY, AppStart.INSTALL_RECEIVER, AppStart.REPLACED_RECEIVER)) {
            val line = JournalLine.format(0L, "app_start", AppStartLine.fields(entry, 0L, 1L, 2L, 1))
            assertFalse(line, line.contains(JournalLine.INVALID))
        }
    }
}
