"""Tests for flick_health.py on small synthetic logs (no real data).

Run: python3 -I -m unittest discover -s scripts/health -v
"""

import datetime as dt
import gzip
import hashlib
import json
import os
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True  # No __pycache__ left in scripts/health.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import flick_health as fh  # noqa: E402

BASE = dt.datetime(2026, 12, 21, 0, 0, 0, tzinfo=dt.timezone.utc)
SECRET = "Secret.Film-Title"


def t(hours=0.0, seconds=0.0, ms=0):
    value = BASE + dt.timedelta(hours=hours, seconds=seconds, milliseconds=ms)
    return value.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (value.microsecond // 1000)


def st(hours=0.0, seconds=0.0):
    value = BASE + dt.timedelta(hours=hours, seconds=seconds)
    return value.strftime("%Y-%m-%d %H:%M:%S.") + "%03d" % (value.microsecond // 1000)


def bid(hours):
    return (BASE + dt.timedelta(hours=hours)).strftime("%Y%m%dT%H%M%SZ")


def report(sections):
    out = []
    for name in fh.SECTIONS:
        out.append("== " + name)
        lines = sections.get(name)
        out.extend(lines if lines else ["(none)"])
    return out


def batch_text(batch_hours, devices, k=1, n=1, token="2027-06-01", tvs=None, gaps="none",
               phone_version=("1.0.500", 500)):
    lines = [
        "Flick log upload v1",
        "batch: " + bid(batch_hours),
        "part: %d/%d" % (k, n),
        "phone: Flick %s (%d), Android 16, Maker Model" % phone_version,
        "zone: -05:00",
        "token_expires: " + token,
    ]
    for tv, status in (tvs if tvs is not None else {"TV 1": "live, Flick 1.0.500 (500)"}).items():
        lines.append("%s: %s" % (tv, status))
    lines.append("gaps: " + gaps)
    lines.append("masked: addresses, names, links, paths, tokens")
    for device, sections in devices.items():
        lines.append("")
        lines.append("#### " + device)
        lines.extend(report(sections))
    return "\n".join(lines) + "\n"


def bundle_text(made_hours, devices):
    lines = [
        "Flick logs",
        "made: %s (phone zone -05:00)" % t(made_hours),
        "phone: Flick 1.0.500 (500), Android 16, Maker Model",
        "TV 1: live, Flick 1.0.500 (500), TV clock +2 s vs phone",
        "masked: addresses, names, links, paths",
    ]
    for device, sections in devices.items():
        lines.append("")
        lines.append("#### " + device)
        lines.extend(report(sections))
    return "\n".join(lines) + "\n"


def healthy_week():
    """Seven daily batches; one clean cast a day; no problems."""
    batches = []
    for day in range(7):
        h = day * 24
        phone = {
            "snapshot": ["app: 1.0.500", "version_code: 500", "now: " + t(h + 20)],
            "journal": [
                "%s app_start kind=cold first_frame_ms=400 version_code=500" % t(h + 1),
                "%s cast_start retry=none" % t(h + 2),
                "%s cast_ready startup_ms=1800" % t(h + 2, 2),
                "%s cast_end active=true" % t(h + 4),
                "%s cast_summary outcome=finished start_ms=1900 watched_s=7200 served_mb=900 reconnects=0 longest_drop_ms=0 tv_version=500" % t(h + 4),
                "%s log_upload result=ok files=1 batch_kb=40 outbox=0 token_days=150" % t(h + 5),
            ],
            "log": ["%s I [cast] started %s" % (t(h + 2), SECRET)],
        }
        tv = {
            "snapshot": ["app: 1.0.500", "version_code: 500"],
            "journal": [
                "%s cast_start cast=cA%d subtitle=false" % (t(h + 2, 1), day),
                "%s cast_ready cast=cA%d startup_ms=1200" % (t(h + 2, 2), day),
                "%s cast_end cast=cA%d reason=stopped" % (t(h + 4), day),
                "%s cast_summary outcome=stopped ttff_ms=1100 watched_s=7200 rebuffers=0 rebuffer_ms=0 dropped_frames=0 video=hevc hdr=dv height=2160 decoder=c2_mtk_dvhe peak_kbps=60000" % t(h + 4),
            ],
            "log": ["%s I [player] ready" % t(h + 2, 2)],
        }
        batches.append((h + 6, batch_text(h + 6, {"phone": phone, "TV 1": tv})))
    return batches


class Fixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = self.tmp.name

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, name, text, gz=None, raw=None):
        path = os.path.join(self.dir, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if raw is not None:
            data = raw
        elif gz if gz is not None else name.endswith(".gz"):
            data = gzip.compress(text.encode("utf-8"))
        else:
            data = text.encode("utf-8")
        with open(path, "wb") as handle:
            handle.write(data)
        return path

    def write_batch(self, hours, text, k=1, n=1):
        day = (BASE + dt.timedelta(hours=hours)).strftime("%Y/%m/%d")
        return self.write("logs/%s/%s-p%dof%d.txt.gz" % (day, bid(hours), k, n), text)

    def run_tool(self, since=None, until=None, baseline=None, inputs=None):
        loaded = fh.load(inputs or [self.dir])
        s = fh.parse_user_time(since) if since else None
        u = fh.parse_user_time(until) if until else fh.parse_user_time(t(48))
        return fh.analyze(loaded, s, u, u, baseline)

    def keys(self, metrics, severity=None):
        return [f["key"] for f in metrics["findings"] if severity is None or f["severity"] == severity]


class ParsingTest(Fixture):
    def test_every_section_type_is_read(self):
        phone = {
            "snapshot": ["app: 1.0.500", "version_code: 500", "battery_unrestricted: true", "wifi_band: 5"],
            "journal": ["%s cast_start retry=none" % t(1), "%s cast_ready startup_ms=900" % t(1, 1)],
            "log": ["%s E [ws] control lost EOFException" % t(1, 2), "%s W [ws] slow" % t(1, 3)],
            "exits": ["%s reason=LOW_MEMORY status=0 importance=125 pss_kb=1 rss_kb=2 description=none" % t(1, 4)],
            "system": ["--------- beginning of main",
                       "%s  1234  5678 E SomeTag: something broke" % st(1, 5)],
        }
        self.write_batch(6, batch_text(6, {"phone": phone, "TV 1": {"journal": ["%s cast_start cast=c1" % t(1)]}}))
        m = self.run_tool()
        self.assertEqual(m["casts"]["phone"]["started"], 1)
        self.assertEqual(m["casts"]["phone"]["reached_playing"], 1)
        self.assertEqual(m["flicklog"]["phone"]["E_by_area"], {"ws": 1})
        self.assertEqual(m["flicklog"]["phone"]["W"], 1)
        self.assertEqual(m["stability"]["exits_by_reason"]["phone"], {"LOW_MEMORY": 1})
        self.assertEqual(m["stability"]["system_error_tags"]["phone"], {"SomeTag": 1})
        self.assertEqual(m["snapshot"]["phone"]["battery_unrestricted"], "true")
        self.assertEqual(m["devices"], ["phone", "TV 1"])
        self.assertIn("exit:phone:LOW_MEMORY", self.keys(m, "medium"))

    def test_two_word_tv_events_and_extra_fields(self):
        tv = {"journal": ["%s update replaced version=501 relaunch=yes" % t(1),
                          "%s audio_track result=ok codec=eac3 channels=6 extra=1" % t(2)]}
        self.write_batch(6, batch_text(6, {"phone": {}, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["events"]["TV 1"]["update replaced"], 1)
        self.assertEqual(m["audio"]["by_result"], {"ok": 1})

    def test_bundle_is_accepted(self):
        self.write("flick-logs-20261221-1000.txt", bundle_text(10, {
            "phone": {"journal": ["%s cast_start retry=none" % t(1)]},
            "TV 1": {"journal": ["%s cast_start cast=c1" % t(1, 1), "%s cast_ready cast=c1 startup_ms=500" % t(1, 2)]},
        }))
        m = self.run_tool()
        self.assertEqual(m["upload"]["bundles"], 1)
        self.assertEqual(m["casts"]["tv"]["reached_playing"], 1)
        self.assertEqual(m["tv_links"]["TV 1"]["skew_s"], 2)
        self.assertIn("upload:no_batches", self.keys(m, "medium"))


class ReassemblyAndDedupeTest(Fixture):
    def test_parts_are_joined_and_a_trace_crosses_them(self):
        head = ["%s E [crash] uncaught thread=main type=IllegalStateException" % t(3)]
        p1 = batch_text(6, {"phone": {"journal": ["%s app_start kind=cold first_frame_ms=400 version_code=500" % t(2),
                                                  "%s crash thread=main type=IllegalStateException" % t(3)],
                                      "log": head}}, k=1, n=2)
        tail = ["%s E [crash] java.lang.IllegalStateException: %s" % (t(3), SECRET),
                "%s E [crash]     at android.os.Handler.dispatch(Handler.java:1)" % t(3),
                "%s E [crash]     at com.flick.sender.net.FlickController.cast(FlickController.kt:42)" % t(3)]
        p2 = batch_text(6, {"phone": {"log": tail}}, k=2, n=2)
        self.write_batch(6, p1, 1, 2)
        self.write_batch(6, p2, 2, 2)
        m = self.run_tool()
        self.assertEqual(m["upload"]["batches"], 1)
        self.assertEqual(m["upload"]["incomplete_batches"], [])
        self.assertEqual(m["stability"]["crashes"], 1)
        crash = [f for f in m["findings"] if f["key"].startswith("crash:")][0]
        self.assertEqual(crash["severity"], "high")
        self.assertEqual(crash["detail"]["top_frame"], "com.flick.sender.net.FlickController.cast(FlickController.kt:42)")
        self.assertEqual(crash["versions"], ["1.0.500 (500)"])

    def test_missing_part_is_reported(self):
        self.write_batch(6, batch_text(6, {"phone": {}, "TV 1": {"journal": ["%s knock outcome=ok" % t(1)]}}, k=1, n=3), 1, 3)
        m = self.run_tool()
        self.assertEqual(m["upload"]["incomplete_batches"], [bid(6)])
        self.assertIn("upload:incomplete", self.keys(m))

    def test_overlapping_bundles_and_batches_count_once(self):
        journal = ["%s rebuffer_start n=1" % t(2), "%s rebuffer_end held_ms=700 n=1" % t(2, 1)]
        devices = {"phone": {}, "TV 1": {"journal": journal}}
        self.write_batch(6, batch_text(6, devices))
        self.write("a/flick-logs-20261221-1000.txt", bundle_text(10, devices))
        self.write("b/flick-logs-20261221-1100.txt", bundle_text(11, devices))
        m = self.run_tool()
        self.assertEqual(m["playback"]["rebuffers"], 1)
        self.assertEqual(m["playback"]["rebuffer_s"], 0.7)

    def test_identical_lines_within_a_batch_are_kept(self):
        line = "%s http_busy active=4" % t(2)
        self.write_batch(6, batch_text(6, {"phone": {"journal": [line, line]}, "TV 1": {"journal": ["%s knock" % t(1)]}}))
        self.write("flick-logs-20261221-1000.txt", bundle_text(10, {"phone": {"journal": [line, line]}}))
        self.assertEqual(self.run_tool()["control"]["http_busy"], 2)

    def test_same_batch_file_twice_is_one_batch(self):
        text = batch_text(6, {"phone": {"journal": ["%s http_busy active=4" % t(2)]}, "TV 1": {}})
        self.write_batch(6, text)
        self.write("copy/%s-p1of1.txt.gz" % bid(6), text)
        m = self.run_tool()
        self.assertEqual(m["control"]["http_busy"], 1)
        self.assertEqual(m["upload"]["batches"], 1)

    def test_exits_dedupe_by_timestamp_and_reason(self):
        exit_line = "%s reason=ANR status=0 importance=100 pss_kb=1 rss_kb=2 description=%s" % (t(5), SECRET)
        trace = ['  "main" prio=5 tid=1 Blocked', "  at java.lang.Object.wait(Native method)",
                 "  at com.flick.receiver.player.PlayerController.seek(PlayerController.kt:99)"]
        self.write("flick-logs-20261221-1000.txt", bundle_text(10, {"TV 1": {"exits": [exit_line] + trace}}))
        self.write("flick-logs-20261221-1100.txt", bundle_text(11, {"TV 1": {"exits": [exit_line]}}))
        m = self.run_tool()
        self.assertEqual(m["stability"]["anrs"], 1)
        anr = [f for f in m["findings"] if f["key"] == "anr:TV 1"][0]
        self.assertEqual(anr["detail"]["top_frame"], "com.flick.receiver.player.PlayerController.seek(PlayerController.kt:99)")


class WindowTest(Fixture):
    def test_clipping_uses_each_devices_own_clock(self):
        phone = {"journal": ["%s cast_start retry=none" % t(-30), "%s cast_start retry=none" % t(10)]}
        tv = {"journal": ["%s cast_start cast=c1" % t(10, 30), "%s cast_start cast=c2" % t(24 * 7 + 1)]}
        self.write_batch(30, batch_text(30, {"phone": phone, "TV 1": tv}))
        m = self.run_tool(since=t(0), until=t(24 * 7))
        self.assertEqual(m["casts"]["phone"]["started"], 1)
        self.assertEqual(m["casts"]["tv"]["started"], 1)


class MetricsTest(Fixture):
    def test_never_played_from_old_phone_lines(self):
        """No phone cast_summary (older build): cast_start/cast_ready/cast_failed decide."""
        phone = {"journal": [
            "%s cast_start retry=none" % t(1),
            "%s cast_start retry=startup_stall" % t(1, 5),
            "%s cast_ready startup_ms=2000" % t(1, 8),
            "%s cast_start retry=none" % t(2),
            "%s cast_failed code=TV_TIMEOUT origin=tv before_start=true http_status=0" % t(2, 9),
            "%s cast_start retry=none" % t(3),
            "%s cast_start retry=none" % t(4),
            "%s cast_ready startup_ms=4000" % t(4, 4),
        ]}
        tv = {"journal": [
            "%s cast_start cast=c1 subtitle=false" % t(1, 6),
            "%s cast_ready cast=c1 startup_ms=1500" % t(1, 8),
            "%s cast_start cast=c2 subtitle=false" % t(2, 1),
            "%s cast_fail cast=c2 code=decoder_init retryable=false before_ready=true status=-1" % t(2, 8),
            "%s cast_summary cast=c2 outcome=failed ttff_ms=-1 watched_s=0 code=decoder_init" % t(2, 8),
            "%s cast_start cast=c3 subtitle=false" % t(3, 1),
            "%s cast_end cast=c3 reason=cancelled" % t(3, 2),
        ]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        p = m["casts"]["phone"]
        self.assertEqual((p["started"], p["startup_retries"], p["reached_playing"], p["failed"]), (4, 1, 2, 1))
        self.assertEqual(p["never_played_by_reason"], {"failed:TV_TIMEOUT": 1, "abandoned": 1})
        self.assertEqual(p["never_played_source"], "cast_start/cast_ready/cast_failed")
        # The TV's failed c2 is the phone's TV_TIMEOUT cast: reported by the TV, counted once.
        self.assertEqual(m["casts"]["tv"]["never_played_by_reason"], {"failed:decoder_init": 1})
        self.assertEqual(m["casts"]["tv"]["failed_by_code"], {"decoder_init": 1})
        self.assertEqual(m["casts"]["tv"]["never_played_unseen_by_phone"], 0)
        self.assertEqual(m["casts"]["never_played"], 2)
        finding = [f for f in m["findings"] if f["key"] == "never_played"][0]
        self.assertEqual((finding["severity"], finding["count"]), ("high", 2))

    def test_failure_after_ready_played_in_old_phone_lines(self):
        """An older build's cast_failed after cast_ready (the TV left Flick mid-film) is not a failed start."""
        phone = {"journal": [
            "%s cast_start retry=none" % t(1),
            "%s cast_ready startup_ms=1000" % t(1, 1),
            "%s cast_failed code=tv_backgrounded origin=RECEIVER before_start=false http_status=0" % t(3),
            "%s cast_start retry=none" % t(4),
            "%s cast_failed code=tv_backgrounded origin=RECEIVER before_start=true http_status=0" % t(4, 5),
        ]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": {}}))
        m = self.run_tool()
        p = m["casts"]["phone"]
        self.assertEqual((p["started"], p["reached_playing"], p["failed"]), (2, 1, 2))
        self.assertEqual(p["never_played_by_reason"], {"failed:tv_backgrounded": 1})
        finding = [f for f in m["findings"] if f["key"] == "never_played"][0]
        self.assertEqual(finding["count"], 1)

    def test_never_played_from_cast_summaries(self):
        phone = {"journal": [
            "%s cast_start retry=none" % t(1),
            "%s cast_summary outcome=finished code=none start_ms=2100 watched_s=3600 reconnects=2 longest_drop_ms=5000" % t(2),
            "%s cast_start retry=none" % t(3),
            "%s cast_summary outcome=retried code=startup_stall start_ms=-1 watched_s=0" % t(3, 10),
            "%s cast_summary outcome=stopped code=none start_ms=4100 watched_s=1800 reconnects=0 longest_drop_ms=0" % t(3, 40),
            "%s cast_start retry=none" % t(4),
            "%s cast_summary outcome=cancelled code=none start_ms=-1 watched_s=0" % t(4, 5),
            "%s cast_start retry=none" % t(5),
            "%s cast_summary outcome=superseded code=none watched_s=0" % t(5, 5),
            "%s cast_start retry=none" % t(6),
            "%s cast_summary outcome=failed code=TV_TIMEOUT watched_s=0" % t(6, 20),
        ]}
        tv = {"journal": [
            # Hours after the phone's last line: a start the phone has no record of.
            "%s cast_start cast=c9 subtitle=false" % t(20),
            "%s cast_fail cast=c9 code=decoder_init retryable=false before_ready=true status=-1" % t(20, 5),
            "%s cast_summary cast=c9 outcome=failed watched_s=0" % t(20, 5),
            "%s cast_start cast=c8 subtitle=false" % t(21),
            "%s cast_summary cast=c8 outcome=replaced ttff_ms=-1 watched_s=0" % t(21, 1),
            "%s cast_summary cast=c1 outcome=finished ttff_ms=1400 watched_s=3600 rebuffers=1 rebuffer_ms=500 dropped_frames=3 startups=1 avg_kbps=40000" % t(2),
            "%s cast_summary cast=c2 outcome=stopped ttff_ms=2600 watched_s=1800 rebuffers=0 rebuffer_ms=0 dropped_frames=0" % t(3, 40),
            "%s rebuffer_start n=1" % t(1, 60), "%s rebuffer_end held_ms=900 n=1" % t(1, 61),
            "%s rebuffer_start n=2" % t(1, 90), "%s rebuffer_end held_ms=600 n=2" % t(1, 91),
        ]}
        self.write_batch(23, batch_text(23, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        p = m["casts"]["phone"]
        self.assertEqual(p["never_played_by_reason"], {"failed:TV_TIMEOUT": 1})
        self.assertEqual(m["casts"]["tv"]["never_played_by_reason"], {"failed:decoder_init": 1})
        self.assertEqual(m["casts"]["tv"]["never_played_unseen_by_phone"], 1)
        self.assertEqual(m["casts"]["never_played"], 2)
        self.assertEqual(m["casts"]["never_played_rate"], 0.4)
        finding = [f for f in m["findings"] if f["key"] == "never_played"][0]
        self.assertEqual(finding["detail"]["by_reason"], {"phone:failed:TV_TIMEOUT": 1, "tv:failed:decoder_init": 1})
        self.assertEqual(m["latency"]["start_ms"]["p50"], 2100)
        self.assertEqual(m["latency"]["start_ms"]["n"], 2)
        self.assertEqual(m["latency"]["ttff_ms"]["p90"], 2600)
        self.assertEqual(m["playback"]["watched_hours"], 1.5)
        self.assertEqual(m["playback"]["rebuffers_per_hour"], 1.33)
        self.assertEqual(m["playback"]["dropped_frames"], 3)
        self.assertEqual(m["control"]["reconnects"], 2)
        self.assertEqual(m["control"]["longest_drop_ms"], 5000)

    def test_a_failed_retry_still_counts(self):
        phone = {"journal": [
            "%s cast_summary outcome=retried code=startup_stall start_ms=-1 watched_s=0" % t(1),
            "%s cast_summary outcome=failed code=TV_TIMEOUT start_ms=-1 watched_s=0" % t(1, 30),
            "%s cast_summary outcome=retried code=startup_stall start_ms=-1 watched_s=0" % t(5),
        ]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": {"journal": ["%s knock" % t(1)]}}))
        m = self.run_tool()
        self.assertEqual(m["casts"]["phone"]["never_played_by_reason"], {"failed:TV_TIMEOUT": 1, "retried:startup_stall": 1})

    def test_casts_latency_and_never_played(self):
        phone = {"journal": [
            "%s cast_start retry=none" % t(1),
            "%s cast_start retry=startup_stall" % t(1, 5),
            "%s cast_ready startup_ms=2000" % t(1, 8),
            "%s cast_start retry=none" % t(2),
            "%s cast_failed code=TV_TIMEOUT origin=tv before_start=true http_status=0" % t(2, 9),
            "%s cast_start retry=none" % t(3),
            "%s cast_start retry=none" % t(4),
            "%s cast_ready startup_ms=4000" % t(4, 4),
            "%s cast_summary outcome=finished start_ms=2100 watched_s=3600 reconnects=2 longest_drop_ms=5000" % t(5),
            "%s cast_summary outcome=stopped start_ms=4100 watched_s=1800 reconnects=0 longest_drop_ms=0" % t(6),
        ]}
        tv = {"journal": [
            "%s cast_start cast=c1 subtitle=false" % t(1, 6),
            "%s cast_ready cast=c1 startup_ms=1500" % t(1, 8),
            "%s cast_start cast=c2 subtitle=false" % t(2, 1),
            "%s cast_end cast=c2 reason=cancelled" % t(2, 9),
            "%s cast_start cast=c3 subtitle=false" % t(3, 1),
            "%s cast_end cast=c3 reason=replaced" % t(3, 2),
            "%s cast_summary outcome=finished ttff_ms=1400 watched_s=3600 rebuffers=1 rebuffer_ms=500 dropped_frames=3" % t(5),
            "%s cast_summary outcome=stopped ttff_ms=2600 watched_s=1800 rebuffers=0 rebuffer_ms=0 dropped_frames=0" % t(6),
            "%s rebuffer_start n=1" % t(4, 60), "%s rebuffer_end held_ms=900 n=1" % t(4, 61),
            "%s rebuffer_start n=2" % t(4, 90), "%s rebuffer_end held_ms=600 n=2" % t(4, 91),
        ]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        p = m["casts"]["phone"]
        self.assertEqual((p["started"], p["startup_retries"], p["reached_playing"], p["failed"]), (4, 1, 2, 1))
        self.assertEqual(p["failed_by_code"], {"TV_TIMEOUT": 1})
        # Both summaries played, so the phone's view has nothing; cancelled and replaced TV starts are no failure.
        self.assertEqual(p["never_played_by_reason"], {})
        self.assertEqual(m["casts"]["tv"]["never_played_by_reason"], {})
        self.assertEqual(m["casts"]["tv"]["ended_by_reason"], {"cancelled": 1, "replaced": 1})
        self.assertEqual(m["latency"]["start_ms"]["p50"], 2100)
        self.assertEqual(m["latency"]["start_ms"]["max"], 4100)
        self.assertEqual(m["latency"]["start_ms"]["source"], "cast_summary.start_ms")
        self.assertEqual(m["latency"]["ttff_ms"]["p90"], 2600)
        self.assertEqual(m["playback"]["watched_hours"], 1.5)
        self.assertEqual(m["playback"]["rebuffers"], 2)
        self.assertEqual(m["playback"]["rebuffers_per_hour"], 1.33)
        self.assertEqual(m["playback"]["rebuffer_s"], 1.5)
        self.assertEqual(m["playback"]["dropped_frames"], 3)
        self.assertEqual(m["control"]["reconnects"], 2)
        self.assertEqual(m["control"]["longest_drop_ms"], 5000)
        self.assertNotIn("never_played", self.keys(m))
        self.assertIn("playback:rebuffer", self.keys(m, "medium"))

    def test_latency_falls_back_to_cast_ready(self):
        self.write_batch(8, batch_text(8, {"phone": {"journal": ["%s cast_ready startup_ms=%d" % (t(1, i), v) for i, v in enumerate([100, 200, 300])]},
                                           "TV 1": {"journal": ["%s cast_ready cast=c%d startup_ms=50" % (t(1, i), i) for i in range(2)]}}))
        m = self.run_tool()
        self.assertEqual(m["latency"]["start_ms"]["source"], "phone cast_ready.startup_ms")
        self.assertEqual(m["latency"]["start_ms"]["p50"], 200)
        self.assertEqual(m["latency"]["ttff_ms"]["n"], 2)

    def test_control_drops(self):
        phone = {"journal": ["%s control_lost serving=true attempt=1 recovering=true reattach=false" % t(1),
                             "%s control_lost serving=true attempt=1 reattach=true address=invalid" % t(1, 30),
                             "%s redial outcome=resumed sweep=1" % t(1, 40),
                             "%s reattach_gave_up reason=window_closed dials=9" % t(2)]}
        tv = {"journal": ["%s control_lost gen=3 reason=PING_TIMEOUT" % t(1)]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["control"]["phone_drops"], 2)
        self.assertEqual(m["control"]["phone_drops_while_serving"], 2)
        self.assertEqual(m["control"]["tv_drops_by_reason"], {"PING_TIMEOUT": 1})
        self.assertEqual(m["control"]["reconnects"], 1)
        self.assertEqual(m["control"]["reattach_gave_up_by_reason"], {"window_closed": 1})
        self.assertIn("control:gave_up", self.keys(m, "medium"))
        self.assertIn("control:drops", self.keys(m, "low"))

    def test_new_contract_events(self):
        phone = {"journal": [
            "%s ui_error where=library what=subtitle_load_failed cause=IOException" % t(1),
            "%s ui_error where=library what=subtitle_load_failed cause=none" % t(2),
            "%s ui_error where=settings what=tv_setup_failed cause=none" % t(3),
            "%s ui_error where=cast what=error_timeout_title cause=none" % t(3, 1),
            "%s subtitle_load source=opensubtitles step=download format=srt result=fail cause=HttpError" % t(1),
            "%s subtitle_load source=sidecar step=send format=srt result=ok cause=none" % t(1, 1),
            "%s update_result kind=phone_self step=install result=fail from_code=499 to_code=500 cause=SignatureMismatch" % t(4),
            "%s library_sync step=push items=120 ms=800 result=ok" % t(5),
            "%s library_sync step=push items=120 ms=9000 result=fail" % t(6),
            "%s app_start kind=cold first_frame_ms=650 version_code=500" % t(7),
            "%s log_upload result=ok files=2 batch_kb=88 outbox=0 token_days=10" % t(8),
        ]}
        tv = {"journal": [
            "%s audio_track result=unsupported via=remote codec=truehd channels=8" % t(2),
            "%s audio_track result=apply via=phone codec=eac3 channels=6" % t(2, 2),
            "%s audio_track result=already_selected via=remote codec=eac3 channels=6" % t(2, 3),
            "%s audio_track result=unconfirmed via=phone codec=eac3 channels=-1" % t(2, 4),
            "%s subtitle_load source=opensubtitles step=load format=ass result=fail cause=ParserException" % t(2, 1),
            "%s app_start kind=cold first_frame_ms=2100 version_code=500" % t(7),
        ]}
        self.write_batch(9, batch_text(9, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["ui_errors"]["by_what"], {"subtitle_load_failed": 2, "tv_setup_failed": 1, "error_timeout_title": 1})
        self.assertEqual(m["subtitles"]["fail"], 2)
        self.assertEqual(m["subtitles"]["fail_by_source_step_cause"],
                         {"opensubtitles/download/HttpError": 1, "opensubtitles/load/ParserException": 1})
        self.assertEqual(m["audio"]["fail"], 2)
        self.assertEqual(m["audio"]["fail_by_result_codec"], {"unsupported/truehd": 1, "unconfirmed/eac3": 1})
        self.assertEqual(m["updates"]["fail_by_kind_step_cause"], {"phone_self/install/SignatureMismatch": 1})
        self.assertEqual(m["library_sync"]["by_step"]["push"]["max"], 800)  # timings of ok syncs only
        self.assertEqual(m["library_sync"]["fail"], 1)
        self.assertEqual(m["app_start"]["TV 1"]["p50"], 2100)
        self.assertEqual(m["log_upload_runs"]["last_token_days"], 10)
        self.assertIn("ui_error:phone:error_timeout_title:cast", self.keys(m, "high"))
        self.assertIn("ui_error:phone:subtitle_load_failed:library", self.keys(m, "medium"))
        self.assertIn("ui_error:phone:tv_setup_failed:settings", self.keys(m, "medium"))
        for key in ("subtitle:opensubtitles:download", "subtitle:opensubtitles:load", "audio:fail",
                    "update:phone", "library:fail"):
            self.assertIn(key, self.keys(m, "medium"))

    def test_volume_and_versions(self):
        for day, version in ((0, 499), (1, 500)):
            phone = {"journal": ["%s app_start kind=cold first_frame_ms=500 version_code=%d" % (t(day * 24 + 1), version),
                                 "%s crash thread=other type=NullPointerException" % t(day * 24 + 2)]}
            self.write_batch(day * 24 + 6, batch_text(day * 24 + 6, {"phone": phone, "TV 1": {"journal": ["%s knock" % t(day * 24)]}},
                                                      phone_version=("1.0.%d" % version, version)))
        m = self.run_tool()
        self.assertEqual([r["code"] for r in m["versions"]["phone"]], [499, 500])
        self.assertEqual(m["volume"]["phone"]["2026-12-21"]["journal"], 2)
        crash = [f for f in m["findings"] if f["key"] == "crash:phone:NullPointerException"][0]
        self.assertEqual(crash["count"], 2)
        self.assertEqual(crash["versions"], ["1.0.499 (499)", "1.0.500 (500)"])
        self.assertEqual(len(crash["pointers"]), 2)

    def test_lines_before_the_first_version_have_no_version(self):
        """An older build writes no app_start: its lines must not take the later build's version."""
        phone = {"journal": ["%s crash thread=other type=IllegalStateException" % t(1),
                             "%s app_start kind=cold first_frame_ms=300 version_code=531" % t(5),
                             "%s crash thread=other type=NullPointerException" % t(6)]}
        self.write_batch(7, batch_text(7, {"phone": phone, "TV 1": {}}, phone_version=("1.0.531", 531)))
        m = self.run_tool()
        before = [f for f in m["findings"] if f["key"] == "crash:phone:IllegalStateException"][0]
        after = [f for f in m["findings"] if f["key"] == "crash:phone:NullPointerException"][0]
        self.assertEqual(before["versions"], [])
        self.assertEqual(after["versions"], ["1.0.531 (531)"])

    def test_background_low_memory_exit_is_low(self):
        """IMPORTANCE_CACHED and above is Android reclaiming a background process."""
        cached = ["%s reason=LOW_MEMORY status=0 importance=400 pss_kb=0 rss_kb=1 description=none" % t(h) for h in (1, 2)]
        self.write_batch(6, batch_text(6, {"phone": {"exits": cached}, "TV 1": {
            "exits": ["%s reason=LOW_MEMORY status=0 importance=125 pss_kb=0 rss_kb=1 description=none" % t(3)]}}))
        m = self.run_tool()
        self.assertIn("exit:phone:LOW_MEMORY", self.keys(m, "low"))
        self.assertIn("exit:TV 1:LOW_MEMORY", self.keys(m, "medium"))
        self.assertNotIn("(phone)", m["headline"])  # The headline names only high and medium findings.
        self.assertEqual((m["stability"]["abnormal_exits"], m["stability"]["background_exits"]), (1, 2))

    def test_background_exits_are_no_regression(self):
        """A day of cached LOW_MEMORY reclaims must not read as abnormal exits getting worse."""
        def day(start, count):
            lines = ["%s reason=LOW_MEMORY status=0 importance=400 pss_kb=0 rss_kb=1 description=none" % t(start + h)
                     for h in range(count)]
            return batch_text(start + 20, {"phone": {"exits": lines}, "TV 1": {}})
        self.write_batch(20, day(0, 1))
        first = self.run_tool(since=t(0), until=t(24))
        self.write_batch(44, day(24, 6))
        m = self.run_tool(since=t(24), until=t(48), baseline=first)
        self.assertEqual(m["stability"]["background_exits"], 6)
        self.assertEqual(m["stability"]["abnormal_exits"], 0)
        self.assertNotIn("regression:abnormal_exits", self.keys(m, "medium"))

    def test_system_fatal_without_journal_crash(self):
        system = ["%s  100  100 E AndroidRuntime: FATAL EXCEPTION: main" % st(3),
                  "%s  100  100 E ActivityManager: ANR in com.flick.receiver" % st(4)]
        self.write_batch(6, batch_text(6, {"phone": {}, "TV 1": {"system": system}}))
        m = self.run_tool()
        self.assertIn("system_fatal:TV 1", self.keys(m, "high"))
        self.assertIn("anr:TV 1", self.keys(m, "high"))


class UploadHealthTest(Fixture):
    def test_healthy_week_is_all_good(self):
        for hours, text in healthy_week():
            self.write_batch(hours, text)
        m = self.run_tool(since=t(0), until=t(7 * 24))
        self.assertEqual(m["headline"], "All good", m["findings"])
        self.assertEqual(m["upload"]["days_with_batches"], 7)
        self.assertEqual(m["upload"]["missing_days"], [])
        self.assertEqual(m["casts"]["phone"]["started"], 7)
        self.assertEqual(m["playback"]["watched_hours"], 14.0)

    def test_stalled_upload_and_expiring_token(self):
        for hours, text in healthy_week()[:3]:
            self.write_batch(hours, text.replace("token_expires: 2027-06-01", "token_expires: 2027-01-05"))
        m = self.run_tool(since=t(0), until=t(7 * 24))
        self.assertEqual(m["upload"]["missing_days"], ["2026-12-24", "2026-12-25", "2026-12-26", "2026-12-27"])
        self.assertEqual(m["upload"]["token_days_left"], 8)
        self.assertIn("upload:gap", self.keys(m, "high"))
        self.assertIn("upload:token", self.keys(m, "medium"))

    def test_token_refused_and_gaps(self):
        phone = {"journal": ["%s log_upload result=token_refused files=0 batch_kb=0 outbox=3 token_days=-1" % t(2)]}
        gaps = "TV 1 log %s to %s; outbox dropped something" % (t(1), t(2))
        self.write_batch(6, batch_text(6, {"phone": phone, "TV 1": {"journal": ["%s knock" % t(1)]}}, gaps=gaps))
        m = self.run_tool()
        self.assertIn("upload:refused", self.keys(m, "high"))
        self.assertIn("gap:TV 1:log", self.keys(m, "medium"))
        self.assertEqual(m["upload"]["unparsed_gap_notes"], 1)

    def test_missing_tv_logs(self):
        self.write_batch(6, batch_text(6, {"phone": {"journal": ["%s knock" % t(1)]}}, tvs={"TV 1": "no copy yet"}))
        m = self.run_tool()
        self.assertIn("tv:missing", self.keys(m, "high"))
        self.assertIn("tv:state:TV 1", self.keys(m, "high"))

    def test_stale_tv_copy(self):
        status = "copy from %s (60 h ago), Flick 1.0.498 (498)" % t(-54)
        self.write_batch(6, batch_text(6, {"phone": {}, "TV 1": {"journal": ["%s knock" % t(1)]}}, tvs={"TV 1": status}))
        m = self.run_tool()
        self.assertIn("tv:stale:TV 1", self.keys(m, "medium"))
        self.assertEqual(m["versions"]["TV 1"][0]["code"], 498)


class BaselineTest(Fixture):
    def test_regression_and_new_vocabulary(self):
        for hours, text in healthy_week():
            self.write_batch(hours, text)
        previous = self.run_tool(since=t(0), until=t(7 * 24))
        self.tmp.cleanup()
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = self.tmp.name
        for hours, text in healthy_week():
            failures = "".join(
                "%s cast_failed code=NEW_CODE origin=tv before_start=true http_status=0\n"
                "%s cast_summary outcome=failed code=NEW_CODE start_ms=-1 watched_s=0\n"
                % (t(hours - 1, i * 2), t(hours - 1, i * 2 + 1)) for i in range(2))
            text = text.replace("== log\n", failures + "== log\n", 1)
            self.write_batch(hours, text)
        now = self.run_tool(since=t(0), until=t(7 * 24), baseline=json.loads(json.dumps(previous)))
        self.assertIn("never_played", now["regressions"])
        self.assertIn("regression:never_played", self.keys(now, "high"))
        self.assertEqual(now["new_vocabulary"]["cast_failed_codes"], ["NEW_CODE"])
        self.assertIn("new:cast_failed_codes", self.keys(now, "low"))
        markdown = fh.render_markdown(now)
        self.assertIn("(worse)", markdown)

    def test_no_regression_on_same_week(self):
        for hours, text in healthy_week():
            self.write_batch(hours, text)
        first = self.run_tool(since=t(0), until=t(7 * 24))
        second = self.run_tool(since=t(0), until=t(7 * 24), baseline=first)
        self.assertEqual(second["regressions"], {})
        self.assertEqual(second["new_vocabulary"], {})


class PrivacyTest(Fixture):
    def test_markdown_and_json_never_hold_raw_lines(self):
        raw = []
        phone = {
            "snapshot": ["app: 1.0.500", "device: %s Phone" % SECRET],
            "journal": ["%s ui_error where=%s what=x_failed cause=none" % (t(1), SECRET),
                        "%s ui_error where=%s what=x_failed cause=none" % (t(2), SECRET),
                        "%s cast_failed code=a.b.c origin=tv before_start=true http_status=0" % t(3),
                        "%s crash thread=main type=Boom" % t(4)],
            "log": ["%s E [crash] uncaught thread=main type=Boom" % t(4),
                    "%s E [crash] java.lang.RuntimeException: %s at /storage/x" % (t(4), SECRET),
                    "%s E [%s] open <path> failed" % (t(5), SECRET)],
            "exits": ["%s reason=CRASH status=1 importance=100 pss_kb=1 rss_kb=1 description=%s" % (t(4), SECRET)],
            "system": ["%s  1  1 F %s: %s" % (st(6), SECRET, SECRET)],
        }
        for section in phone.values():
            raw.extend(section)
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": {"journal": ["%s knock" % t(1)]}}))
        m = self.run_tool()
        markdown = fh.render_markdown(m)
        blob = json.dumps(m)
        for text in (markdown, blob):
            self.assertNotIn(SECRET, text)
            for line in raw:
                self.assertNotIn(line, text)
        self.assertNotIn("a.b.c", markdown)
        self.assertIn(fh.REDACTED, markdown)

    def test_scrub_drops_log_shaped_lines(self):
        text = "ok\n- %s E [ws] boom\n| %s cast_start retry=none |\n" % (t(1), t(2))
        scrubbed = fh.scrub_markdown(text)
        self.assertNotIn("boom", scrubbed)
        self.assertNotIn("cast_start retry", scrubbed)


class MalformedInputTest(Fixture):
    def test_garbage_never_crashes(self):
        good = batch_text(6, {"phone": {"journal": [
            "%s cast_start retry=none" % t(1),
            "not a line",
            "%s BadEvent x=1" % t(1),
            "%s weird_event =x lonely" % t(2),
            "2026-13-45T99:99:99.999Z cast_start retry=none",
        ], "log": ["orphan continuation", "(unavailable: SecurityException)"],
            "system": ["(unavailable: logcat timed out)"]},
            "TV 1": {"journal": ["(… 12 older lines cut)", "%s knock" % t(1)]}, "Bedroom": {"journal": ["x"]}})
        data = gzip.compress(good.encode("utf-8"))
        self.write("logs/2026/12/21/%s-p1of1.txt.gz" % bid(6), None, raw=data[: len(data) - 7])
        self.write("logs/2026/12/21/%s-p1of1.txt.gz" % bid(30), None, raw=b"\x1f\x8bnot really gzip")
        self.write("logs/2026/12/21/random.txt.gz", None, raw=os.urandom(200))
        self.write("logs/2026/12/21/flick-logs-20261221-1000.txt", None, raw=b"\xff\xfe\x00garbage")
        self.write("logs/2026/12/21/empty.txt", "")
        self.write("logs/2026/12/21/%s-p1of1.txt.gz" % bid(54), batch_text(54, {}))
        m = self.run_tool()
        problems = {p["problem"] for p in m["input"]["problems"]}
        self.assertIn("truncated_gzip", problems)
        self.assertIn("not_a_flick_log", problems)
        self.assertIn("input:unreadable", self.keys(m, "medium"))
        self.assertGreaterEqual(m["input"]["malformed_journal_lines"].get("phone", 0), 2)
        self.assertEqual(m["input"]["unknown_devices"], 1)
        self.assertIn("input:unavailable:phone/log", self.keys(m, "medium"))
        self.assertIn("input:cut:TV 1/journal", self.keys(m, "low"))
        fh.render_markdown(m)
        json.dumps(m)

    def test_bad_baseline_and_cli(self):
        for hours, text in healthy_week()[:2]:
            self.write_batch(hours, text)
        bad = self.write("baseline.json", "{not json")
        out_json = os.path.join(self.dir, "out.json")
        out_md = os.path.join(self.dir, "out.md")
        code = fh.main([os.path.join(self.dir, "logs"), "--since", t(0), "--until", t(48), "--baseline", bad,
                        "--json", out_json, "--markdown", out_md])
        self.assertEqual(code, 0)
        with open(out_json, encoding="utf-8") as handle:
            data = json.load(handle)
        self.assertEqual(data["casts"]["phone"]["started"], 2)
        with open(out_md, encoding="utf-8") as handle:
            self.assertTrue(handle.read().startswith("# Flick weekly health"))
        code = fh.main([os.path.join(self.dir, "logs"), "--until", t(48), "--baseline", out_json, "--json", out_json])
        self.assertEqual(code, 0)


class RankingTest(Fixture):
    def test_high_before_medium_before_low_then_count(self):
        phone = {"journal": ["%s crash thread=main type=A" % t(1),
                             "%s crash thread=main type=B" % t(2), "%s crash thread=main type=B" % t(3),
                             "%s reattach_gave_up reason=x dials=1" % t(4),
                             "%s control_lost serving=true attempt=1 reattach=true" % t(5)]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": {"journal": ["%s knock" % t(1)]}}))
        m = self.run_tool()
        ranks = [fh.SEVERITY_RANK[f["severity"]] for f in m["findings"]]
        self.assertEqual(ranks, sorted(ranks))
        self.assertEqual(m["findings"][0]["key"], "crash:phone:B")
        self.assertTrue(m["headline"].startswith("2 high"))

    def test_percentiles_nearest_rank(self):
        self.assertEqual(fh.percentiles(list(range(1, 11))), {"n": 10, "p50": 5, "p90": 9, "max": 10})
        self.assertEqual(fh.percentiles([None]), {"n": 0, "p50": None, "p90": None, "max": None})


class ReviewFixesTest(Fixture):
    """One test per finding of the cross-component review on real batches."""

    def tv(self, *lines):
        return {"journal": list(lines) or ["%s knock" % t(1)]}

    def test_1_audio_track_results(self):
        tv = self.tv("%s audio_track result=apply via=phone codec=eac3 channels=6" % t(1),
                     "%s audio_track result=already_selected via=remote codec=aac channels=2" % t(2),
                     "%s audio_track result=no_player via=phone codec=unknown channels=-1" % t(3),
                     "%s audio_track result=unknown_index via=phone codec=unknown channels=-1" % t(4))
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["audio"]["fail"], 2)
        self.assertEqual(m["audio"]["fail_by_result_codec"], {"no_player/unknown": 1, "unknown_index/unknown": 1})
        self.assertEqual(m["audio"]["by_via"], {"phone": 3, "remote": 1})

    def test_2_update_results_and_one_finding_per_attempt(self):
        phone = {"journal": [
            "%s update_result kind=phone_self step=check result=available from_code=500 to_code=501 cause=none" % t(1),
            "%s update_result kind=phone_self step=install result=committed from_code=500 to_code=501 cause=none" % t(1, 5),
            "%s update_result kind=phone_self step=install result=superseded from_code=500 to_code=501 cause=none" % t(1, 6),
            "%s update_result kind=tv_push step=send result=fail from_code=499 to_code=501 cause=not_installed" % t(2, 40),
        ]}
        tv = self.tv(
            "%s update_result kind=tv_install step=installed result=stale from_code=-1 to_code=500 cause=none" % t(1),
            "%s update_result kind=tv_install step=install result=fail from_code=499 to_code=501 cause=INSTALL" % t(2, 30),
            "%s update offer=501 outcome=failed:install" % t(2, 31))
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["updates"]["fail"], 1)
        self.assertEqual(m["updates"]["fail_rows"], 3)
        updates = [f for f in m["findings"] if f["key"].startswith("update:")]
        self.assertEqual([(f["key"], f["count"]) for f in updates], [("update:tv", 1)])
        self.assertEqual(updates[0]["detail"]["tv_offer_outcomes"], {"failed:install": 1})

    def test_3_negative_and_omitted_values_leave_percentiles(self):
        phone = {"journal": [
            "%s cast_summary outcome=finished start_ms=-1 watched_s=60" % t(1),
            "%s cast_summary outcome=finished start_ms=1000 watched_s=60" % t(2),
            "%s cast_summary outcome=finished watched_s=60" % t(3),
            "%s app_start kind=cold first_frame_ms=-1 version_code=500" % t(4),
            "%s app_start kind=cold first_frame_ms=700 version_code=500" % t(5),
        ]}
        tv = self.tv("%s cast_summary cast=c1 outcome=stopped ttff_ms=-1 watched_s=0" % t(1),
                     "%s cast_summary cast=c2 outcome=stopped ttff_ms=900 watched_s=60 peak_kbps=-1" % t(2))
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["latency"]["start_ms"], {"n": 1, "p50": 1000, "p90": 1000, "max": 1000, "source": "cast_summary.start_ms"})
        self.assertEqual(m["latency"]["ttff_ms"]["n"], 1)
        self.assertEqual(m["app_start"]["phone"]["p50"], 700)
        self.assertEqual(m["playback"]["peak_kbps"]["n"], 0)
        self.assertEqual(fh.percentiles([-1, -1, 5]), {"n": 1, "p50": 5, "p90": 5, "max": 5})

    def test_5_multi_member_gzip_over_64_kib(self):
        noise = lambda i: hashlib.sha256(b"%d" % i).hexdigest() * 2  # noqa: E731 - barely compressible
        lines = ["%s I [ws] filler line %06d %s" % (t(1, i), i, noise(i)) for i in range(3000)]
        text = batch_text(6, {"phone": {"log": lines}, "TV 1": self.tv()})
        cut = text.index("\n", len(text) // 2) + 1
        first = gzip.compress(text[:cut].encode())
        data = first + gzip.compress(text[cut:].encode())
        self.assertGreater(len(first), 65536 + 1000)  # the first member ends inside a later chunk
        self.write("logs/2026/12/21/%s-p1of1.txt.gz" % bid(6), None, raw=data)
        m = self.run_tool()
        self.assertEqual(m["volume"]["phone"]["2026-12-21"]["log"], 3000)
        self.assertEqual(m["input"]["problems"], [])

    def test_5_member_boundary_inside_one_chunk(self):
        # Many small members: several end and begin inside the same 64 KiB read.
        lines = ["%s I [ws] line %05d" % (t(1, i), i) for i in range(5000)]
        text = batch_text(6, {"phone": {"log": lines}, "TV 1": self.tv()})
        rows = text.splitlines(keepends=True)
        data = b"".join(gzip.compress("".join(rows[i:i + 50]).encode()) for i in range(0, len(rows), 50))
        self.write("logs/2026/12/21/%s-p1of1.txt.gz" % bid(6), None, raw=data)
        self.assertEqual(self.run_tool()["volume"]["phone"]["2026-12-21"]["log"], 5000)

    def test_6_tv_subtitle_work_journaled_on_both_sides_counts_once(self):
        phone = {"journal": [
            "%s subtitle_load source=opensubtitles step=search format=unknown result=fail cause=IOException via=tv" % t(1),
            "%s subtitle_load source=opensubtitles step=download format=srt result=fail cause=IOException via=phone" % t(2),
        ]}
        tv = self.tv("%s subtitle_load source=opensubtitles step=search format=unknown result=fail cause=IOException" % t(1, 1))
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["subtitles"]["fail"], 2)
        self.assertEqual(m["subtitles"]["phone_rows_for_tv"], 1)
        search = [f for f in m["findings"] if f["key"] == "subtitle:opensubtitles:search"][0]
        self.assertEqual((search["count"], search["devices"]), (1, ["TV 1"]))

    def test_7_gaps_grouped_and_outbox_losses(self):
        gaps = "; ".join([
            "phone log %s to %s" % (t(1), t(2)), "phone log %s to %s" % (t(3), t(4)),
            "TV 1 system %s to %s" % (t(1), t(2)), "TV 1 exits %s to %s" % (t(1), t(2)),
            "outbox batch %s deleted unsent" % bid(-48),
            "outbox part %s-p2of3.txt.gz deleted after 5 refusals" % bid(-24),
        ])
        for k in (1, 2):
            self.write_batch(6, batch_text(6, {"phone": {}, "TV 1": self.tv()}, k=k, n=2, gaps=gaps), k, 2)
        m = self.run_tool()
        phone_gap = [f for f in m["findings"] if f["key"] == "gap:phone:log"]
        self.assertEqual(len(phone_gap), 1)
        self.assertEqual((phone_gap[0]["severity"], phone_gap[0]["detail"]["gaps"]), ("medium", 2))
        self.assertIn("gap:TV 1:system", self.keys(m, "low"))
        self.assertIn("gap:TV 1:exits", self.keys(m, "low"))
        lost = [f for f in m["findings"] if f["key"] == "upload:lost"][0]
        self.assertEqual(lost["severity"], "medium")
        self.assertEqual((lost["detail"]["batches"], lost["detail"]["parts"]), (1, 1))
        self.assertEqual(m["upload"]["unparsed_gap_notes"], 0)

    def test_8_resent_window_after_resetup_counts_once(self):
        journal = ["%s rebuffer_start n=1" % t(2), "%s http_busy active=2" % t(2, 1)]
        self.write_batch(6, batch_text(6, {"phone": {"journal": journal[1:]}, "TV 1": {"journal": journal[:1]}}))
        self.write_batch(30, batch_text(30, {"phone": {"journal": journal[1:]}, "TV 1": {"journal": journal[:1]}}))
        m = self.run_tool()
        self.assertEqual(m["playback"]["rebuffers"], 1)
        self.assertEqual(m["control"]["http_busy"], 1)

    def test_9_tv_crash_head(self):
        log = ["%s E [crash] thread=main type=IllegalArgumentException" % t(3),
               "%s E [crash] java.lang.IllegalArgumentException: %s" % (t(3), SECRET),
               "%s E [crash]     at com.flick.receiver.player.PlayerController.play(PlayerController.kt:7)" % t(3)]
        tv = {"journal": ["%s crash thread=main type=IllegalArgumentException" % t(3)], "log": log}
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": tv}))
        m = self.run_tool()
        crash = [f for f in m["findings"] if f["key"] == "crash:TV 1:IllegalArgumentException"][0]
        self.assertEqual(crash["count"], 1)
        self.assertEqual(crash["detail"]["top_frame"], "com.flick.receiver.player.PlayerController.play(PlayerController.kt:7)")

    def test_10_only_cold_starts_count(self):
        tv = self.tv("%s app_start kind=cold first_frame_ms=2000 create_to_frame_ms=900 version_code=500" % t(1),
                     "%s app_start kind=process_reused first_frame_ms=99999 create_to_frame_ms=300 first=service version_code=500" % t(2),
                     "%s app_start kind=process_reused create_to_frame_ms=400 version_code=500" % t(3))
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": tv}))
        a = self.run_tool()["app_start"]["TV 1"]
        self.assertEqual((a["cold_starts"], a["n"], a["max"]), (1, 1, 2000))
        self.assertEqual(a["by_kind"], {"process_reused": 2, "cold": 1})
        self.assertEqual(a["create_to_frame_ms"]["n"], 3)

    def test_11_library_need_full_is_recovery(self):
        tv = self.tv("%s library_sync step=apply items=-1 ms=0 result=need_full" % t(1),
                     "%s library_sync step=apply items=10 ms=300 result=ok" % t(1, 1))
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": tv}))
        m = self.run_tool()
        self.assertEqual(m["library_sync"]["fail"], 0)
        self.assertNotIn("library:fail", self.keys(m))
        tv["journal"].append("%s library_sync step=apply items=-1 ms=0 result=violation" % t(2))
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": tv}))
        self.assertEqual(self.run_tool()["library_sync"]["fail"], 1)

    def test_12_log_upload_results(self):
        rows = ["%s log_upload result=partial files=20 batch_kb=9 outbox=4 token_days=100 metered=false" % t(1),
                "%s log_upload result=busy files=0 batch_kb=0 outbox=4 token_days=100 metered=false" % t(2),
                "%s log_upload result=network files=0 batch_kb=0 outbox=4 token_days=100 metered=true" % t(3)]
        self.write_batch(8, batch_text(8, {"phone": {"journal": rows}, "TV 1": self.tv()}))
        m = self.run_tool()
        self.assertNotIn("upload:refused", self.keys(m))
        self.assertNotIn("upload:failing", self.keys(m))
        self.assertEqual(m["log_upload_runs"]["by_metered"], {"false": 2, "true": 1})
        for result in ("stopped", "repo_public", "no_permission", "repo_moved"):
            rows2 = rows + ["%s log_upload result=%s files=0 batch_kb=0 outbox=4 token_days=-1" % (t(4), result)]
            self.write_batch(8, batch_text(8, {"phone": {"journal": rows2}, "TV 1": self.tv()}))
            self.assertIn("upload:refused", self.keys(self.run_tool(), "high"), result)

    def test_13_steady_daily_week_has_no_missing_day(self):
        run = 7 * 24 + 6  # Monday 06:00, batches at 01:00 every day.
        for day in range(-1, 8):
            hours = day * 24 + 1
            self.write_batch(hours, batch_text(hours, {"phone": {"journal": ["%s knock" % t(hours - 1)]},
                                                       "TV 1": self.tv("%s knock" % t(hours - 1))}))
        m = self.run_tool(since=t(run - 7 * 24), until=t(run))
        self.assertEqual(m["upload"]["missing_days"], [])
        self.assertNotIn("upload:late", self.keys(m))

    def test_14_cut_long_lines_match_whole_ones(self):
        long_line = "%s W [ws] %s" % (t(2), "y" * (fh.MAX_LINE_CHARS + 500))
        cut_line = long_line[:fh.MAX_LINE_CHARS] + " (cut)"
        self.write_batch(6, batch_text(6, {"phone": {"log": [cut_line]}, "TV 1": self.tv()}))
        self.write("flick-logs-20261221-1000.txt", bundle_text(10, {"phone": {"log": [long_line]}}))
        self.assertEqual(self.run_tool()["flicklog"]["phone"]["W"], 1)

    def test_15_calibration(self):
        phone = {"journal": ["%s ui_error where=library what=library_load_failed cause=none" % t(1, i) for i in range(4)] +
                 ["%s ui_error where=player what=error_decoder_title cause=none" % t(2),
                  "%s crash thread=main type=Boom" % t(3)] +
                 ["%s ui_error where=settings what=update_failed cause=none" % t(4, i) for i in range(5)]}
        self.write_batch(8, batch_text(8, {"phone": phone, "TV 1": self.tv()}, token="2026-12-27",
                                       tvs={"TV 1": "Flick too old to send logs"}))
        m = self.run_tool(until=t(24))
        self.assertIn("ui_error:phone:library_load_failed:library", self.keys(m, "medium"))
        self.assertIn("ui_error:phone:error_decoder_title:player", self.keys(m, "high"))
        self.assertIn("ui_error:phone:update_failed:settings", self.keys(m, "high"))
        self.assertEqual(m["findings"][0]["key"], "crash:phone:Boom")  # first despite the 5 ui_errors
        self.assertIn("upload:token", self.keys(m, "high"))  # 6 days left
        self.assertIn("tv:too_old:TV 1", self.keys(m, "medium"))
        self.assertNotIn("tv:state:TV 1", self.keys(m))
        self.write_batch(8, batch_text(8, {"phone": {}, "TV 1": self.tv()}, token="2027-01-05"))
        self.assertIn("upload:token", self.keys(self.run_tool(until=t(24)), "medium"))  # 15 days left

    def test_16_no_pycache_in_the_tree(self):
        here = os.path.dirname(os.path.abspath(__file__))
        self.assertFalse(os.path.isdir(os.path.join(here, "__pycache__")) and
                         any(n.startswith("flick_health") for n in os.listdir(os.path.join(here, "__pycache__"))),
                         "imports must not write bytecode")


if __name__ == "__main__":
    unittest.main()
