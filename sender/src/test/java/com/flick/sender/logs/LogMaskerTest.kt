package com.flick.sender.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogMaskerTest {

    private val masker = LogMasker(mapOf("Living Room" to 1, "Den" to 2))

    private fun check(input: String, expected: String) = assertEquals(input, expected, masker.mask(input))

    @Test
    fun theContractVectors() {
        check("peer=192.168.1.20 port=8080", "peer=*.*.1.20 port=8080")
        check("connect failed 10.0.0.7:42421", "connect failed *.*.0.7:42421")
        check("version 1.0.396 build 1.2.3.4.5", "version 1.0.396 build 1.2.3.4.5")
        check("http://192.168.1.30:8080/v/abc?x=1", "http://*.*.1.30:8080")
        check("https://api.example.org/3/search?api_key=k", "https://api.example.org")
        check("name=Living Room state=resolved", "name=TV 1 state=resolved")
        check("fe80::1c2b:3cff:fe4d:5e6f%wlan0", "<ipv6>")
        check("aa:bb:cc:dd:ee:ff", "<mac>")
        check("02:15:03.120", "02:15:03.120")
        check("open /storage/emulated/0/Movies/a.mkv", "open <path>")
        check("GET /v/AbC123_-x status=206", "GET /v/<token> status=206")
    }

    @Test
    fun namesLongestFirstExactAndWholeWord() {
        val names = LogMasker(mapOf("Den" to 1, "Den TV" to 2, "TV" to 3, "den" to 4))
        assertEquals("TV 2 and TV 1", names.mask("Den TV and Den"))
        assertEquals("Denied by Golden", names.mask("Denied by Golden"))
        // Names under three characters are never replaced.
        assertEquals("on TV 4 TV", names.mask("on den TV"))
        assertEquals("name='TV 1'", names.mask("name='Den'"))
    }

    @Test
    fun timestampsAndVersionsSurvive() {
        check("2026-12-09T02:15:03.120Z I [ws] control lost EOFException", "2026-12-09T02:15:03.120Z I [ws] control lost EOFException")
        check("app: 1.0.1244", "app: 1.0.1244")
        check("Flick 1.0.1244 (1244), Android 15", "Flick 1.0.1244 (1244), Android 15")
        check("build 120.0.6099.230", "build 120.0.6099.230")
        check("zone: -05:00", "zone: -05:00")
        check("at com.flick.Foo.bar(Foo.kt:123)", "at com.flick.Foo.bar(Foo.kt:123)")
        check("std::vector android::hardware", "std::vector android::hardware")
        check("hash deadbeef cafe: ok", "hash deadbeef cafe: ok")
    }

    @Test
    fun logcatLines() {
        check(
            "2026-12-09 02:15:03.120 +0000  1234  5678 W System  : Socket to 192.168.1.30 closed",
            "2026-12-09 02:15:03.120 +0000  1234  5678 W System  : Socket to *.*.1.30 closed",
        )
        check(
            "2026-12-09 02:15:03.120  1234  5678 E Example : open failed: /sdcard/Download/x.mp4 (ENOENT)",
            "2026-12-09 02:15:03.120  1234  5678 E Example : open failed: <path> (ENOENT)",
        )
    }

    @Test
    fun urlsKeepOnlySchemeHostAndPort() {
        check("url=ws://192.168.1.30:42421/logs ok", "url=ws://*.*.1.30:42421 ok")
        check("see https://user:pw@example.org:8443/a#b", "see https://example.org:8443")
        check("\"http://10.1.2.3/v/tok\"", "\"http://*.*.2.3\"")
        check("file:///storage/emulated/0/a.mkv", "file://")
        check("content://media/external/video/media/42", "content://media")
        check("http://[fe80::1]:8080/x", "http://[<ipv6>]:8080")
    }

    @Test
    fun ipv4Edges() {
        check("10.0.0.7.", "*.*.0.7.")
        check("x.10.0.0.7", "x.*.*.0.7")
        check("(192.168.1.1)", "(*.*.1.1)")
        check("192.168.1.256", "192.168.1.256")
        check("192.168.01.1", "192.168.01.1")
        check("1.2.3.4.5.6", "1.2.3.4.5.6")
        check("a=1.2.3.4,b=5.6.7.8", "a=*.*.3.4,b=*.*.7.8")
    }

    @Test
    fun ipv6MacEmailAndPaths() {
        check("bound ::1 and 2001:db8::7334", "bound <ipv6> and <ipv6>")
        check("addr=2001:0db8:85a3:0000:0000:8a2e:0370:7334 up", "addr=<ipv6> up")
        check("addr=fe80::1: timeout", "addr=<ipv6>: timeout")
        check("mac AA-BB-CC-DD-EE-FF seen", "mac <mac> seen")
        check("from someone.else@example.com today", "from <email> today")
        check("at /data/user/0/com.flick.sender/files/x", "at <path>")
        check("at /data/data/com.flick.sender/x and /mnt/media_rw/ABCD/y", "at <path> and <path>")
        check("keep /system/lib/x.so and /proc/self", "keep /system/lib/x.so and /proc/self")
    }

    @Test
    fun ipv6Validation() {
        assertTrue(LogMasker.validIpv6("::1"))
        assertTrue(LogMasker.validIpv6("1:2:3:4:5:6:7:8"))
        assertFalse(LogMasker.validIpv6("1:2:3:4:5:6"))
        assertFalse(LogMasker.validIpv6("::"))
        assertFalse(LogMasker.validIpv6("1::2::3"))
        assertFalse(LogMasker.validIpv6("12345::1"))
    }
}
