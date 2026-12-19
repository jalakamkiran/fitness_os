import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:get_it/get_it.dart';
import 'package:sentry_flutter/sentry_flutter.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:fitness_os/app/background_dependencies.dart';
import 'package:fitness_os/core/backend/backend_config.dart';
import 'package:fitness_os/core/backend/backend_sync_service.dart';
import 'package:fitness_os/core/backend/sync_models.dart';
import 'package:fitness_os/core/huawei/background_watch_sync.dart';
import 'package:fitness_os/core/huawei/huawei_link.dart';
import 'package:fitness_os/core/observability/sentry_sync_instrumentation.dart';
import 'package:fitness_os/features/device_pairing/domain/gate_a_prefs.dart';
import 'package:fitness_os/features/device_pairing/domain/repositories/device_pairing_repository.dart';
import 'package:fitness_os/features/vitals/domain/repositories/vitals_repository.dart';
import 'package:fitness_os/features/workout_history/domain/repositories/workout_history_repository.dart';

class BackgroundEntryResult {
  const BackgroundEntryResult({
    required this.ok,
    required this.watchSynced,
    required this.pushed,
    this.skip,
    this.hardFailure = false,
    this.connectFailed = false,
    this.aborted = false,
  });

  final bool ok;
  final bool watchSynced;
  final int pushed;
  final String? skip;
  final bool hardFailure;
  final bool connectFailed;
  final bool aborted;
}

Map<String, Object?> backgroundSyncDonePayload(BackgroundEntryResult result) {
  return {
    'ok': result.ok,
    'watchSynced': result.watchSynced,
    'pushed': result.pushed,
    'skip': result.skip,
    'hardFailure': result.hardFailure,
    'connectFailed': result.connectFailed,
    'aborted': result.aborted,
  };
}

Map<String, Object?> backgroundWatchFinishedPayload(BackgroundEntryResult result) {
  return {
    'ok': result.ok,
    'watchSynced': result.watchSynced,
    'pushed': 0,
    'skip': result.skip,
    'hardFailure': result.hardFailure,
    'connectFailed': result.connectFailed,
    'aborted': result.aborted,
  };
}

/// Watch/local first. Backend push is best-effort after local and must not
/// keep a connectedDevice FGS up (native detaches on [onWatchFinished]).
///
/// Sticky forever-FGS is still forbidden from this Dart entry — the short-lived
/// sync FGS is owned by native Companion Device presence.
Future<BackgroundEntryResult> runBackgroundSync({
  required bool backendEnabled,
  required bool Function() aborted,
  required Future<BackgroundWatchPassResult> Function() runWatchPass,
  required Future<PushOutcome> Function() push,
  required Future<void> Function() reconcile,
  Future<void> Function(BackgroundEntryResult watchOnly)? onWatchFinished,
}) async {
  // Short-lived connectedDevice FGS is native/CDS-owned. This entry never
  // starts a sticky companion FGS.

  var watchSynced = false;
  var hardFailure = false;
  var connectFailed = false;
  String? skip;
  try {
    final watch = await runWatchPass();
    watchSynced = watch.watchSynced;
    hardFailure = watch.hardFailure;
    connectFailed = watch.connectFailed;
    skip = watch.skip?.name;
  } catch (_) {
    watchSynced = false;
    hardFailure = true;
    connectFailed = true;
  }

  final watchOnly = BackgroundEntryResult(
    ok: true,
    watchSynced: watchSynced,
    pushed: 0,
    skip: skip,
    hardFailure: hardFailure,
    connectFailed: connectFailed,
    aborted: aborted() || skip == BackgroundWatchSkip.aborted.name,
  );
  await onWatchFinished?.call(watchOnly);

  var pushed = 0;
  // Backend only after local success; connect failure must not schedule reconnect.
  if (backendEnabled && !aborted() && watchSynced && !hardFailure) {
    try {
      final first = await push();
      final second = await push();
      await reconcile();
      if (first.ok || second.ok) pushed = 1;
    } catch (_) {
      pushed = 0;
    }
  }

  return BackgroundEntryResult(
    ok: true,
    watchSynced: watchSynced,
    pushed: pushed,
    skip: skip,
    hardFailure: hardFailure,
    connectFailed: connectFailed,
    aborted: aborted() || skip == BackgroundWatchSkip.aborted.name,
  );
}

@pragma('vm:entry-point')
Future<void> backgroundSyncMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  await initBackgroundDependencies();

  const channel = MethodChannel('fathom/background_sync');
  var aborted = false;
  channel.setMethodCallHandler((call) async {
    if (call.method == 'abort') {
      aborted = true;
    }
    return null;
  });

  var result = const BackgroundEntryResult(
    ok: true,
    watchSynced: false,
    pushed: 0,
  );
  try {
    final triggerName = await channel.invokeMethod<String>('trigger');
    final trigger = triggerName == BackgroundWatchTrigger.presence.name
        ? BackgroundWatchTrigger.presence
        : BackgroundWatchTrigger.periodic;
    final appResumed = await channel.invokeMethod<bool>('appResumed') ?? false;
    result = await runBackgroundSync(
      backendEnabled: BackendConfig.isEnabled,
      aborted: () => aborted,
      runWatchPass: () => _runWatchPass(
        trigger: trigger,
        appResumed: appResumed,
        aborted: () => aborted,
      ),
      push: () async {
        await SentrySyncInstrumentation.addBackendSyncBreadcrumb(
          'background_push',
        );
        return GetIt.I<BackendPusher>().push(SyncTrigger.background);
      },
      reconcile: () async {
        if (!GetIt.I.isRegistered<BackendSyncService>()) return;
        await GetIt.I<BackendSyncService>().reconcileIfDue();
      },
      onWatchFinished: (watchOnly) async {
        try {
          await channel.invokeMethod<void>(
            'watchPassFinished',
            backgroundWatchFinishedPayload(watchOnly),
          );
        } catch (_) {}
      },
    );
  } catch (error, stackTrace) {
    await SentrySyncInstrumentation.captureWatchBackgroundException(
      error: error,
      stackTrace: stackTrace,
      trigger: BackgroundWatchTrigger.periodic.name,
      stage: 'reconnect',
    );
  }

  // ignore: avoid_print — visible under `adb logcat -s flutter FOS_BG`
  print(
    '[FOS_BG] dart done ok=${result.ok} watchSynced=${result.watchSynced} '
    'pushed=${result.pushed} skip=${result.skip} hardFailure=${result.hardFailure}',
  );
  try {
    await channel.invokeMethod<void>('done', backgroundSyncDonePayload(result));
  } catch (_) {}
}

Future<BackgroundWatchPassResult> _runWatchPass({
  required BackgroundWatchTrigger trigger,
  required bool appResumed,
  required bool Function() aborted,
}) async {
  final sl = GetIt.I;
  final pairing = sl<DevicePairingRepository>();
  final link = sl<HuaweiLink>();
  final workouts = sl<WorkoutHistoryRepository>();
  final vitals = sl<VitalsRepository>();
  final prefs = sl<SharedPreferences>();
  final socketOpen = await _readFlag(link.isProcessSocketOpen);
  final nativeBusy = await _readFlag(link.isProcessSyncBusy);

  final pass = BackgroundWatchSync(
    prefs: prefs,
    now: DateTime.now,
    isAppResumed: () => appResumed,
    gateAPassed: () => prefs.getBool(GateAPrefs.gateAPassed) ?? false,
    hasRememberedPairing: () =>
        (prefs.getString(GateAPrefs.rememberedMac) ?? '').isNotEmpty,
    linkState: () => link.state,
    socketAlreadyOpen: () => socketOpen,
    syncBusy: () => nativeBusy || link.syncInFlight,
    isAborted: aborted,
    connect: (mark) =>
        _connectRemembered(pairing: pairing, link: link, mark: mark),
    syncWorkouts: () => workouts.syncFromWatch(),
    syncVitals: () => vitals.syncFromWatch(),
    disconnect: () => link.disconnect(),
    captureException: (capture) {
      return SentrySyncInstrumentation.captureWatchBackgroundException(
        error: capture.exception,
        stackTrace: capture.stackTrace,
        trigger: capture.trigger,
        stage: capture.stage,
      );
    },
    addBreadcrumb: SentrySyncInstrumentation.addWatchPassBreadcrumb,
    startTransaction: (triggerName) {
      final span = SentrySyncInstrumentation.startPassTransaction(
        trigger: triggerName,
      );
      span?.setTag('feature', watchBackgroundSyncFeature);
      return _SentryWatchTransaction(span);
    },
  );
  return pass.run(trigger);
}

Future<bool> _readFlag(Future<bool> Function() read) async {
  try {
    return await read();
  } catch (_) {
    return false;
  }
}

Future<void> _connectRemembered({
  required DevicePairingRepository pairing,
  required HuaweiLink link,
  required void Function() mark,
}) async {
  await pairing.startLink();
  try {
    // Live re-check: FG lifecycle may have opened RFCOMM after the pass
    // skipReasons snapshot.
    if (await _readFlag(link.isProcessSocketOpen)) {
      // ignore: avoid_print
      print('[FOS_BG] FAIL stage=reconnect reason=socket_already_open');
      throw const WatchReconnectFailure();
    }
    final reconnect = await pairing.reconnectRemembered().timeout(
      const Duration(seconds: 90),
    );
    if (await _readFlag(link.isProcessSocketOpen)) mark();
    if (reconnect.isLeft) {
      throw const WatchReconnectFailure();
    }
  } on WatchReconnectFailure {
    rethrow;
  } on TimeoutException {
    if (await _readFlag(link.isProcessSocketOpen)) mark();
    rethrow;
  } catch (_, stackTrace) {
    if (await _readFlag(link.isProcessSocketOpen)) mark();
    Error.throwWithStackTrace(const WatchReconnectFailure(), stackTrace);
  }
}

class _SentryWatchTransaction implements WatchPassTransaction {
  _SentryWatchTransaction(this._span);

  final ISentrySpan? _span;

  @override
  Future<void> finish(String status) {
    return SentrySyncInstrumentation.finishWithStatus(_span, status: status);
  }
}
