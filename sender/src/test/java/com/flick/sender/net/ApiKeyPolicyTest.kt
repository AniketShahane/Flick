package com.flick.sender.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApiKeyPolicyTest {

    @Test fun aKeyedBuildUsesItsOwnKey() {
        assertEquals("built", ApiKeyPolicy.resolve("built", "stored"))
        assertEquals("built", ApiKeyPolicy.resolve(" built\n", null))
    }

    @Test fun aKeylessBuildFallsBackToTheStoredKey() {
        assertEquals("stored", ApiKeyPolicy.resolve("", "stored"))
        assertEquals("stored", ApiKeyPolicy.resolve("  ", " stored "))
    }

    @Test fun noKeyAnywhereIsEmpty() {
        assertEquals("", ApiKeyPolicy.resolve("", null))
        assertEquals("", ApiKeyPolicy.resolve("", ""))
    }

    @Test fun aNewOrChangedKeyIsStored() {
        assertEquals("built", ApiKeyPolicy.toStore("built", null))
        assertEquals("rotated", ApiKeyPolicy.toStore(" rotated ", "built"))
    }

    @Test fun anUnchangedOrEmptyKeyWritesNothing() {
        assertNull(ApiKeyPolicy.toStore("built", "built"))
        assertNull(ApiKeyPolicy.toStore("", "built"))
        assertNull(ApiKeyPolicy.toStore("   ", null))
    }

    @Test fun theSourceNamesWhereTheKeyInUseCameFrom() {
        assertEquals(ApiKeyOrigin.BUNDLED, ApiKeyPolicy.source("built", "stored"))
        assertEquals(ApiKeyOrigin.STORED, ApiKeyPolicy.source("  ", "stored"))
        assertEquals(ApiKeyOrigin.NONE, ApiKeyPolicy.source("", null))
        assertEquals(ApiKeyOrigin.NONE, ApiKeyPolicy.source("", "  "))
    }
}
