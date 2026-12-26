// The app that tool/android_cold_start_test.dart starts with share intents.
//
// `flutter test` starts its own app without a share, so it cannot test a share
// that starts the app. This app reads shares the way a real app does, then
// prints one line that the driver reads from logcat.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:receive_sharing_intent/receive_sharing_intent.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const SizedBox());

  final media = <SharedMediaFile>[];
  var initialReported = false;
  void add(List<SharedMediaFile> files) {
    if (!initialReported) {
      media.addAll(files);
      return;
    }
    // ignore: avoid_print
    print(
      'RSI_WARM ${jsonEncode({'received': files.map(_describe).toList(), 'error': null})}',
    );
  }

  ReceiveSharingIntent.instance.getMediaStream().listen(add);
  String? error;
  try {
    add(await ReceiveSharingIntent.instance.getInitialMedia());
  } on PlatformException catch (e) {
    error = e.code;
  }
  await ReceiveSharingIntent.instance.reset();
  // A share that arrives twice must show up twice.
  await Future<void>.delayed(const Duration(seconds: 1));
  // Read files only now, so that a file that replaced another one shows up.
  const channel = MethodChannel('receive_sharing_intent/messages');
  final received = media.map(_describe).toList();
  final stagingCase =
      received.any((entry) => entry.endsWith(':slow')) ||
      received.any((entry) => entry.startsWith('oversized:'));
  if (stagingCase) {
    final staged = media.where((file) => file.staged).toList();
    if (staged.length != 3) {
      received.add('staging ownership missing');
    } else {
      // Leave two for the next process to sweep. The release method must ignore
      // a source file, even when a caller submits its path.
      final source = File(
        '${Directory(staged.first.path).parent.parent.parent.parent.parent.path}/files/samename-one',
      );
      await channel.invokeMethod<void>('releaseStaging', [
        staged.first.path,
        source.path,
      ]);
      received.add(
        'released:${!File(staged.first.path).existsSync() && source.existsSync()}',
      );
    }
  }
  initialReported = true;
  // ignore: avoid_print
  print('RSI_COLD ${jsonEncode({'received': received, 'error': error})}');
}

String _describe(SharedMediaFile file) {
  if (file.oversized != null) return 'oversized:${file.oversized}';
  if (file.type != SharedMediaType.image) return file.path;
  final image = File(file.path);
  final content = image.lengthSync() <= 1024
      ? image.readAsStringSync()
      : 'not-bounded';
  return '${image.uri.pathSegments.last}:$content';
}
