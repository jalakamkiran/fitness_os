import 'dart:async';

import 'package:shared_preferences/shared_preferences.dart';

import 'package:fitness_os/core/error/failures.dart';
import 'package:fitness_os/core/huawei/huawei_link.dart';
import 'package:fitness_os/core/huawei/one_shot_auto_sync.dart';
import 'package:fitness_os/core/utils/either.dart';
import 'package:fitness_os/features/device_pairing/domain/gate_a_prefs.dart';
import 'package:fitness_os/features/vitals/data/repositories/vitals_repository_impl.dart';
import 'package:fitness_os/features/vitals/domain/repositories/vitals_repository.dart';

const watchBackgroundSyncFeature = 'watch_background_sync';

/// TEMP for device testing (pairs with Android `USE_FAST_TEST_SCHEDULE`).
/// Set false before shipping — restores the 20-minute production gap.
const bool useFastBackgroundWatchGaps = true;

const backgroundWatchAttemptGap = useFastBackgroundWatchGaps
    ? Duration(minutes: 1)
    : Duration(minutes: 20);
const backgroundWatchNightGap = Duration(hours: 6);

enum BackgroundWatchTrigger { periodic, presence }

enum BackgroundWatchSkip {
  aborted,
  appResumed,
  notPaired,
  gateARequired,
  syncBusy,
  minimumGap,
  nightGap,
  wideWindow,
  socketOpen,
  sessionNotReady,
  noSocketToClose,
}

enum CompanionAssociationOutcome {
  accepted,
  declined,
  alreadyAsked,
  unavailable,
}

class BackgroundWatchPassResult {
  const BackgroundWatchPassResult({
    required this.watchSynced,
    this.skip,
    this.hardFailure = false,
    this.connectFailed = false,
  });

  final bool watchSynced;
  final BackgroundWatchSkip? skip;
  final bool hardFailure;

  /// Reconnect / session-never-ready — drives residual tray copy (not pipe errors).
  final bool connectFailed;
}

class WatchSyncCapture {
  const WatchSyncCapture({
    required this.exception,
    required this.stackTrace,
    required this.feature,
    required this.trigger,
    required this.stage,
  });

  final Object exception;
  final StackTrace stackTrace;
  final String feature;
  final String trigger;
  final String stage;
}

/// Reconnect failure whose string does not carry watch text.
class WatchReconnectFailure implements Exception {
  const WatchReconnectFailure();

  @override
  String toString() => 'WatchReconnectFailure';
}

/// Pipe failure whose string is the failure type, not [Failure.message].
class WatchPipeFailure implements Exception {
  WatchPipeFailure(this.failureType);

  final String failureType;

  @override
  String toString() => 'WatchPipeFailure($failureType)';
}

abstract class WatchPassTransaction {
  Future<void> finish(String status);
}

typedef MarkSocketOpened = void Function();

/// One background watch pass: decide, connect, pull incremental pipes, disconnect.
class BackgroundWatchSync {
  BackgroundWatchSync({
    required this.prefs,
    required this.now,
    required this.isAppResumed,
    required this.gateAPassed,
    required this.hasRememberedPairing,
    required this.linkState,
    required this.socketAlreadyOpen,
    required this.syncBusy,
    required this.isAborted,
    required this.connect,
    required this.syncWorkouts,
    required this.syncVitals,
    required this.disconnect,
    required this.captureException,
    required this.addBreadcrumb,
    required this.startTransaction,
    this.pipeTimeout = const Duration(minutes: 4),
  });

  final SharedPreferences prefs;
  final DateTime Function() now;
  final bool Function() isAppResumed;
  final bool Function() gateAPassed;
  final bool Function() hasRememberedPairing;
  final LinkState Function() linkState;
  final bool Function() socketAlreadyOpen;
  final bool Function() syncBusy;
  final bool Function() isAborted;
  final Future<void> Function(MarkSocketOpened markSocketOpened) connect;
  final Future<Either<Failure, List<WorkoutSummary>>> Function() syncWorkouts;
  final Future<Either<Failure, VitalsSnapshot>> Function() syncVitals;
  final Future<void> Function() disconnect;
  final Future<void> Function(WatchSyncCapture capture) captureException;
  final Future<void> Function(String outcome) addBreadcrumb;
  final WatchPassTransaction Function(String trigger) startTransaction;
  final Duration pipeTimeout;

  Future<BackgroundWatchPassResult> run(BackgroundWatchTrigger trigger) async {
    final early = _skipReason();
    if (early != null) {
      // ignore: avoid_print — adb: flutter / FOS_BG
      print('[FOS_BG] watch pass skip=${early.name}');
      await addBreadcrumb(early.name);
      return BackgroundWatchPassResult(watchSynced: false, skip: early);
    }
    // ignore: avoid_print
    print('[FOS_BG] watch pass begin trigger=${trigger.name}');

    final pullWorkouts = _workoutIncremental;
    final pullVitals = _activityIncremental;
    final txn = startTransaction(trigger.name);
    var opened = false;
    var status = 'ok';
    var passResult = const BackgroundWatchPassResult(watchSynced: false);

    try {
      await prefs.setInt(
        GateAPrefs.lastBackgroundWatchAttemptMs,
        now().millisecondsSinceEpoch,
      );
      try {
        await connect(() {
          opened = true;
        });
      } catch (error, stackTrace) {
        status = 'error';
        await _capture(
          error: error,
          stackTrace: stackTrace,
          trigger: trigger.name,
          stage: 'reconnect',
        );
        if (!opened) {
          await addBreadcrumb(BackgroundWatchSkip.noSocketToClose.name);
        }
        passResult = const BackgroundWatchPassResult(
          watchSynced: false,
          hardFailure: true,
          connectFailed: true,
        );
      }

      if (!passResult.hardFailure) {
        if (isAborted()) {
          status = 'abandoned';
          await addBreadcrumb(BackgroundWatchSkip.aborted.name);
          passResult = const BackgroundWatchPassResult(
            watchSynced: false,
            skip: BackgroundWatchSkip.aborted,
          );
        } else if (!_sessionReadyForPull()) {
          status = 'notReady';
          // ignore: avoid_print
          print(
            '[FOS_BG] FAIL stage=session_ready linkState=${linkState()}',
          );
          await addBreadcrumb(BackgroundWatchSkip.sessionNotReady.name);
          passResult = const BackgroundWatchPassResult(
            watchSynced: false,
            skip: BackgroundWatchSkip.sessionNotReady,
            connectFailed: true,
          );
        } else {
          // ignore: avoid_print
          print(
            '[FOS_BG] session ready — pulling pipes linkState=${linkState()}',
          );
          final pulled = await _pullPipes(
            trigger: trigger,
            pullWorkouts: pullWorkouts,
            pullVitals: pullVitals,
            setStatus: (next) {
              status = next;
            },
          );
          status = pulled.status;
          passResult = pulled.result;
        }
      }
    } finally {
      if (opened) {
        try {
          await disconnect();
        } catch (error, stackTrace) {
          status = 'error';
          await _capture(
            error: error,
            stackTrace: stackTrace,
            trigger: trigger.name,
            stage: 'disconnect',
          );
          passResult = BackgroundWatchPassResult(
            watchSynced: passResult.watchSynced,
            hardFailure: true,
            skip: passResult.skip,
          );
        }
      }
      try {
        await txn.finish(status);
      } catch (_) {}
    }

    if (passResult.watchSynced && !passResult.hardFailure) {
      await addBreadcrumb('ok');
    }
    return passResult;
  }

  BackgroundWatchSkip? _skipReason() {
    if (isAborted()) return BackgroundWatchSkip.aborted;
    if (isAppResumed()) return BackgroundWatchSkip.appResumed;
    if (!hasRememberedPairing()) return BackgroundWatchSkip.notPaired;
    if (!gateAPassed()) return BackgroundWatchSkip.gateARequired;
    if (syncBusy()) return BackgroundWatchSkip.syncBusy;
    if (_attemptTooSoon()) return BackgroundWatchSkip.minimumGap;
    if (_nightBlocked()) return BackgroundWatchSkip.nightGap;
    if (!_workoutIncremental && !_activityIncremental) {
      return BackgroundWatchSkip.wideWindow;
    }
    if (socketAlreadyOpen() || isAutoSyncSessionReady(linkState())) {
      return BackgroundWatchSkip.socketOpen;
    }
    return null;
  }

  /// After auth Ready, [HuaweiLink] is [LinkState.gateAIncomplete] until the
  /// pairing repo auto-marks Gate A. FG one-shot must wait for
  /// [LinkState.connected]; BG already required [gateAPassed] and must pull
  /// on the encrypted session (same as [HuaweiLink.sessionReady]).
  bool _sessionReadyForPull() {
    final state = linkState();
    if (isAutoSyncSessionReady(state)) return true;
    return gateAPassed() && state == LinkState.gateAIncomplete;
  }

  bool get _workoutIncremental {
    final cursor = prefs.getInt(GateAPrefs.lastSyncCursor);
    return cursor != null && cursor > 0;
  }

  bool get _activityIncremental {
    final cursor = prefs.getInt(GateAPrefs.lastActivitySyncCursor);
    if (cursor == null || cursor <= 0) return false;
    final stored = prefs.getInt(GateAPrefs.activitySyncImplVersion) ?? 0;
    return stored >= VitalsRepositoryImpl.currentActivitySyncImplVersion;
  }

  bool _attemptTooSoon() {
    final last = prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs);
    if (last == null) return false;
    final age = now().difference(DateTime.fromMillisecondsSinceEpoch(last));
    return age < backgroundWatchAttemptGap;
  }

  bool _nightBlocked() {
    if (now().hour >= 6) return false;
    final last = prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs);
    if (last == null) return false;
    final age = now().difference(DateTime.fromMillisecondsSinceEpoch(last));
    return age < backgroundWatchNightGap;
  }

  Future<_PipeOutcome> _pullPipes({
    required BackgroundWatchTrigger trigger,
    required bool pullWorkouts,
    required bool pullVitals,
    required void Function(String status) setStatus,
  }) async {
    var failed = false;
    var started = 0;

    Future<void> runWorkouts() async {
      if (!pullWorkouts || isAborted()) return;
      started++;
      try {
        final result = await syncWorkouts().timeout(pipeTimeout);
        if (result.isLeft) {
          failed = true;
          setStatus('error');
          await _captureLeft(
            failure: result.fold(
              (failure) => failure,
              (_) => const ServerFailure(),
            ),
            trigger: trigger.name,
            stage: 'workouts',
          );
        }
      } catch (error, stackTrace) {
        failed = true;
        setStatus('error');
        await _capture(
          error: error,
          stackTrace: stackTrace,
          trigger: trigger.name,
          stage: 'workouts',
        );
      }
    }

    Future<void> runVitals() async {
      if (!pullVitals || isAborted()) return;
      started++;
      try {
        final result = await syncVitals().timeout(pipeTimeout);
        if (result.isLeft) {
          failed = true;
          setStatus('error');
          await _captureLeft(
            failure: result.fold(
              (failure) => failure,
              (_) => const ServerFailure(),
            ),
            trigger: trigger.name,
            stage: 'vitals',
          );
        }
      } catch (error, stackTrace) {
        failed = true;
        setStatus('error');
        await _capture(
          error: error,
          stackTrace: stackTrace,
          trigger: trigger.name,
          stage: 'vitals',
        );
      }
    }

    await runWorkouts();
    await runVitals();

    if (isAborted()) {
      await addBreadcrumb(BackgroundWatchSkip.aborted.name);
      setStatus('abandoned');
      return _PipeOutcome(
        status: 'abandoned',
        result: BackgroundWatchPassResult(
          watchSynced: false,
          hardFailure: failed,
          skip: BackgroundWatchSkip.aborted,
        ),
      );
    }

    if (!failed && started > 0) {
      final stamp = now().millisecondsSinceEpoch;
      await prefs.setInt(GateAPrefs.lastBackgroundWatchSyncMs, stamp);
      await prefs.setInt(GateAPrefs.homeLastSyncAtMs, stamp);
      // Home treats this as the last successful pass (parity with syncNow).
      await prefs.setString(GateAPrefs.homeLastSyncStatus, 'ok');
      await addBreadcrumb('stamped');
      // ignore: avoid_print
      print('[FOS_BG] stamped watchSynced=true homeLastSyncAtMs=$stamp');
      return const _PipeOutcome(
        status: 'ok',
        result: BackgroundWatchPassResult(watchSynced: true),
      );
    }

    // ignore: avoid_print
    print(
      '[FOS_BG] pipes done watchSynced=false failed=$failed started=$started',
    );
    return _PipeOutcome(
      status: failed ? 'error' : 'ok',
      result: BackgroundWatchPassResult(
        watchSynced: false,
        hardFailure: failed,
      ),
    );
  }

  Future<void> _captureLeft({
    required Failure failure,
    required String trigger,
    required String stage,
  }) {
    return _capture(
      error: WatchPipeFailure(failure.runtimeType.toString()),
      stackTrace: StackTrace.current,
      trigger: trigger,
      stage: stage,
    );
  }

  Future<void> _capture({
    required Object error,
    required StackTrace stackTrace,
    required String trigger,
    required String stage,
  }) async {
    try {
      await captureException(
        WatchSyncCapture(
          exception: error,
          stackTrace: stackTrace,
          feature: watchBackgroundSyncFeature,
          trigger: trigger,
          stage: stage,
        ),
      );
    } catch (_) {}
  }
}

class _PipeOutcome {
  const _PipeOutcome({required this.status, required this.result});

  final String status;
  final BackgroundWatchPassResult result;
}

Future<CompanionAssociationOutcome> requestWatchCompanionAssociation({
  required bool alreadyRequested,
  required Future<String> Function() askNative,
}) async {
  if (alreadyRequested) return CompanionAssociationOutcome.alreadyAsked;
  try {
    final raw = await askNative();
    switch (raw) {
      case 'accepted':
      case 'already':
        return CompanionAssociationOutcome.accepted;
      case 'unavailable':
        return CompanionAssociationOutcome.unavailable;
      default:
        return CompanionAssociationOutcome.declined;
    }
  } catch (_) {
    return CompanionAssociationOutcome.declined;
  }
}

Future<void> clearCompanionAssociationRequest(SharedPreferences prefs) {
  return prefs.remove(GateAPrefs.companionAssociationRequested);
}
