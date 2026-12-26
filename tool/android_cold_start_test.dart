// Tests shares that start the example app, on an Android device or emulator:
//
//   cd example
//   flutter build apk --debug -t integration_test/cold_start_app.dart
//   dart ../tool/android_cold_start_test.dart SERIAL \
//     build/app/outputs/flutter-apk/app-debug.apk
//
// Runs every case, then exits 1 if one failed. Reinstalls the example app.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

const _kApp = 'com.kasem.receive_sharing_intent_example';
const _kMarker = 'RSI_COLD ';
const _kMissingFile = 'content://com.example.missing/1';

// Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
const _kFromRecentsFlags = '0x10100000';

late final String _serial;
var _failures = 0;

Future<void> main(List<String> args) async {
  if (args.length != 2) {
    stderr.writeln('Usage: android_cold_start_test.dart SERIAL APK');
    exit(64);
  }
  _serial = args[0];
  await _adb(['install', '-r', args[1]], timeout: const Duration(minutes: 3));

  await _forceStop();
  await _launch();
  await _expect('a normal start has no share', received: []);

  await _forceStop();
  await _shareText('first');
  await _expect('a share that starts the app arrives', received: ['first']);

  await _killInBackground();
  await _launch();
  await _expect('a handled share does not come back', received: []);

  await _killInBackground();
  await _shareText('second');
  await _expect('a new share replaces a handled one', received: ['second']);

  await _forceStop();
  await _shareText('old', flags: _kFromRecentsFlags);
  await _expect('Recents does not repeat a share', received: []);

  await _forceStop();
  await _start([
    ...['-a', 'android.intent.action.SEND', '-t', 'image/png'],
    ...['--eu', 'android.intent.extra.STREAM', _kMissingFile],
  ]);
  await _expect(
    'an unreadable file is an error',
    received: [],
    error: 'unreadable_media',
  );

  await _forceStop();
  await _start([], activity: 'SameNameShareActivity');
  await _expect(
    'files with one name stay separate',
    received: ['photo.png:one', 'photo.png:two', 'photo.png:three'],
  );

  await _forceStop();
  await _start(['--ez', 'staging', 'true'], activity: 'SameNameShareActivity');
  await _expect(
    'slow metadata runs off main; an unknown-size stream is capped; owned staging can be released',
    received: [
      'photo.png:slow',
      'oversized:photo',
      'photo.png:one',
      'photo.png:two',
      'released:true',
    ],
  );
  final before = await _adb([
    'shell',
    'run-as',
    _kApp,
    'find',
    'cache/receive-sharing-intent',
    '-name',
    'photo.png',
    '2>/dev/null',
    '||',
    'true',
  ]);
  await _forceStop();
  await _launch();
  await _expect('startup after interrupted cleanup has no share', received: []);
  final after = await _adb([
    'shell',
    'run-as',
    _kApp,
    'find',
    'cache/receive-sharing-intent',
    '-name',
    'photo.png',
    '2>/dev/null',
    '||',
    'true',
  ]);
  if (before.trim().split('\n').length == 2 && after.trim().isEmpty) {
    stdout.writeln('PASS startup sweeps only abandoned staging');
  } else {
    _failures++;
    stdout.writeln(
      'FAIL startup sweeps only abandoned staging: before $before; after $after',
    );
  }

  await _start(['--ez', 'staging', 'true'], activity: 'SameNameShareActivity');
  await _shareText('after-slow-batch');
  await _expect(
    'warm share preserves batch ordering while a provider is slow',
    received: [
      'photo.png:slow',
      'oversized:photo',
      'photo.png:one',
      'photo.png:two',
    ],
    marker: 'RSI_WARM ',
  );
  await _expect(
    'queued warm share arrives once after the slow batch',
    received: ['after-slow-batch'],
    marker: 'RSI_WARM ',
    reportIndex: 1,
  );

  await Future<void>.delayed(const Duration(seconds: 1));
  final pid = await _pid();
  final log = pid == null ? '' : await _adb(['logcat', '-d', '--pid=$pid']);
  final warmReports = const LineSplitter()
      .convert(log)
      .where((line) => line.contains('RSI_WARM '));
  if (warmReports.length != 2) {
    _failures++;
    stdout.writeln(
      'FAIL expected exactly two warm batches; got ${warmReports.length}',
    );
  }

  await _forceStop();
  if (_failures > 0) {
    stderr.writeln('$_failures failed.');
    exit(1);
  }
  stdout.writeln('All passed.');
}

Future<void> _launch() => _start([
  ...['-a', 'android.intent.action.MAIN'],
  ...['-c', 'android.intent.category.LAUNCHER'],
]);

Future<void> _shareText(String text, {String? flags}) => _start([
  ...['-a', 'android.intent.action.SEND', '-t', 'text/plain'],
  ...['--es', 'android.intent.extra.TEXT', text],
  if (flags != null) ...['-f', flags],
]);

/// Starts the activity. `am` can print an error and still exit with 0.
Future<void> _start(
  List<String> args, {
  String activity = 'MainActivity',
}) async {
  final out = await _adb([
    ...['shell', 'am', 'start', '-n', '$_kApp/.$activity'],
    ...args,
  ]);
  if (out.contains('Error')) throw StateError('am start failed: $out');
}

Future<void> _forceStop() => _adb(['shell', 'am', 'force-stop', _kApp]);

/// Ends the process the way Android does to free memory: the task and its
/// saved state stay.
Future<void> _killInBackground() async {
  await _adb(['shell', 'input', 'keyevent', 'HOME']);
  for (var i = 0; i < 30; i++) {
    await Future<void>.delayed(const Duration(seconds: 1));
    // Does nothing until the app is in the background.
    await _adb(['shell', 'am', 'kill', _kApp]);
    if (await _pid() == null) return;
  }
  throw StateError('Android did not end the background process.');
}

/// Compares the report of the running process with the expected share.
Future<void> _expect(
  String name, {
  required List<String> received,
  String? error,
  String marker = _kMarker,
  int reportIndex = 0,
}) async {
  final expected = jsonEncode({'received': received, 'error': error});
  final actual = await _report(marker, reportIndex);
  if (actual == expected) {
    stdout.writeln('PASS $name');
    return;
  }
  _failures++;
  stdout.writeln('FAIL $name\n  expected $expected\n  actual   $actual');
}

Future<String> _report(String marker, int reportIndex) async {
  final watch = Stopwatch()..start();
  while (watch.elapsed < const Duration(minutes: 2)) {
    final pid = await _pid();
    if (pid != null) {
      // Only this process: earlier cases stay in the log.
      final log = await _adb(['logcat', '-d', '--pid=$pid']);
      var index = 0;
      for (final line in const LineSplitter().convert(log)) {
        final at = line.indexOf(marker);
        if (at >= 0 && index++ == reportIndex) {
          return line.substring(at + marker.length).trim();
        }
      }
    }
    await Future<void>.delayed(const Duration(milliseconds: 500));
  }
  return 'no report from the app';
}

Future<String?> _pid() async {
  // pidof exits with 1 when there is no process.
  final out = await _adb(['shell', 'pidof', _kApp, '||', 'true']);
  return out.trim().isEmpty ? null : out.trim();
}

Future<String> _adb(
  List<String> args, {
  Duration timeout = const Duration(seconds: 30),
}) async {
  final process = await Process.start('adb', ['-s', _serial, ...args]);
  await process.stdin.close();
  const decoder = Utf8Decoder(allowMalformed: true);
  final out = process.stdout.transform(decoder).join();
  final err = process.stderr.transform(decoder).join();
  final code = await process.exitCode.timeout(
    timeout,
    onTimeout: () {
      process.kill(ProcessSignal.sigkill);
      throw TimeoutException('adb ${args.join(' ')}', timeout);
    },
  );
  final output = '${await out}${await err}';
  if (code != 0) throw StateError('adb ${args.join(' ')}: $code\n$output');
  return output;
}
