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
  void add(List<SharedMediaFile> files) => media.addAll(files);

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
  final received = [
    for (final file in media)
      file.type == SharedMediaType.image
          ? '${File(file.path).uri.pathSegments.last}:'
                '${File(file.path).readAsStringSync()}'
          : file.path,
  ];
  // ignore: avoid_print
  print('RSI_COLD ${jsonEncode({'received': received, 'error': error})}');
}
