# The weekly health check

Once a week a scheduled Claude session reads the logs the phone uploaded
(`docs/design/log-upload.md`), tells the owner how the week went and fixes what is broken. This
is its runbook. The scheduled task's own prompt names the private logs repository and the owner's
standing choices; nothing private belongs in this file.

## 1. Gather

1. Pull the private logs repository. Batches live under `logs/<yyyy>/<MM>/<dd>/` as
   `<batch>-p<k>of<n>.txt.gz`; earlier weekly results live under `health/`.
2. The window is the 7 days before the run, in UTC: `--since` = run time − 7 d, `--until` = run
   time.
3. Run the tool on the whole `logs/` tree (it clips to the window, reads every gzip member and
   counts a line once however many batches or bundles repeat it), with last week's metrics as
   the baseline:

   ```sh
   python3 -I scripts/health/flick_health.py <logs-repo>/logs \
     --since <ISO> --until <ISO> \
     --baseline <logs-repo>/health/<previous>.json \
     --json <logs-repo>/health/<yyyy>-W<ww>.json \
     --markdown <logs-repo>/health/<yyyy>-W<ww>.md
   ```

4. Commit those two files to the logs repository (it is private; this repository is public).

## 2. Read

- Start from the report's findings (high, then medium). Each names a count, first and last time,
  device, app versions and up to three pointer timestamps.
- For each finding open the raw batches around its pointers (`zcat`, or Python's `gzip`, which
  reads every gzip member) and read the journal, the detailed log and the system log of **both**
  devices around that time. The two clocks differ: a `TV n: live` header line gives the TV's
  skew; for a copied TV, line up the two devices by shared events (a cast start on both).
- Tie it to code: find the call site that wrote the line, then the path that led there. A finding
  is a bug only once the code shows how it happened. "Expected" outcomes (the person stopped a
  cast, the TV was switched off) are not bugs; say so in the report.
- Missing data is itself a finding: no batch for days (upload stopped: token refused or expired,
  repository renamed, phone off Wi-Fi), a TV with no lines (TV never connected, or its copy too
  old), `gaps:` in a header (lines rotated away before they were copied).
- Casting problems are fixed in the app. Never recommend router restarts, Ethernet or a hotspot.

## 3. Fix

For each real bug, smallest first, at most **3 fix pull requests a week**:

1. One problem per branch, named `claude/health-<yyyymmdd>-<short-topic>`, from the newest `main`.
2. Fix the cause, not the symptom, and add a test that fails without the fix (the regression
   guard). Follow `CLAUDE.md`: build both modules, run both unit suites, update `strings.xml`
   and `e2e/` together if a string changes, keep `docs/implementation.md` in sync.
3. The pull request says what went wrong in general terms with counts and dates, never a raw
   log line, a film title, an address or anything else from the logs: this repository is
   public. Link no log file.
4. Wait for every check: Build (including the cast check), each device workflow the change
   triggers, and the health tool's own tests. A red check is diagnosed from its log and fixed;
   never re-run blindly, never skip, disable or loosen a test to get green. After two failed
   attempts, leave the pull request open and report it.
5. Merge only as the owner's standing choice in the scheduled task allows, and only with a
   **merge commit** (`versionCode` is the commit count; a squash breaks updates on both
   devices). Some changes always wait for the owner, whatever that choice says: anything that
   touches pairing, keys or proofs, release signing or the update channels, the upload token,
   deleting user data, or more than about 300 changed lines. Merging to `main` publishes a
   release that the phone installs and passes to the TV.

Not a weekly fix: redesigns, new features, dependency upgrades a bug does not need, and
refactors. Report those as ideas instead.

## 4. Report

One short message to the owner in the thread the scheduled task names:

- First line: "All good this week" or the number of problems found.
- Each problem in one plain sentence: what the owner would have noticed, how often, and what was
  done (pull request link, merged or waiting) or why it was left alone.
- Anything the owner must do (renew the token, open Flick on the TV, check something on the real
  TV that the logs cannot show), each with the exact place to do it.
- No raw log lines, even in the private thread: counts, dates and versions are enough.

## 5. Privacy

Logs are private to the owner. They stay in the logs repository and in this session. Never copy
a log line, a title, an address, a device name or a token into this repository, a pull request,
an issue, a commit message or project memory. Project memory may keep conclusions (a cause, a
fix, a trend), never log content.
