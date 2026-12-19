import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:fitness_os/app/background_sync_main.dart';
import 'package:fitness_os/core/backend/sync_models.dart';
import 'package:fitness_os/core/error/failures.dart';
import 'package:fitness_os/core/huawei/background_watch_sync.dart';
import 'package:fitness_os/core/huawei/huawei_link.dart';
import 'package:fitness_os/core/utils/either.dart';
import 'package:fitness_os/features/device_pairing/domain/gate_a_prefs.dart';
import 'package:fitness_os/features/vitals/data/repositories/vitals_repository_impl.dart';
import 'package:fitness_os/features/vitals/domain/repositories/vitals_repository.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late SharedPreferences prefs;

  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    prefs = await SharedPreferences.getInstance();
    await prefs.clear();
  });

  group('BackgroundWatchSync', () {
    test(
      'daytime incremental pass connects, pulls, disconnects, stamps',
      () async {
        final env = _Env(prefs);
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(env.order, ['connect', 'workouts', 'vitals', 'disconnect']);
        expect(result.watchSynced, isTrue);
        expect(result.hardFailure, isFalse);
        expect(result.skip, isNull);
        expect(env.captures, isEmpty);
        expect(env.transactions.single.status, 'ok');
        expect(env.transactions.single.trigger, 'periodic');
        expect(
          prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs),
          isNotNull,
        );
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNotNull);
        expect(prefs.getInt(GateAPrefs.homeLastSyncAtMs), isNotNull);
        expect(prefs.getString(GateAPrefs.homeLastSyncStatus), 'ok');
      },
    );

    test('empty Right counts as success and does not write cursors', () async {
      final env = _Env(prefs);
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.watchSynced, isTrue);
      expect(env.captures, isEmpty);
      expect(prefs.getInt(GateAPrefs.lastSyncCursor), _cursor);
      expect(prefs.getInt(GateAPrefs.lastActivitySyncCursor), _cursor);
      expect(
        prefs.getInt(GateAPrefs.activitySyncImplVersion),
        VitalsRepositoryImpl.currentActivitySyncImplVersion,
      );
      expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNotNull);
      expect(prefs.getInt(GateAPrefs.homeLastSyncAtMs), isNotNull);
      expect(prefs.getString(GateAPrefs.homeLastSyncStatus), 'ok');
    });

    test('02:00 with a success two hours ago does not connect', () async {
      final env = _Env(prefs, now: _night);
      await env.seedIncremental();
      await prefs.setInt(
        GateAPrefs.lastBackgroundWatchSyncMs,
        _night.subtract(const Duration(hours: 2)).millisecondsSinceEpoch,
      );

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.nightGap);
      expect(env.connectCalls, 0);
      expect(env.disconnectCalls, 0);
      expect(env.captures, isEmpty);
      expect(env.transactions, isEmpty);
      expect(env.breadcrumbs, contains(BackgroundWatchSkip.nightGap.name));
      expect(prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs), isNull);
    });

    test('02:00 with a success seven hours ago connects', () async {
      final env = _Env(prefs, now: _night);
      await env.seedIncremental();
      await prefs.setInt(
        GateAPrefs.lastBackgroundWatchSyncMs,
        _night.subtract(const Duration(hours: 7)).millisecondsSinceEpoch,
      );

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.watchSynced, isTrue);
      expect(env.connectCalls, 1);
    });

    test('02:00 with no prior background success connects', () async {
      final env = _Env(prefs, now: _night);
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.watchSynced, isTrue);
      expect(env.connectCalls, 1);
      expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNotNull);
    });

    test(
      'missing workout cursor skips workouts and still syncs vitals',
      () async {
        final env = _Env(prefs);
        await env.seedIncremental();
        await prefs.remove(GateAPrefs.lastSyncCursor);

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(env.order, ['connect', 'vitals', 'disconnect']);
        expect(env.workoutCalls, 0);
        expect(env.vitalCalls, 1);
        expect(result.watchSynced, isTrue);
        expect(prefs.getInt(GateAPrefs.homeLastSyncAtMs), isNotNull);
        expect(env.captures, isEmpty);
      },
    );

    test('both cursors missing does not connect or capture', () async {
      final env = _Env(prefs);

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.wideWindow);
      expect(env.connectCalls, 0);
      expect(env.workoutCalls, 0);
      expect(env.vitalCalls, 0);
      expect(env.disconnectCalls, 0);
      expect(env.captures, isEmpty);
      expect(env.breadcrumbs, contains(BackgroundWatchSkip.wideWindow.name));
      expect(prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs), isNull);
    });

    test('stale activity impl version skips vitals', () async {
      final env = _Env(prefs);
      await env.seedIncremental();
      await prefs.setInt(
        GateAPrefs.activitySyncImplVersion,
        VitalsRepositoryImpl.currentActivitySyncImplVersion - 1,
      );

      await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(env.workoutCalls, 1);
      expect(env.vitalCalls, 0);
      expect(env.order, ['connect', 'workouts', 'disconnect']);
    });

    test('attempt inside the gap does not connect', () async {
      final env = _Env(prefs);
      await env.seedIncremental();
      final insideGap = backgroundWatchAttemptGap ~/ 2;
      await prefs.setInt(
        GateAPrefs.lastBackgroundWatchAttemptMs,
        env.now.subtract(insideGap).millisecondsSinceEpoch,
      );

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.minimumGap);
      expect(env.connectCalls, 0);
      expect(env.captures, isEmpty);
      expect(env.breadcrumbs, contains(BackgroundWatchSkip.minimumGap.name));
    });

    test('app resumed does not connect or disconnect', () async {
      final env = _Env(prefs)..appResumed = true;
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.appResumed);
      expect(env.connectCalls, 0);
      expect(env.disconnectCalls, 0);
      expect(env.workoutCalls, 0);
      expect(env.captures, isEmpty);
    });

    test('socket already open does not connect, sync, or disconnect', () async {
      final env = _Env(prefs)..socketOpen = true;
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.socketOpen);
      expect(env.connectCalls, 0);
      expect(env.workoutCalls, 0);
      expect(env.vitalCalls, 0);
      expect(env.disconnectCalls, 0);
      expect(env.captures, isEmpty);
    });

    test(
      'reconnect throw captures stage reconnect and does not disconnect',
      () async {
        final env = _Env(prefs)
          ..markOnConnect = false
          ..connectThrow = StateError('rfcomm down');
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(result.hardFailure, isTrue);
        expect(result.watchSynced, isFalse);
        expect(env.disconnectCalls, 0);
        expect(env.workoutCalls, 0);
        expect(env.captures, hasLength(1));
        expect(env.captures.single.feature, 'watch_background_sync');
        expect(env.captures.single.trigger, 'periodic');
        expect(env.captures.single.stage, 'reconnect');
        expect(env.captures.single.stackTrace.toString(), isNotEmpty);
        expect(
          env.captures.single.exception.toString(),
          isNot(contains('AA:BB')),
        );
        expect(env.transactions.single.status, 'error');
        expect(env.breadcrumbs, contains('noSocketToClose'));
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNull);
        expect(
          prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs),
          isNotNull,
        );
      },
    );

    test(
      'workouts Left still runs vitals, captures once, and disconnects',
      () async {
        final env = _Env(prefs);
        env.workouts = () async {
          env.order.add('workouts');
          env.workoutCalls++;
          return const Left(ServerFailure('pipe left AA:BB:CC:DD:EE:FF'));
        };
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(env.vitalCalls, 1);
        expect(env.disconnectCalls, 1);
        expect(result.watchSynced, isFalse);
        expect(result.hardFailure, isTrue);
        expect(env.captures, hasLength(1));
        expect(env.captures.single.stage, 'workouts');
        expect(env.captures.single.feature, 'watch_background_sync');
        expect(
          env.captures.single.exception.toString(),
          isNot(contains('AA:BB')),
        );
        expect(
          env.captures.single.exception.toString(),
          isNot(contains('pipe left')),
        );
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNull);
        expect(prefs.getInt(GateAPrefs.homeLastSyncAtMs), isNull);
        expect(
          prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs),
          isNotNull,
        );
        expect(env.transactions.single.status, 'error');
      },
    );

    test(
      'vitals timeout captures stage vitals with a stack and disconnects',
      () async {
        final env = _Env(prefs)..pipeTimeout = const Duration(milliseconds: 20);
        env.vitals = () async {
          env.order.add('vitals');
          env.vitalCalls++;
          await Completer<void>().future;
          return _rightVitals();
        };
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(result.hardFailure, isTrue);
        expect(env.disconnectCalls, 1);
        expect(env.captures, hasLength(1));
        expect(env.captures.single.stage, 'vitals');
        expect(env.captures.single.exception, isA<TimeoutException>());
        expect(env.captures.single.stackTrace.toString(), isNotEmpty);
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNull);
      },
    );

    test(
      'disconnect throw after a successful pull keeps the success stamp',
      () async {
        final env = _Env(prefs);
        env.disconnect = () async {
          env.order.add('disconnect');
          env.disconnectCalls++;
          throw StateError('close failed');
        };
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(result.watchSynced, isTrue);
        expect(result.hardFailure, isTrue);
        expect(env.captures, hasLength(1));
        expect(env.captures.single.stage, 'disconnect');
        expect(env.captures.single.stackTrace.toString(), isNotEmpty);
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNotNull);
        expect(prefs.getInt(GateAPrefs.homeLastSyncAtMs), isNotNull);
        expect(env.transactions.single.status, 'error');
      },
    );

    test('not paired writes a breadcrumb and does not capture', () async {
      final env = _Env(prefs)..paired = false;
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.notPaired);
      expect(env.connectCalls, 0);
      expect(env.captures, isEmpty);
      expect(env.breadcrumbs, contains(BackgroundWatchSkip.notPaired.name));
    });

    test('sync busy and missing Gate A stay breadcrumbs', () async {
      final busy = _Env(prefs)..syncBusy = true;
      await busy.seedIncremental();
      final busyResult = await busy.sync.run(BackgroundWatchTrigger.periodic);
      expect(busyResult.skip, BackgroundWatchSkip.syncBusy);
      expect(busy.captures, isEmpty);
      expect(busy.connectCalls, 0);

      final gate = _Env(prefs)..gateAPassed = false;
      await gate.seedIncremental();
      final gateResult = await gate.sync.run(BackgroundWatchTrigger.periodic);
      expect(gateResult.skip, BackgroundWatchSkip.gateARequired);
      expect(gate.captures, isEmpty);
    });

    test(
      'session not ready after connect disconnects without an issue',
      () async {
        final env = _Env(prefs)..connectSetsReady = false;
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(result.skip, BackgroundWatchSkip.sessionNotReady);
        expect(env.connectCalls, 1);
        expect(env.workoutCalls, 0);
        expect(env.disconnectCalls, 1);
        expect(env.captures, isEmpty);
        expect(
          env.breadcrumbs,
          contains(BackgroundWatchSkip.sessionNotReady.name),
        );
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNull);
      },
    );

    test(
      'gateAIncomplete after Ready still pulls when Gate A prefs passed',
      () async {
        // Mirrors production: reconnect sets gateAIncomplete before the
        // pairing repo auto-marks connected — BG must not skip the pipes.
        final env = _Env(prefs);
        await env.seedIncremental();
        env.connectBody = (mark) async {
          env.order.add('connect');
          env.connectCalls++;
          mark();
          env.linkState = LinkState.gateAIncomplete;
        };

        final result = await env.sync.run(BackgroundWatchTrigger.periodic);

        expect(result.watchSynced, isTrue);
        expect(result.skip, isNull);
        expect(env.order, ['connect', 'workouts', 'vitals', 'disconnect']);
        expect(prefs.getInt(GateAPrefs.lastBackgroundWatchSyncMs), isNotNull);
      },
    );

    test('aborted before connect does not open a socket', () async {
      final env = _Env(prefs)..aborted = true;
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.periodic);

      expect(result.skip, BackgroundWatchSkip.aborted);
      expect(env.connectCalls, 0);
      expect(env.disconnectCalls, 0);
      expect(env.captures, isEmpty);
    });

    test('presence trigger with the gap elapsed runs the same pass', () async {
      final env = _Env(prefs);
      await env.seedIncremental();

      final result = await env.sync.run(BackgroundWatchTrigger.presence);

      expect(result.watchSynced, isTrue);
      expect(env.order, ['connect', 'workouts', 'vitals', 'disconnect']);
      expect(env.captures, isEmpty);
      expect(env.transactions.single.trigger, 'presence');
    });

    test('presence inside the gap after an attempt does not connect', () async {
      final env = _Env(prefs);
      await env.seedIncremental();
      final stamp = env.now
          .subtract(backgroundWatchAttemptGap ~/ 2)
          .millisecondsSinceEpoch;
      await prefs.setInt(GateAPrefs.lastBackgroundWatchAttemptMs, stamp);
      await prefs.setInt(GateAPrefs.lastBackgroundWatchSyncMs, stamp);

      final result = await env.sync.run(BackgroundWatchTrigger.presence);

      expect(result.skip, BackgroundWatchSkip.minimumGap);
      expect(env.connectCalls, 0);
      expect(env.captures, isEmpty);
    });

    test(
      'appear while a socket is open skips and does not disconnect',
      () async {
        final env = _Env(prefs)..socketOpen = true;
        await env.seedIncremental();

        final result = await env.sync.run(BackgroundWatchTrigger.presence);

        expect(result.skip, BackgroundWatchSkip.socketOpen);
        expect(env.disconnectCalls, 0);
        expect(env.connectCalls, 0);
      },
    );

    test(
      'connect start writes the attempt stamp before the pass finishes',
      () async {
        final hang = Completer<void>();
        final first = _Env(prefs);
        await first.seedIncremental();
        first.connectBody = (mark) async {
          first.order.add('connect');
          first.connectCalls++;
          mark();
          first.linkState = LinkState.connected;
          await hang.future;
        };

        final pending = first.sync.run(BackgroundWatchTrigger.periodic);
        await _until(
          () => prefs.getInt(GateAPrefs.lastBackgroundWatchAttemptMs) != null,
        );

        final second = _Env(prefs, now: first.now);
        await second.sync.run(BackgroundWatchTrigger.periodic);

        expect(second.connectCalls, 0);
        expect(
          second.breadcrumbs,
          contains(BackgroundWatchSkip.minimumGap.name),
        );
        hang.complete();
        await pending;
      },
    );
  });

  group('companion association', () {
    test(
      'a declined dialog does not throw and leaves the hourly pass eligible',
      () async {
        final outcome = await requestWatchCompanionAssociation(
          alreadyRequested: false,
          askNative: () async => 'declined',
        );

        expect(outcome, CompanionAssociationOutcome.declined);

        final env = _Env(prefs);
        await env.seedIncremental();
        final result = await env.sync.run(BackgroundWatchTrigger.periodic);
        expect(result.watchSynced, isTrue);
        expect(env.connectCalls, 1);
      },
    );

    test(
      'Forget clears the request and a later appear does not reconnect',
      () async {
        await prefs.setBool(GateAPrefs.companionAssociationRequested, true);
        await clearCompanionAssociationRequest(prefs);
        expect(prefs.getBool(GateAPrefs.companionAssociationRequested), isNull);

        final env = _Env(prefs)..paired = false;
        await env.seedIncremental();
        final result = await env.sync.run(BackgroundWatchTrigger.presence);
        expect(result.skip, BackgroundWatchSkip.notPaired);
        expect(env.connectCalls, 0);
      },
    );
  });

  group('runBackgroundSync', () {
    test(
      'backend disabled still runs the watch pass and skips the push',
      () async {
        var pushes = 0;
        var watches = 0;
        final result = await runBackgroundSync(
          backendEnabled: false,
          aborted: () => false,
          runWatchPass: () async {
            watches++;
            return const BackgroundWatchPassResult(watchSynced: true);
          },
          push: () async {
            pushes++;
            return const PushOutcome(
              trigger: SyncTrigger.background,
              ok: false,
            );
          },
          reconcile: () async {},
        );

        expect(watches, 1);
        expect(pushes, 0);
        expect(backgroundSyncDonePayload(result), {
          'ok': true,
          'watchSynced': true,
          'pushed': 0,
          'skip': null,
          'hardFailure': false,
          'connectFailed': false,
          'aborted': false,
        });
      },
    );

    test(
      'a failed backend push does not fail the entry or rerun the watch',
      () async {
        var watches = 0;
        final result = await runBackgroundSync(
          backendEnabled: true,
          aborted: () => false,
          runWatchPass: () async {
            watches++;
            return const BackgroundWatchPassResult(watchSynced: true);
          },
          push: () async =>
              const PushOutcome(trigger: SyncTrigger.background, ok: false),
          reconcile: () async {},
        );

        expect(watches, 1);
        expect(result.ok, isTrue);
        expect(result.pushed, 0);
        expect(result.watchSynced, isTrue);
      },
    );

    test(
      'a thrown backend push still finishes ok after one watch pass',
      () async {
        var watches = 0;
        final result = await runBackgroundSync(
          backendEnabled: true,
          aborted: () => false,
          runWatchPass: () async {
            watches++;
            return const BackgroundWatchPassResult(watchSynced: false);
          },
          push: () async => throw StateError('offline'),
          reconcile: () async {},
        );

        expect(watches, 1);
        expect(result.ok, isTrue);
        expect(result.watchSynced, isFalse);
        expect(backgroundSyncDonePayload(result)['ok'], isTrue);
      },
    );

    test('onWatchFinished fires before backend push', () async {
      final order = <String>[];
      await runBackgroundSync(
        backendEnabled: true,
        aborted: () => false,
        runWatchPass: () async {
          order.add('watch');
          return const BackgroundWatchPassResult(watchSynced: true);
        },
        push: () async {
          order.add('push');
          return const PushOutcome(trigger: SyncTrigger.background, ok: true);
        },
        reconcile: () async {
          order.add('reconcile');
        },
        onWatchFinished: (watchOnly) async {
          order.add('watchFinished');
          expect(watchOnly.watchSynced, isTrue);
          expect(watchOnly.pushed, 0);
        },
      );
      expect(order, ['watch', 'watchFinished', 'push', 'push', 'reconcile']);
    });

    test('connect failure skips backend push', () async {
      var pushes = 0;
      final result = await runBackgroundSync(
        backendEnabled: true,
        aborted: () => false,
        runWatchPass: () async => const BackgroundWatchPassResult(
          watchSynced: false,
          hardFailure: true,
          connectFailed: true,
        ),
        push: () async {
          pushes++;
          return const PushOutcome(trigger: SyncTrigger.background, ok: true);
        },
        reconcile: () async {},
      );
      expect(pushes, 0);
      expect(result.hardFailure, isTrue);
      expect(result.connectFailed, isTrue);
      expect(result.pushed, 0);
    });
  });
}

const _cursor = 1700000000;

final _night = DateTime(2026, 6, 15, 2);

Either<Failure, VitalsSnapshot> _rightVitals() {
  return const Right(VitalsSnapshot(sleepSessions: [], dailyHr: []));
}

Either<Failure, List<WorkoutSummary>> _rightWorkouts() {
  return const Right([]);
}

Future<void> _until(bool Function() ready) async {
  for (var i = 0; i < 50; i++) {
    if (ready()) return;
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  fail('condition was not met');
}

class _Txn implements WatchPassTransaction {
  _Txn(this.trigger);

  final String trigger;
  String? status;

  @override
  Future<void> finish(String status) async {
    this.status = status;
  }
}

class _Env {
  _Env(this.prefs, {DateTime? now}) : now = now ?? DateTime(2026, 6, 15, 15);

  final SharedPreferences prefs;
  DateTime now;
  bool appResumed = false;
  bool gateAPassed = true;
  bool paired = true;
  bool socketOpen = false;
  bool syncBusy = false;
  bool aborted = false;
  LinkState linkState = LinkState.disconnected;
  bool markOnConnect = true;
  bool connectSetsReady = true;
  Object? connectThrow;
  Duration pipeTimeout = const Duration(minutes: 4);

  final order = <String>[];
  final captures = <WatchSyncCapture>[];
  final breadcrumbs = <String>[];
  final transactions = <_Txn>[];
  int connectCalls = 0;
  int workoutCalls = 0;
  int vitalCalls = 0;
  int disconnectCalls = 0;

  Future<void> Function(void Function() mark)? connectBody;
  Future<Either<Failure, List<WorkoutSummary>>> Function()? workouts;
  Future<Either<Failure, VitalsSnapshot>> Function()? vitals;
  Future<void> Function()? disconnect;

  Future<void> seedIncremental() async {
    await prefs.setInt(GateAPrefs.lastSyncCursor, _cursor);
    await prefs.setInt(GateAPrefs.lastActivitySyncCursor, _cursor);
    await prefs.setInt(
      GateAPrefs.activitySyncImplVersion,
      VitalsRepositoryImpl.currentActivitySyncImplVersion,
    );
  }

  BackgroundWatchSync get sync => BackgroundWatchSync(
    prefs: prefs,
    now: () => now,
    isAppResumed: () => appResumed,
    gateAPassed: () => gateAPassed,
    hasRememberedPairing: () => paired,
    linkState: () => linkState,
    socketAlreadyOpen: () => socketOpen,
    syncBusy: () => syncBusy,
    isAborted: () => aborted,
    pipeTimeout: pipeTimeout,
    connect: (mark) async {
      if (connectBody != null) {
        await connectBody!(mark);
        return;
      }
      order.add('connect');
      connectCalls++;
      if (markOnConnect) mark();
      if (connectThrow != null) throw connectThrow!;
      if (connectSetsReady) linkState = LinkState.connected;
    },
    syncWorkouts: () async {
      if (workouts != null) return workouts!();
      order.add('workouts');
      workoutCalls++;
      return _rightWorkouts();
    },
    syncVitals: () async {
      if (vitals != null) return vitals!();
      order.add('vitals');
      vitalCalls++;
      return _rightVitals();
    },
    disconnect: () async {
      if (disconnect != null) {
        await disconnect!();
        return;
      }
      order.add('disconnect');
      disconnectCalls++;
    },
    captureException: (capture) async {
      captures.add(capture);
    },
    addBreadcrumb: (outcome) async {
      breadcrumbs.add(outcome);
    },
    startTransaction: (trigger) {
      final txn = _Txn(trigger);
      transactions.add(txn);
      return txn;
    },
  );
}
