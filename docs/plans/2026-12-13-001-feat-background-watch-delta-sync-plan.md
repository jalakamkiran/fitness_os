---
title: "feat: Background watch delta sync"
type: feat
status: completed
date: 2026-12-13
---

# feat: Background watch delta sync

## Summary

Keep GT5 data fresh while Fathom is closed by reconnecting briefly, pulling an incremental workout delta and activity messages only, then disconnecting. Run that pass about hourly, stretch the gap overnight, and also when the watch appears nearby. Sleep files stay on the open-app sync. Hard failures become Sentry issues. No ongoing notification.

---

## Problem Frame

Watch history stays on the GT5 until the phone asks for it. Fathom already pulls once on open. The hourly `BackgroundSyncWorker` can also pull, but only when backend sync is enabled, and only if the phone has network. When that watch pull throws, the background entry records a breadcrumb and swallows the exception, so Sentry never opens an issue. Holding the radio open all day is the wrong fix: this watch does not emit a workout-finished or step packet on the link Fathom speaks.

---

## Requirements

- R1. While the app is not in the foreground, a paired GT5 with Gate A already passed gets a short reconnect, an incremental pull, and a disconnect.
- R2. The pass runs about once an hour during the day. Between local midnight and 06:00 it runs only when the last successful background watch pass is at least six hours old.
- R3. A watch-presence wake runs the same pass, subject to a minimum gap so a flapping link cannot start a new encrypted session.
- R4. The workout pipe runs only when the resolved window stays incremental: cursor present, run-session parser version current, and no stored row still marked `partial`. A missing cursor, a parser bump, or a partial row skips workouts. The foreground open path keeps those wider pulls.
- R5. The activity pipe on this pass is messages and day totals only. It sets `skipTruSleepSoft` and does not start FileDownload. Sleep files, including the 14-day `SEQUENCE_DATA` window, stay on the open-app sync. Workouts and activity never overlap. `sleep_data.bin` stays out.
- R6. Cursors advance only under the existing repository rules (full success of that pipe). An empty count, a partial, or an error leaves the cursor where it is.
- R7. Hard failures (reconnect error after Gate A, timeout, thrown exception, sync `Left`) are sent to Sentry with a stack trace, a feature tag, a trigger tag, and a stage tag. The event carries no series, file bodies, frame hex, or MAC.
- R8. Soft skips (app resumed, not paired, session not ready, sync busy, night gap, wide-window skip, minimum gap, aborted, no socket to close) stay breadcrumbs. They do not become Sentry issues.
- R9. The watch pass runs when backend sync is disabled and when the phone is offline. A backend push failure does not schedule another watch reconnect.
- R10. No sticky foreground service and no ongoing notification. The one-shot sync on open / resume stays as it is.
- R11. A pass that opens the socket disconnects it when the pass ends, including on failure. A socket already open for the foreground session is left alone, and the background pass does not open a second one.

---

## Scope Boundaries

- Health Industry SDK and Health Kit cloud subscriptions
- A report-threshold capture experiment (the 500 / 100 / one-hour setup)
- Changing what Enable auto-tracking arms
- Home layout, or the one-shot open / resume sync
- Downloading `sleep_data.bin` or any debug physio probe
- An ongoing notification or sticky foreground service
- Reworking the manual Sync Sentry hint that currently includes `failure.message`

### Deferred to Follow-Up Work

- On-device capture of whether this GT5 emits anything after the report-threshold setup, during a walk or after a workout. If a packet shows up, a later plan can replace the hourly reconnect with “connect when that arrives.”

---

## Context & Research

### Relevant Code and Patterns

- `lib/app/background_sync_main.dart` already reconnects, calls `syncFromWatch` for workouts then vitals, and disconnects. It returns immediately when `BackendConfig.isEnabled` is false, and its `catch` only writes a `watch_synced` breadcrumb.
- `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt` schedules that entry hourly, requires network, and skips when `AppForeground.isResumed` is true. `MainActivity` aborts the worker on resume.
- `lib/app/auto_sync_lifecycle.dart` and `lib/core/huawei/one_shot_auto_sync.dart` own the foreground one-shot. `isAutoSyncSessionReady` is `LinkState.connected` only. The one-shot never starts a foreground service.
- Workout window: with a cursor and `runSessionParserVersion` current, start is `last_sync_cursor` minus `cursorOverlapSec` (86400). No cursor uses 14 days. A parser version behind current forces `fullHistoryStartUnix` (2022-06-10). A stored `partial` row widens the start back to that workout. `WorkoutHistoryRepositoryImpl.syncFromWatch` applies those rules.
- Activity window: message sync can follow `last_activity_sync_cursor` minus 6 hours. `HuaweiFitnessDataSync.resolveSleepFileDownloadStartUnix` still pulls sleep files at least 14 days back, because a narrower `SEQUENCE_DATA` download returns a stub and can wipe richer nights. `VitalsRepositoryImpl.syncFromWatch` always passes `skipTruSleepSoft: false`. `dailyHrSamples` from activity sync stays empty.
- `lib/app/background_dependencies.dart` initializes Sentry with `tracesSampleRate` 0, `beforeSend`, and `beforeBreadcrumb`. Issues from `captureException` still send. Transactions from this engine do not.
- `lib/features/home/data/repositories/home_repository_impl.dart` already calls `Sentry.captureException` for manual sync `Left` values. `lib/core/observability/sentry_sync_instrumentation.dart` allowlists backend breadcrumb keys and treats soft schedule outcomes as breadcrumbs.
- `HuaweiSyncLock` is per `HuaweiBtPlugin`. `BackgroundSyncWorker` builds a second plugin, so that lock does not see the UI socket. Activity sync and workout sync must still not overlap on the socket this pass owns.

### Institutional Learnings

- `docs/learnings/2026-07-18-huawei-gt5-companion-poc.md`: sync only after the encrypted session is ready. A workout count of 0 immediately after a session ends means the watch has not stored it yet. Do not treat that empty result as a cursor advance.
- `docs/learnings/2026-07-22-community-prior-art.md`: activity sync and workout sync exclude each other. History is a pull.
- `docs/handoffs/2026-08-12-trusleep-file-sot-shipped-stages-handoff.md`: the two cursors are distinct. Do not advance the activity cursor on partial, empty, or error. Sentry sync payloads stay allowlisted scalars. Scrubbing does not cover arbitrary `contexts`.
- `docs/handoffs/2026-08-13-gt5-physio-dict-file-capture-handoff.md`: `sleep_data.bin` is large. Product sync does not download it. This pass must not start that download.

### External References

- [Health Industry daily activity subscription](https://developer.huawei.com/consumer/en/doc/huaweihealth-Guides/subscribe-daily-health-update-event-0000002376715109) documents step / distance / hour / calorie reports. [Supported devices](https://developer.huawei.com/consumer/en/doc/huaweihealth-Guides/supported-devices-0000002510376967/) does not list Watch GT 5.
- [Health Service Kit subscriptions](https://developer.huawei.com/consumer/en/doc/hmscore-guides/subscription-0000001078496860) notify a server after Huawei’s cloud already has the data. This product stays on the direct link.
- Gadgetbridge pulls history on sync. It sends a report-threshold setup and does not handle a later fitness callback. That capture stays deferred.

---

## Key Technical Decisions

- Extend the existing background entry. A second scheduler would open two encrypted sessions.
- The watch pass is independent of backend sync. Today’s early return when backend sync is off is the bug this plan closes.
- Drop the worker’s required-network constraint. The watch pull is Bluetooth. The backend leg still no-ops when it has nothing to send or nowhere to send it. Worker retry follows the watch pass, not the backend push.
- Do not call today’s `syncFromWatch` unchanged. Workout sync reopens history to 2022 when the parser version is behind, and widens for `partial` rows. Activity sync always file-downloads at least 14 days and re-arms TruSleep. The background pass skips those workout cases and uses a messages-only activity call (`skipTruSleepSoft`, no FileDownload).
- One session, workouts then activity messages. A second connect would cost another full auth. The 4-minute background budget stays on this short pass. It must not wrap the 14-day sleep-file download.
- Night stretching uses `last_background_watch_sync_ms` (success only). The 20-minute flap guard uses `last_background_watch_attempt_ms` (any connect that started). Do not reuse `homeLastSyncAtMs` as either clock. An open-app sync must not suppress the overnight pull, and a night skip must not look like a fresh Home sync.
- On a successful pass that actually ran at least one pipe, update `homeLastSyncAtMs` so Home’s “last synced” label matches the background pull. Foreground resume already reloads preferences.
- Presence uses a companion-device appeared callback, which can wake a stopped app without a tray icon. `ACL_CONNECTED` is not delivered to a stopped app on current Android. The one-time system association dialog is the consent. If the user dismisses it, the hourly pass still runs.
- One native socket per process. The open check is a process-wide native flag, not `syncInFlight` on the background engine. If a socket is already open, skip the background pass and do not disconnect it.
- Sentry issues use `captureException` with tags and the exception type. Do not attach `failure.message`. Do not raise the background `tracesSampleRate`, and do not depend on an `autosync.pass` transaction from this engine.

---

## Open Questions

### Resolved During Planning

- Does the GT5 push on workout end or on steps? Not on the link this app speaks. Industry and cloud subscriptions exist and do not apply to this GT5 path. The plan pulls.
- How fresh, and at what battery cost? About hourly by day, about six hours overnight, plus a presence wake. Each attempt pays for one encrypted session, so a tighter loop is worse for the watch.

### Deferred to Implementation

- Whether companion presence fires for this Classic RFCOMM watch, or only for BLE. Verify on device. If it does not fire, the hourly pass remains the guarantee and presence stays a no-op enqueue.
- The exact process-wide native flag for “a socket is already open.” It cannot be the background engine’s Dart lock: that engine constructs its own `HuaweiBtPlugin`.

---

## High-Level Technical Design

> *This illustrates the intended approach and is directional guidance for review, not implementation specification. The implementing agent should treat it as context, not code to reproduce.*

```mermaid
sequenceDiagram
  participant Clock as Hourly work
  participant Presence as Watch appeared
  participant Pass as Watch pass
  participant Watch as GT5
  participant Sentry
  Clock->>Pass: app not resumed
  Presence->>Pass: gap elapsed
  alt socket already open
    Pass-->>Pass: skip, leave socket
  else night gap still open
    Pass-->>Pass: skip
  else
    Pass->>Watch: reconnect until session ready
    Pass->>Watch: workouts, only if the window stays incremental
    Pass->>Watch: activity messages, no sleep files
    Pass->>Watch: disconnect if this pass opened the socket
  end
  Pass->>Sentry: issue on hard failure, breadcrumb on skip
```

---

## Implementation Units

### U1. Watch pass policy, delta gates, and Sentry

**Goal:** One testable pass that decides whether to connect, runs incremental pipes in order, disconnects sockets it opened, and reports hard failures to Sentry.

**Requirements:** R1, R4, R5, R6, R7, R8, R11

**Dependencies:** None

**Files:**
- Create: `lib/core/huawei/background_watch_sync.dart`
- Modify: `lib/app/background_sync_main.dart`
- Modify: `lib/features/vitals/data/repositories/vitals_repository_impl.dart`
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/huawei/HuaweiFitnessDataSync.kt`
- Test: `test/core/huawei/background_watch_sync_test.dart`
- Test: `test/features/vitals/vitals_repository_test.dart`

**Approach:**
- Move the watch block out of `backgroundSyncMain` into a pass the entry point calls. The entry point still owns the backend push when backend sync is enabled.
- Inputs the pass needs: app resumed, Gate A passed, remembered pairing, link state, whether a process-wide native socket is already open, last background success time, local hour, workout cursor present, run-session parser version current, any local workout still `partial`, sync busy, and the minimum gap since the last attempt.
- Daytime (06:00–23:59): eligible. Night (00:00–05:59): eligible only when last background success is missing or at least six hours old.
- Skip workouts when the cursor is missing, the run-session parser version is behind current, or any stored workout is still `partial`. Those cases stay on the foreground sync.
- Activity on this pass requests messages and day totals with `skipTruSleepSoft` and with FileDownload skipped. Do not call `VitalsRepositoryImpl.syncFromWatch` unchanged. Do not narrow `resolveSleepFileDownloadStartUnix`.
- If workouts are skipped and the activity message pull is also unavailable, do not connect.
- Connect only when `isAutoSyncSessionReady` is still false and no process-wide socket is open. Wait until connected. Then workouts, if eligible, then activity messages. Cursor overlap and “do not advance on partial” stay in the repositories.
- Disconnect in a `finally` only when this pass opened the socket.
- Record `last_background_watch_attempt_ms` whenever a connect starts, including a later timeout or `Left`. The 20-minute gap reads this stamp. Skips that never connect do not write it.
- Record `last_background_watch_sync_ms` only when the pass connected and every pipe it started returned `Right`, including an empty count. The night gate reads this stamp, not the attempt stamp. Do not write it on skip, timeout, or `Left`.
- When that success includes at least one pipe, also set `homeLastSyncAtMs`.
- Hard failure: `Sentry.captureException` with the stack, tags `feature=watch_background_sync`, `trigger` (`periodic` or `presence`), and `stage` (`reconnect`, `workouts`, `activity`, or `disconnect`). No message body, no MAC, no hex, no series. The background engine’s `tracesSampleRate` stays 0. The issue is the capture, not a transaction.
- Soft skip: existing breadcrumb style, outcome only. No `captureException`.
- Minimum gap between attempts: 20 minutes. A presence wake and the hourly tick share it.

**Execution note:** Write the policy tests first. The pass should be callable with fakes for link, repositories, clock, and a Sentry recorder.

**Patterns to follow:**
- `lib/app/background_sync_main.dart` order: reconnect, workouts, vitals, disconnect
- `lib/core/huawei/one_shot_auto_sync.dart` session-ready check and “never start a foreground service”
- `lib/features/home/data/repositories/home_repository_impl.dart` capture on sync failure, tightened so the hint map stays tags only
- `SentrySyncInstrumentation` allowlist

**Test scenarios:**
- Happy path: daytime, workout cursor present, parser current, no partial rows, app not resumed, no socket. Pass connects, syncs workouts, then activity messages with TruSleep soft-enable and FileDownload skipped, disconnects, sets the attempt stamp, the success stamp, and `homeLastSyncAtMs`, and does not capture an exception.
- Happy path: both repository calls return `Right` with an empty count. Timestamps update. Cursors are not written by the pass itself.
- Edge case: local time 02:00 and last background success 2 hours ago. Pass does not connect.
- Edge case: local time 02:00 and last background success 7 hours ago. Pass connects.
- Edge case: local time 02:00 and no prior background success. Pass connects.
- Edge case: workout cursor missing. Workouts are not called. Activity messages still run. Connect still happens. FileDownload is not called.
- Edge case: run-session parser version behind current. Workouts are not called.
- Edge case: a stored workout is `partial`. Workouts are not called.
- Edge case: both workouts skipped and the activity message call is refused. Connect does not happen. No Sentry issue.
- Edge case: attempt 10 minutes after the previous attempt. Pass does not connect.
- Edge case: app resumed. Pass does not connect and does not disconnect.
- Edge case: socket already open. Pass does not call connect, does not sync, and does not disconnect.
- Error path: reconnect throws. `captureException` once with stage `reconnect`. Disconnect is not called if connect never opened a socket.
- Error path: workouts return `Left`. Activity messages still run. `captureException` once with stage `workouts`. Background success timestamp is not written. Disconnect runs if this pass connected.
- Error path: activity messages time out. `captureException` with stage `activity` and the stack. Disconnect runs. FileDownload was not started.
- Integration: activity message mode does not change `resolveSleepFileDownloadStartUnix`. A foreground `syncFromWatch` still downloads the 14-day sleep files.
- Error path: disconnect throws after a successful pull. `captureException` with stage `disconnect`. Success timestamp stays written.
- Integration: a soft “not paired” result writes a breadcrumb outcome and does not call `captureException`.

**Verification:**
- Policy tests cover the scenarios above without a device.
- A thrown watch error in the background entry reaches `captureException` and still reaches `done` on the method channel so the worker cannot hang.

### U2. Run the watch pass without backend sync or network

**Goal:** The hourly worker reaches the watch pass when backend sync is off and when the phone is offline, and a backend failure does not cause another watch session.

**Requirements:** R1, R2, R9, R10

**Dependencies:** U1

**Files:**
- Modify: `lib/app/background_sync_main.dart`
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt`
- Test: `test/core/huawei/background_watch_sync_test.dart`

**Approach:**
- Call the U1 pass before considering backend config. Keep the backend push where it is, gated on `BackendConfig.isEnabled`.
- Remove `NetworkType.CONNECTED` from the periodic request. Keep the one-hour interval and 15-minute flex.
- Worker `Result.success` when the watch pass skipped or finished (including a captured watch error that the pass already reported). `Result.retry` only when the worker itself could not start the engine or the entry never called `done`.
- Do not set `ok` from the backend push. A failed push must not be what schedules the next watch reconnect.
- Keep `AppForeground.isResumed` as a worker-level skip, and keep `MainActivity` abort-on-resume.
- Do not add a foreground service.

**Patterns to follow:**
- `BackgroundSyncWorker.schedule` and `abortIfRunning`
- `lib/app/background_sync_main.dart` channel `done` payload

**Test scenarios:**
- Happy path: backend disabled. Watch pass still runs. Backend push is not called. Channel `done` reports the watch outcome.
- Happy path: backend enabled and push returns not ok. Watch pass still runs once. Worker is not asked to retry because of the push.
- Edge case: app resumed at worker start. Engine is not asked to reconnect. Worker returns success.
- Error path: entry point never signals `done` before the existing worker timeout. Worker returns retry. If that run had already started a connect, the attempt stamp is set and the next start waits out the 20-minute gap.
- Integration: scheduling the periodic work does not register a foreground service.

**Verification:**
- With backend defines omitted, a scheduled run still attempts the watch pass when Gate A has passed.
- Airplane mode does not by itself prevent the watch pass.

### U3. Wake the same pass when the watch appears

**Goal:** When Android reports the associated GT5 appeared, enqueue one run of the same pass, without a tray icon.

**Requirements:** R3, R10, R11

**Dependencies:** U1, U2

**Files:**
- Create: `android/app/src/main/kotlin/com/example/fitness_os/WatchPresenceService.kt`
- Modify: `android/app/src/main/AndroidManifest.xml`
- Modify: `lib/features/device_pairing/data/repositories/device_pairing_repository_impl.dart`
- Test: `test/core/huawei/background_watch_sync_test.dart`

**Approach:**
- After Gate A passes for a remembered watch, request a one-time companion association if one is not stored. The system dialog is the consent. Dismissing it leaves the hourly pass in place.
- On appear, enqueue unique one-time work that runs `backgroundSyncMain` with trigger `presence`. The U1 gap check collapses a presence wake that follows an hourly run, and the reverse.
- On disappear, do nothing. Do not disconnect a foreground socket from this callback.
- Forget / unpair clears the association request state so the next pair can ask again.
- If the appear callback never fires on this Classic watch, leave the service in place and rely on U2. Do not add a foreground service as a fallback.

**Patterns to follow:**
- `BackgroundSyncWorker` unique work and `AppForeground` skip
- Pairing repository Forget path that already clears `last_sync_cursor`

**Test scenarios:**
- Happy path: presence trigger with both cursors and the gap elapsed. The same pass connects, pulls, and disconnects.
- Edge case: presence trigger 5 minutes after a periodic success. Pass does not connect.
- Edge case: association declined. No service error is thrown. Hourly pass still eligible.
- Edge case: Forget. A later appear for the old association does not reconnect.
- Error path: appear callback while a socket is open. Pass skips and does not disconnect.
- Integration: two rapid appear callbacks enqueue one run, not two sessions.

**Verification:**
- A declined association dialog still leaves the hourly worker scheduled.
- No notification channel is created for this pass.

---

## System-Wide Impact

- **Interaction graph:** Hourly worker, companion appear callback, and `backgroundSyncMain` all enter one pass. Foreground `AutoSyncLifecycle` is unchanged and wins when the app is resumed or a socket is already open. Backend push stays behind the watch pass.
- **Error propagation:** Repository `Left` and thrown timeouts become one Sentry issue per stage and a finished `autosync.pass` with status `error`. Soft skips stay breadcrumbs. Worker retry is reserved for a failed engine start.
- **State lifecycle risks:** Two Flutter engines must not open two RFCOMM sockets. Cursors stay inside the repositories. `last_background_watch_attempt_ms` is the flap guard. `last_background_watch_sync_ms` is the night clock. `homeLastSyncAtMs` updates only after a real successful pull.
- **API surface parity:** Manual Sync and one-shot open sync keep their current windows, including the 14-day cold start. This plan does not add a background wide pull.
- **Integration coverage:** Unit tests will not show whether companion presence fires for Classic RFCOMM. That check is on-device. The dart tests prove the pass will not double-connect when the gap or an open socket says no.
- **Unchanged invariants:** One-shot on open, Enable auto-tracking, product exclusion of `sleep_data.bin`, cursor overlap values, and “no sticky foreground service” on `OneShotAutoSync`.

---

## Risks & Dependencies

| Risk | Mitigation |
|------|------------|
| Companion presence never fires for this Classic watch | Hourly pass is the guarantee. Presence stays best-effort. No foreground-service fallback. |
| A full auth every hour costs the watch more than an idle link | Night stretch, 20-minute gap, skip when a socket is open, skip full-history workouts, skip sleep-file download. |
| Calling `syncFromWatch` hourly re-downloads 14 days of sleep files and can reopen workout history to 2022 | Background activity is messages-only. Workout parser bumps and `partial` rows stay on the foreground sync. |
| Background engine and foreground plugin fight over one socket | Process-wide “socket open” skip. Disconnect only a socket this pass opened. |
| Empty workout count just after a session ends advances nothing and looks like a failure | Repositories already leave the cursor. The pass still records success on `Right`, so it does not retry immediately. |
| Sentry hint maps bypass the scrubber | Tags and exception type only. No `failure.message`. |

---

## Documentation / Operational Notes

- Sentry issues for this pass are filtered by `feature=watch_background_sync` and `stage`.
- A missing presence callback on a real GT5 is an operational result, not a failed hourly pass.
- The deferred report-threshold capture is a logged session, not part of this schedule.

---

## Sources & References

- Related code: `lib/app/background_sync_main.dart`, `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt`, `lib/core/huawei/one_shot_auto_sync.dart`
- Learnings: `docs/learnings/2026-07-18-huawei-gt5-companion-poc.md`, `docs/learnings/2026-07-22-community-prior-art.md`
- External: [Industry daily activity events](https://developer.huawei.com/consumer/en/doc/huaweihealth-Guides/subscribe-daily-health-update-event-0000002376715109), [Industry supported devices](https://developer.huawei.com/consumer/en/doc/huaweihealth-Guides/supported-devices-0000002510376967/), [Health Kit subscriptions](https://developer.huawei.com/consumer/en/doc/hmscore-guides/subscription-0000001078496860)
