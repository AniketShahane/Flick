package com.flick.sender.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastQueuePolicyTest {
    @Test fun aFilmBehindALiveDialIsQueued() {
        assertTrue(CastQueuePolicy.queued(pending = true, probeRunning = false, runActive = true))
    }

    @Test fun aLivenessCheckIsQueuedWhateverElseHolds() {
        assertTrue(CastQueuePolicy.queued(pending = true, probeRunning = true, runActive = true))
        assertTrue(CastQueuePolicy.queued(pending = false, probeRunning = true, runActive = true))
    }

    @Test fun aFilmLeftBehindAnEndedRunIsNotQueued() {
        // A superseded resume, or one that ended on the repair face, never clears its film;
        // the page that showed it as sending must still give the pad back.
        assertFalse(CastQueuePolicy.queued(pending = true, probeRunning = false, runActive = false))
    }

    @Test fun aRunWithNothingQueuedIsNotQueued() {
        assertFalse(CastQueuePolicy.queued(pending = false, probeRunning = false, runActive = true))
        assertFalse(CastQueuePolicy.queued(pending = false, probeRunning = false, runActive = false))
    }
}
