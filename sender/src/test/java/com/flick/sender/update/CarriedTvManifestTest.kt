package com.flick.sender.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarriedTvManifestTest {

    private val sha = "0123456789abcdef".repeat(4)

    @Test
    fun theBuildScriptsManifestParses() {
        assertEquals(
            CarriedTvManifest(1244, "1.0.1244", 13_631_488L, sha),
            CarriedTvManifest.parse("""{"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"$sha"}"""),
        )
    }

    @Test
    fun anythingOutsideTheOfferLimitsHidesTheFeature() {
        val bad = listOf(
            "",
            "{}",
            "not json",
            """{"versionCode":1244,"versionName":"1.0.1244","size":13631488}""",
            """{"versionCode":0,"versionName":"1.0.0","size":1,"sha256":"$sha"}""",
            """{"versionCode":2147483648,"versionName":"1.0.0","size":1,"sha256":"$sha"}""",
            """{"versionCode":"1244","versionName":"1.0.1244","size":13631488,"sha256":"$sha"}""",
            """{"versionCode":1244.0,"versionName":"1.0.1244","size":13631488,"sha256":"$sha"}""",
            """{"versionCode":1244,"versionName":"","size":13631488,"sha256":"$sha"}""",
            """{"versionCode":1244,"versionName":"${"9".repeat(65)}","size":13631488,"sha256":"$sha"}""",
            """{"versionCode":1244,"versionName":"1.0.1244","size":0,"sha256":"$sha"}""",
            """{"versionCode":1244,"versionName":"1.0.1244","size":268435457,"sha256":"$sha"}""",
            """{"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"${sha.uppercase()}"}""",
            """{"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"${sha.drop(1)}"}""",
            """{"versionCode":1244,"versionCode":1245,"versionName":"1.0.1244","size":13631488,"sha256":"$sha"}""",
        )
        for (text in bad) assertNull(text, CarriedTvManifest.parse(text))
    }

    @Test
    fun theLargestOfferTheTvTakesIsAccepted() {
        assertEquals(
            268_435_456L,
            CarriedTvManifest.parse("""{"versionCode":1,"versionName":"1.0.1","size":268435456,"sha256":"$sha"}""")?.size,
        )
    }
}
