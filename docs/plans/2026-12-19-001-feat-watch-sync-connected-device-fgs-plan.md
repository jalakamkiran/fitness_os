---
title: "feat: Short-lived connectedDevice FGS for background watch sync"
type: feat
status: completed
date: 2026-12-19
deepened: 2026-12-19
---

# feat: Short-lived connectedDevice FGS for background watch sync

## Summary

Make killed-app GT5 delta sync reliable by borrowing Gadgetbridge’s Companion Device presence bridge and pairing it with a **short-lived** `connectedDevice` foreground service that owns the RFCOMM/HiChain pass and **persists locally**. Backend upload stays **after** local write (best-effort; not why the FGS stays up). On success the notification clears and the service stops; on **not connected / connection failure** the tray notification is updated with the failure reason and **stays** until the user dismisses it or a later successful sync clears it. Keep WorkManager as the schedule/backup wake (2‑minute test one-shots for now) without illegally promoting a cold worker to FGS. Amend the Dec‑13 “no FGS” rule to allow this sync/failure notification pattern (not an always-on companion tray).

---

## Problem Frame

Background sync today runs as a plain `CoroutineWorker` that spins a headless Flutter engine and Classic RFCOMM. When the app is killed or the process is cached, JobScheduler can cancel the worker mid-HiChain. Timeout/cancel often never reaches a useful `done` log, so workouts/vitals never land. A wake lock alone does not stop that. Cold `WorkManager.setForeground` / `startForegroundService` from the background throws `ForegroundServiceStartNotAllowedException` unless a Companion Device exemption applies. The DEV.to “GATT PendingIntent” hybrid is invalid (`connectGatt(..., PendingIntent)` does not exist).

---

## Requirements

**Presence / FGS**
- R1. On Companion Device presence (appear / `EVENT_BT_CONNECTED` / self-managed appear), start a short-lived `connectedDevice` FGS that runs the existing incremental watch pass.
- R2. Notification lifecycle:
  - While syncing: ongoing “Syncing watch…” (or equivalent) FGS notification.
  - On **success** (or soft skip that never attempted connect): clear notification and `stopSelf`.
  - On **not connected / connection failure** (reconnect timeout, session never ready, hard reconnect `Left`/throw, RFCOMM open failure): update the tray notification to state the failure in plain language and **keep it posted** until the user dismisses it, taps through to the app, or a later successful sync replaces/clears it. Do not silently remove a connect-failure notification.
  - Still not Gadgetbridge always-on companion UX: idle success leaves no tray icon.
- R4. Presence CDS stays a thin bridge (Gadgetbridge pattern): system binds CDS → `startForegroundService` synchronously in the callback. Do not put RFCOMM work inside `CompanionDeviceService`. On start failure, log `fgs_denied` and rely on WM cadence — no parallel presence-WM primary path.

**WM / schedule**
- R3. WorkManager remains the schedule/backup cadence (keep the current 2‑minute test one-shot chain). Default path never cold-promotes to FGS (`setForeground` / `startForegroundService` from the worker).
- R8. Chain matrix (test mode): arm next 2‑minute shot after orderly `done` or timeout teardown from Worker **or** FGS; do **not** chain on `CancellationException`, UI abort, or `fgs_denied`.

**Dec‑13 preserve + amend**
- R5. Preserve abort-on-resume, single process-wide RFCOMM socket, incremental workout/activity gates, flap/night gaps, and cursor rules from the Dec‑13 background watch plan (enforce gaps before engine create).
- R6. Amend Dec‑13 **R10** and supersede Dec‑13 U2/U3 “do not add a foreground service” / “no FGS fallback” language for this cut: short-lived background sync FGS allowed; residual **failure** notifications allowed; sticky always-on companion FGS and foreground one-shot FGS still forbidden.

**Observability**
- R7. Cancel, timeout, connect failure, FGS-start-denied, and Dart `done` are distinct, logged stages (`FOS_BG` / Sentry breadcrumbs as appropriate).

**Local vs backend**
- R9. Under the `connectedDevice` FGS, the protected work is watch connect → incremental sync → **local persist**. Backend upload (existing `BackendPusher` when enabled) runs **after** local write as best-effort: either after FGS stop/detach in the same headless entry, or as a short follow-up that does **not** extend `connectedDevice` for network. Backend failure must not show as a watch connect-failure tray notification, must not keep the residual failure notif up, and must not schedule another watch reconnect (same Dec‑13 rule).

---

## Scope Boundaries

- Sticky always-on companion FGS while idle/successful (Gadgetbridge `DeviceCommunicationService` product model) — failure residual notifications are in scope per R2
- Holding `connectedDevice` FGS open to wait on backend/cloud upload
- Declaring backend upload as a reason to promote WM to FGS
- Hallucinated BLE `connectGatt(PendingIntent)` patterns
- Live workout / continuous HR streaming FGS
- Changing open-app / resume one-shot sync product windows
- Health Kit / Industry cloud subscriptions
- Downloading `sleep_data.bin` or widening background FileDownload
- Shipping production cadence change in this cut (hourly restore stays a TEMP flag flip)

### Deferred to Follow-Up Work

- Re-evaluate whether Classic ACL that never drops makes presence rare on GT5; if so, tighten WM cadence or add user-visible “sync when nearby” UX
- Gadgetbridge-style `StartObservingAll` re-arm on every process start (only if force-stop validation shows observation dropped)
- Play Console FGS declaration copy for `connectedDevice`
- Optional `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` if `RUN_IN_BACKGROUND` proves insufficient on a target OEM

---

## Context & Research

### Relevant Code and Patterns

- `android/app/src/main/kotlin/com/example/fitness_os/WatchPresenceService.kt` — CDS already receives presence; today only enqueues WM
- `android/app/src/main/kotlin/com/example/fitness_os/WatchPresenceWork.kt` — unique presence work; early-returns when `usesForegroundService` is true (flag semantics must be rewritten)
- `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt` — headless engine + wake lock + 8‑min `done` await + 2‑min test chain
- `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncPolicy.kt` — `usesForegroundService=false` currently means “no FGS”; if flipped true it **disables** WM enqueue
- `android/app/src/main/kotlin/com/example/fitness_os/huawei/HuaweiBtPlugin.kt` — associate + `startObservingDevicePresence` already implemented
- `lib/app/background_sync_main.dart` / `lib/core/huawei/background_watch_sync.dart` — pass policy; R10 hard-disables FGS starter
- `docs/plans/2026-12-13-001-feat-background-watch-delta-sync-plan.md` — shipped delta sync; R10/U2/U3 forbade FGS

### Institutional Learnings

- Dec‑13 plan: hourly/WM is the freshness guarantee; presence is best-effort; no sticky FGS
- POC learnings: Classic RFCOMM (not GATT) for product data; sync only after session ready
- Wire-spec: abort mid-Totals risks watch-side sync flag advancing without local store — prefer orderly disconnect after pipe boundaries

### External References

- Android CDM / presence: https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing
- Background FGS restrictions + companion exemptions: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- BLE background (connect only as long as needed; `connectedDevice` for sync task): https://developer.android.com/develop/connectivity/bluetooth/ble/background
- WorkManager long-running / `setForeground` (does not bypass BG FGS ban): https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running
- Gadgetbridge: CDS thin bridge → reconnect intent; sticky `DeviceCommunicationService` is `connectedDevice` FGS — **borrow CDS shape only**
  - https://codeberg.org/Freeyourgadget/Gadgetbridge/src/branch/master/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/service/GBCompanionDeviceService.java
  - https://gadgetbridge.org/basics/pairing/companion-device/
- Short-lived sync FGS precedents: Sahha health SDK (notification dismisses when sync done); Omi sync/BLE FGS start-stop; Android docs “disconnect once task completed”
- Context7 libraries used in research: `/websites/developer_android`, `/androidx/androidx`

---

## Key Technical Decisions

- **Short-lived `connectedDevice` FGS for the sync window** — reliability without Gadgetbridge’s always-on idle companion cost.
- **Local-first under FGS; backend after** — FGS protects Classic RFCOMM + local persist only (`connectedDevice` type fit). Backend push stays best-effort after local success (same headless entry post-detach/stop, or follow-up work). Do not add `dataSync` solely to keep FGS up for cloud. Push failure ≠ watch connect failure for R2 tray UX.
- **Connect-failure residual notification** — on not-connected / connection failure, update the notification text to the failure reason and keep it in the tray. Prefer `stopForeground(STOP_FOREGROUND_DETACH)` (or equivalent) then `stopSelf` so the **notification stays** without holding a `connectedDevice` FGS forever; include a dismiss / open-app action. Soft skips and success still fully clear the notification. Exact copy deferred to implementation; content must not include MAC/hex/payloads.
- **CDS starts the sync FGS directly** (GB bridge pattern) — legal BG start via Companion Device exemption; do not rely on WM→FGS from a cold job. WM never calls `startForegroundService` / `setForeground` in the default path.
- **WorkManager stays schedule/backup** — keeps 2‑min test chain; runs the shared pass runner under wake lock **without** FGS. When presence is rare, this path remains cancelable mid-HiChain (same class of risk as today) — FGS reliability is for the presence/exemption path, not a claim that WM backup is equally protected.
- **Rewrite `usesForegroundService`** — today’s `true` early-returns every enqueue and would kill backup. Invert to a single semantic: presence may start FGS **and** WM continues to schedule; hardcode no WM cold promote (do not ship a three-flag config matrix).
- **Extract shared “run watch pass engine”** from `BackgroundSyncWorker` so FGS and Worker share one implementation (engine, channel, abort, teardown) plus one process-wide pass-in-flight registry used by CDS, Worker, and UI abort.
- **Abort covers FGS** — `MainActivity.abortIfRunning` must stop Worker **and** FGS (`stopService` / running handle + `forceDisconnect` + Dart `abort`).
- **Test-chain after FGS** — shared runner / FGS `finally` calls `scheduleNextTestPass` on `done`/timeout per R8 so presence-only wakes still arm the 2‑minute cadence.
- **`POST_NOTIFICATIONS` denied** — still attempt FGS start (service can run with limited shade visibility on some OEMs); log `fgs_notification_limited`; do not skip the entire pass solely for denial. Pairing/onboarding should still request the permission.
- **Reject DEV.to PendingIntent GATT** — Classic RFCOMM only; real PendingIntent BLE API is scan-only and out of scope.
- **Amend Dec‑13 R10 + U2/U3 FGS bans** in this plan’s requirements and tests; do not silently contradict the completed plan.

---

## Open Questions

### Resolved During Planning

- Short-lived vs long-lived FGS?: **Short-lived while syncing**; **failure notification may remain** after the service stops (not an idle always-on companion).
- Connect failure tray behavior?: **State the failure and keep the notification** until dismiss / open app / later success clears it.
- Backend under FGS?: **No** — local persist under FGS; backend upload after, best-effort (R9).
- Borrow GB sticky DCS or only CDS?: **CDS bridge only**; replace DCS with short-lived sync FGS (+ residual failure notif).
- WM→FGS from cold background?: **Not the primary path**; illegal without exemption.
- Test cadence?: Keep **2‑minute** one-shot chain for this cut.

### Deferred to Implementation

- Exact notification copy and channel importance (must be visible enough for FGS; avoid silent/min channels on first start). Failure strings stay generic (“Couldn’t connect to watch”, “Sync timed out”) — no MAC/hex.
- Whether to add explicit `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` after OEM testing (already have `REQUEST_COMPANION_RUN_IN_BACKGROUND`).
- Whether presence fires reliably for this GT5 Classic ACL (already known risk; WM remains floor).

---

## High-Level Technical Design

> *This illustrates the intended approach and is directional guidance for review, not implementation specification. The implementing agent should treat it as context, not code to reproduce.*

```mermaid
sequenceDiagram
  participant CDM as CompanionDeviceManager
  participant CDS as WatchPresenceService
  participant FGS as WatchSyncForegroundService
  participant Dart as backgroundSyncMain
  participant WM as BackgroundSyncWorker
  participant UI as MainActivity

  CDM->>CDS: bind on appear / BT_CONNECTED
  CDS->>FGS: startForegroundService (companion exemption)
  FGS->>FGS: startForeground(connectedDevice)
  FGS->>Dart: headless engine + watch pass
  Dart-->>FGS: local persist done or connect failure
  alt success / soft skip
    FGS->>FGS: clear notif, stopSelf / detach
    Note over Dart: backend push best-effort after local (not under connectedDevice)
  else not connected / connect failure
    FGS->>FGS: failure notif stays, detach + stopSelf
  end
  FGS->>WM: scheduleNextTestPass (test mode)

  Note over WM: periodic/2m backup without cold FGS promote
  WM->>Dart: shared pass runner (wake lock)
  Dart-->>WM: done

  UI->>FGS: abortIfRunning on resume
  FGS->>Dart: abort + forceDisconnect
```

Shared runner responsibilities: create `FlutterEngine`, register `HuaweiBtPlugin`, await `done` / timeout, destroy engine, release wake lock if held, clear process-wide “pass in flight,” honor abort.

---

## Implementation Units

### U1. Manifest, notification channel, and policy rewrite

**Goal:** Declare `connectedDevice` FGS correctly and replace the `usesForegroundService` kill-switch with explicit hybrid policy.

**Requirements:** R2, R3, R6

**Dependencies:** None

**Files:**
- Modify: `android/app/src/main/AndroidManifest.xml`
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncPolicy.kt`
- Create or modify: notification resources / helper used by the sync FGS (channel id dedicated to watch sync; do not reuse meal reminders)
- Test: `android/app/src/test/java/com/example/fitness_os/BackgroundWatchScheduleTest.kt`

**Approach:**
- Add `FOREGROUND_SERVICE_CONNECTED_DEVICE`.
- Declare sync `<service>` with `android:foregroundServiceType="connectedDevice"` and `exported=false`.
- Keep CDS declaration as today (`WatchPresenceService`).
- Invert the kill-switch boolean so enabling the FGS path does **not** disable WM schedule/chain. Do not introduce a multi-flag promotion matrix.
- Update tests that currently assert `usesForegroundService == false` to the new hybrid meaning.

**Patterns to follow:** Android FGS type docs; existing meal notification permission UX only as a reference for `POST_NOTIFICATIONS`, not channel reuse.

**Test scenarios:**
- Happy path: policy allows WM schedule while FGS path is enabled.
- Edge case: presence enqueue/start path is not disabled by the old kill-switch.
- Edge case: WM cold FGS promote flag is false by default.

**Verification:** Manifest merge includes `connectedDevice` on the sync service; unit tests encode hybrid policy, not “FGS means disable WM.”

---

### U2. Short-lived WatchSyncForegroundService + shared pass runner

**Goal:** Own the RFCOMM sync window under `connectedDevice` FGS and share engine lifecycle with the Worker.

**Requirements:** R1, R2, R5, R7, R9

**Dependencies:** U1

**Files:**
- Create: `android/app/src/main/kotlin/com/example/fitness_os/WatchSyncForegroundService.kt` (name may vary)
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt` (delegate to shared runner)
- Create: shared runner helper in the same package (extract from Worker)
- Modify: `lib/app/background_sync_main.dart` (order: watch/local first; backend after FGS teardown signal or after local success without extending FGS)
- Test: `android/app/src/test/java/com/example/fitness_os/BackgroundWatchScheduleTest.kt` (policy / lifecycle hooks as unit-testable)
- Test: extend Dart tests only where entry contracts change — `test/core/huawei/background_watch_sync_test.dart`

**Approach:**
- On start: `startForeground` with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` + syncing notification; then run shared pass (trigger from intent extras).
- **R9 ordering:** FGS-covered work ends when local watch pipes finish (persist). Signal native to stop/detach FGS before or without waiting on backend. Keep existing `runBackgroundSync` watch-then-push shape, but push must not block FGS teardown and must not drive R2 failure notifs.
- Outcome handling (R2):
  - **Success / soft skip (no connect attempt):** destroy engine (or keep engine only if push still needs it **after** FGS detach — prefer finishing push without holding `connectedDevice`), clear running handle, fully clear notification, `stopSelf`.
  - **Not connected / connection failure / reconnect timeout / session never ready:** destroy engine + disconnect sockets this pass opened; update notification to failure text; **detach so the notification stays in the tray** (`STOP_FOREGROUND_DETACH` or post a same-id status notification), then `stopSelf` so the `connectedDevice` FGS does not linger. Offer dismiss + open-app actions. A later successful sync must clear any residual failure notification. Skip backend push when watch never synced.
  - **UI abort:** treat as abort (clear or brief “Sync cancelled” then clear) — do not leave a scary connect-failure tile for an intentional UI takeover.
- On `done`/timeout in test mode call `scheduleNextTestPass` (R8) after teardown regardless of residual failure notif.
- Process-wide pass-in-flight registry so CDS + WM cannot start two engines/sockets; UI abort uses the same registry.
- Keep 8‑minute upper bound consistent with today’s worker timeout unless implementation finds a cleaner bound.
- Log pass stages after the service is foreground (`startForeground` ok, `done`, `timeout`, `abort`, `connect_failed`) — CDS owns `fgs_denied` when `startForegroundService` throws.

**Patterns to follow:** Current `BackgroundSyncWorker.runWatchPass`; Sahha-style dismiss on **success**; residual failure status notification (detach) rather than GB always-on FGS; GB’s separation of CDS vs work service.

**Test scenarios:**
- Happy path: runner completes with successful local sync → notification cleared → `stopSelf`; backend push may run after without re-raising FGS.
- Error path: reconnect timeout / not connected → failure notification text set → notification still posted after service stops; backend not invoked.
- Error path: missing `done` before timeout → logged timeout → failure (or timeout) residual notification stays.
- Error path: abort mid-pass → `forceDisconnect` + Dart abort → no lingering connect-failure notification (or cleared cancel).
- Error path: local sync ok, backend push fails → no residual connect-failure tray; watch data remains local; no extra watch reconnect scheduled.
- Edge case: second start while pass in flight → no second RFCOMM; log skip.
- Edge case: later successful sync clears a prior residual failure notification.
- Integration: Worker and FGS call the same runner entry (characterization via extracted API).

**Verification:** Device shows syncing notif → on connect failure, tray still shows failure text after service stops; on success, tray is empty.

---

### U3. CDS presence bridge starts FGS (Gadgetbridge-shaped)

**Goal:** Change `WatchPresenceService` from “enqueue WM only” to “start short-lived sync FGS,” matching GB’s thin CDS → work-service handoff.

**Requirements:** R1, R4, R8

**Dependencies:** U2

**Files:**
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/WatchPresenceService.kt`
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/WatchPresenceWork.kt` (deprecate enqueue-as-primary or gate behind policy)
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/huawei/HuaweiBtPlugin.kt` only if re-arming `startObservingDevicePresence` on process start is required (GB `StartObservingAll` on app init)
- Test: `android/app/src/test/java/com/example/fitness_os/BackgroundWatchScheduleTest.kt`

**Approach:**
- On appear / BT connected / self-managed appear: call `startForegroundService` **before returning** from the CDS callback with `trigger=presence` if app not resumed and no pass in flight. Gap/night/resumed checks still apply before starting work (Dart pass and/or a cheap pre-check).
- Disappear: leave no-op (do not tear down a foreground UI socket; let in-flight FGS finish or timeout).
- On `startForegroundService` failure: log `fgs_denied`; do **not** add a parallel presence→WM primary/fallback product path — existing WM cadence remains the floor.
- Association + observe presence after Gate A stays as today. Treat Gadgetbridge-style `StartObservingAll` re-arm on process start as follow-up unless force-stop validation shows observation was dropped.

**Patterns to follow:** Gadgetbridge `GBCompanionDeviceService` → reconnect trigger; existing `observePresence` / `disassociateCompanion`.

**Test scenarios:**
- Happy path: presence start intent carries `trigger=presence`.
- Edge case: app resumed → CDS does not start FGS.
- Edge case: pass already in flight → CDS does not start a second FGS.
- Edge case: association missing → log soft skip; WM schedule still eligible.

**Verification:** With association + observe active, bringing the watch into connect/appear starts FGS without relying on WM.

---

### U4. WorkManager backup, abort surface, and observability

**Goal:** Keep 2‑minute/hourly scheduling reliable, abort both runners from UI resume, and make silent kills diagnosable.

**Requirements:** R3, R5, R7, R8, R9

**Dependencies:** U2, U3

**Files:**
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/BackgroundSyncWorker.kt`
- Modify: `android/app/src/main/kotlin/com/example/fitness_os/MainActivity.kt` (abort targets FGS + Worker)
- Modify: `lib/app/background_sync_main.dart` (amend R10 comment / remove dead “never start FGS” hard-zero if a native starter is no longer the Dart responsibility)
- Modify: `test/core/huawei/background_watch_sync_test.dart` (distinguish sticky forever-FGS vs short-lived native-owned FGS)
- Modify: `android/app/src/test/java/com/example/fitness_os/BackgroundWatchScheduleTest.kt`

**Approach:**
- Worker continues to schedule and run shared runner without cold `setForeground` / `startForegroundService`.
- `abortIfRunning` stops FGS service + worker abort via the shared pass-in-flight registry.
- Log stages: `start`, `done`, `timeout`, `cancel` (`CancellationException`), `abort`; CDS logs `fgs_denied`.
- Apply R8 chain matrix; keep OneShotAutoSync “never sticky FGS” for the foreground open path.

**Patterns to follow:** Existing cancel-vs-chain rules in `BackgroundSyncPolicy`; Sentry allowlist for soft vs hard failures.

**Test scenarios:**
- Happy path: Worker completes → chains next test shot when enabled.
- Error path: `CancellationException` → no chain.
- Error path: timeout → logged as timeout; chain policy explicit (prefer chain for test cadence only after orderly teardown).
- Integration: resume abort stops FGS running handle.
- Edge case: Dart tests no longer require “entry never starts FGS” if FGS is native-owned; assert foreground one-shot still never starts sticky FGS.

**Verification:** Kill-app + presence or WM wake produces either complete `done` under FGS or a visible `cancel`/`timeout`/`fgs_denied` log — not a silent mid-auth drop.

---

## System-Wide Impact

- **Interaction graph:** CDS → FGS → Dart pass; WM → Dart pass; UI abort wins; foreground one-shot unchanged.
- **Error propagation:** Hard watch failures still Sentry-tagged `watch_background_sync`; FGS denial and WM cancel are diagnostics first (breadcrumb / native log), not new crash spam. Backend push failures stay non-blocking for watch cursors and must not reuse the connect-failure residual notification (R9).
- **State lifecycle:** One RFCOMM socket; one pass in flight; syncing notification lifetime equals FGS lifetime; **failure residual notification** may outlive the service until dismiss/success.
- **Unchanged invariants:** Incremental background pipes; no background sleep FileDownload; repositories own cursors; idle/success sticky companion tray still out of product scope.

---

## Risks & Dependencies

| Risk | Mitigation |
|------|------------|
| Presence never fires while Classic ACL stays connected | WM 2‑min/hourly remains freshness floor; document as accepted |
| `POST_NOTIFICATIONS` denied | FGS may still run with limited shade visibility; log; ensure sync channel created; request permission in existing pairing/onboarding UX if missing |
| Cold WM tries FGS and crashes start path | Default: WM never cold-starts FGS; catch if any promote path exists |
| Dual engines from CDS + WM race | Process-wide pass-in-flight gate before engine create |
| Abort mid-Totals loses watch-side data | Keep orderly abort + disconnect; same Dec‑13 risk |
| Android 16 job quota for WM+FGS hybrids | Prefer direct FGS from CDS for the long pass; WM stays short/backup |
| Playing against completed Dec‑13 R10 | Explicit amend in this plan + test updates |

---

## Shortcomings (explicit)

1. **Not a full Gadgetbridge port** — no always-on link, no gadget notification relay.
2. **CDM presence is edge-triggered** — if the watch never disconnects, presence won’t re-fire; WM must carry cadence.
3. **WM backup is not equally protected** — without FGS, JobScheduler can still cancel mid-HiChain; this plan fixes the *presence/exemption* path first.
4. **FGS does not make HiChain faster** — it only keeps the process alive long enough to finish.
5. **Exemption depends on valid association + observing presence** — force-stop / forgotten association falls back to fragile WM-only behavior until re-associated.
6. **2‑minute cadence is test-only** — still TEMP alongside Dart `useFastBackgroundWatchGaps`.
7. **No Flutter pub plugin dependency required** — stay on existing native CDS + headless engine; `companion_device_manager` is reference-only.

---

## Documentation / Operational Notes

- Device validation (success): associate companion → force-stop app → trigger appear/BT connect → confirm syncing FGS notification → sync → notification clears → prefs/cursors advanced.
- Device validation (failure): force BT off or unpaired path → presence/WM wake → syncing notif → failure text remains in tray after service stops → user can dismiss; later success clears it.
- Compare logs: `FOS_BG` stages must show cancel/timeout/fgs_denied distinctly from successful `done`.
- Mark TEMP flags before ship: `USE_FAST_TEST_SCHEDULE`, `useFastBackgroundWatchGaps`.

---

## Sources & References

- Origin/prior plan: `docs/plans/2026-12-13-001-feat-background-watch-delta-sync-plan.md`
- Code: `WatchPresenceService.kt`, `BackgroundSyncWorker.kt`, `BackgroundSyncPolicy.kt`, `HuaweiBtPlugin.kt` (CDM associate/observe), `background_watch_sync.dart`
- Gadgetbridge CDS + companion pairing docs (links above)
- Android / Context7: companion pairing, BG FGS restrictions, BLE background, WorkManager long-running
