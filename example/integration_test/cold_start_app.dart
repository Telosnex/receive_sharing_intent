// The app that tool/android_cold_start_test.dart starts with share intents.
//
// `flutter test` starts its own app without a share, so it cannot test a share
// that starts the app. This app reads shares the way a real app does, then
// prints one line that the driver reads from logcat.
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:receive_sharing_intent/receive_sharing_intent.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const SizedBox());

  final received = <String>[];
  void add(List<SharedMediaFile> media) =>
      received.addAll(media.map((file) => file.path));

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
  // ignore: avoid_print
  print('RSI_COLD ${jsonEncode({'received': received, 'error': error})}');
}
