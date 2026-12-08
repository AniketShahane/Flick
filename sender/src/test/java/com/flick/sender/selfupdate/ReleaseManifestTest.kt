package com.flick.sender.selfupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseManifestTest {

    private val sha = "0123456789abcdef".repeat(4)
    private val commit = "89abcdef01".repeat(4)
    private val signerSha = "fedcba9876543210".repeat(4)

    private fun json(
        schema: String = "1",
        versionCode: String = "1250",
        versionName: String = "\"1.0.1250\"",
        commit: String = "\"${this.commit}\"",
        apk: String = "\"flick-phone.apk\"",
        size: String = "20971520",
        sha256: String = "\"$sha\"",
        signer: String = "\"$signerSha\"",
        extra: String = "",
    ) = """{"schema":$schema,"versionCode":$versionCode,"versionName":$versionName,"commit":$commit,"apk":$apk,"size":$size,"sha256":$sha256,"signer":$signer$extra}"""

    private fun parse(text: String) = ReleaseManifestFormat.parse(text.toByteArray(Charsets.UTF_8))

    @Test fun parsesTheContractExample() {
        assertEquals(ReleaseManifest(1250, "1.0.1250", commit, 20_971_520, sha, signerSha), parse(json()))
    }

    @Test fun ignoresUnknownMembersAndWhitespace() {
        assertNotNull(parse(json(extra = ""","notes":"x"""")))
        assertNotNull(parse("\n " + json() + " \n"))
    }

    @Test fun rejectsAnyOtherSchema() {
        assertNull(parse(json(schema = "2")))
        assertNull(parse(json(schema = "0")))
        assertNull(parse(json(schema = "\"1\"")))
        assertNull(parse(json(schema = "1.0")))
        assertNull(parse(json().replace("\"schema\":1,", "")))
    }

    @Test fun rejectsNonPositiveOrNonIntegerVersionCodes() {
        for (bad in listOf("0", "-1", "1.5", "1e3", "\"1250\"", "2147483648", "99999999999999999999", "null")) {
            assertNull(bad, parse(json(versionCode = bad, versionName = "\"1.0.$bad\"")))
        }
    }

    @Test fun versionNameMustBeTheBuildNumber() {
        assertNull(parse(json(versionName = "\"1.0.1249\"")))
        assertNull(parse(json(versionName = "\"1.0.1250 \"")))
        assertNull(parse(json(versionName = "\"2.0.1250\"")))
        assertNull(parse(json(versionName = "1250")))
    }

    @Test fun commitMustBeFortyLowercaseHex() {
        assertNull(parse(json(commit = "\"${commit.uppercase()}\"")))
        assertNull(parse(json(commit = "\"${commit.drop(1)}\"")))
        assertNull(parse(json(commit = "\"${commit}0\"")))
        assertNull(parse(json(commit = "\"${commit.dropLast(1)}g\"")))
    }

    @Test fun apkMustBeExactlyThePhoneAsset() {
        assertNull(parse(json(apk = "\"flick-tv.apk\"")))
        assertNull(parse(json(apk = "\"../flick-phone.apk\"")))
        assertNull(parse(json(apk = "\"https://example.com/flick-phone.apk\"")))
        assertNull(parse(json(apk = "\"FLICK-PHONE.APK\"")))
    }

    @Test fun sizeMustBeOneByteToSixtyFourMebibytes() {
        assertNotNull(parse(json(size = "1")))
        assertNotNull(parse(json(size = "67108864")))
        assertNull(parse(json(size = "0")))
        assertNull(parse(json(size = "-5")))
        assertNull(parse(json(size = "67108865")))
        assertNull(parse(json(size = "\"1024\"")))
    }

    @Test fun sha256MustBeSixtyFourLowercaseHex() {
        assertNull(parse(json(sha256 = "\"${sha.uppercase()}\"")))
        assertNull(parse(json(sha256 = "\"${sha.drop(2)}\"")))
        assertNull(parse(json(sha256 = "\"${sha}00\"")))
        assertNull(parse(json(sha256 = "null")))
    }

    @Test fun signerIsRequiredAndSixtyFourLowercaseHex() {
        assertNull(parse(json().replace(",\"signer\":\"$signerSha\"", "")))
        assertNull(parse(json(signer = "\"${signerSha.uppercase()}\"")))
        assertNull(parse(json(signer = "\"${signerSha.drop(2)}\"")))
        assertNull(parse(json(signer = "null")))
        assertNull(parse(json(signer = "[\"$signerSha\"]")))
    }

    @Test fun rejectsHostileDocuments() {
        assertNull(parse(""))
        assertNull(parse("[]"))
        assertNull(parse("null"))
        assertNull(parse(json() + "{}"))
        assertNull(parse(json() + ","))
        assertNull(parse(json(extra = ""","schema":1""")))
        assertNull(parse(json().replace("\"schema\"", "'schema'")))
        assertNull(parse("﻿" + json()))
        assertNull(parse(json(extra = ",\"deep\":" + "[".repeat(100) + "]".repeat(100))))
        assertNull(parse(json(extra = ",\"pad\":\"" + "a".repeat(4_096) + "\"")))
    }

    @Test fun capsTheBodyAtFourKibibytes() {
        val padded = json(extra = ",\"pad\":\"" + "a".repeat(4_096 - json().length - 10) + "\"")
        assertEquals(4_095, padded.length)
        assertNotNull(parse(padded))
        assertNull(ReleaseManifestFormat.parse(ByteArray(4_097) { ' '.code.toByte() }))
    }

    @Test fun rejectsInvalidUtf8() {
        val bytes = json(extra = ",\"x\":\"é\"").toByteArray(Charsets.UTF_8)
        assertNotNull(ReleaseManifestFormat.parse(bytes))
        val broken = bytes.copyOf().also { it[it.size - 4] = 0xC3.toByte(); it[it.size - 3] = 0x28 }
        assertNull(ReleaseManifestFormat.parse(broken))
    }

    @Test fun urlsNameTheLatestManifestAndTheTaggedApk() {
        assertEquals(
            "https://github.com/owner/repo/releases/latest/download/flick-phone.json",
            SelfUpdateUrls.manifest("owner/repo"),
        )
        assertEquals(
            "https://github.com/owner/repo/releases/download/build-1250/flick-phone.apk",
            SelfUpdateUrls.apk("owner/repo", 1250),
        )
    }
}
