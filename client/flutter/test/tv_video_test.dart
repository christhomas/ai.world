import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:ai_world_flutter/src/tv_video.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  testWidgets('a video renderer flipped away mid-connect leaves the next one\'s decoder open', (tester) async {
    final calls = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(const MethodChannel('world.ai/video'), (call) async {
      calls.add(call.method);
      return call.method == 'frame' ? false : null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(const MethodChannel('world.ai/video'), null));

    // The first connection hangs until released, as a slow link would; the second streams.
    final release = Completer<void>();
    final streams = <WebSocket>[];
    var connections = 0;
    late HttpServer server;
    await tester.runAsync(() async {
      server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      server.listen((request) async {
        if (connections++ == 0) {
          await release.future;
          request.response.statusCode = HttpStatus.serviceUnavailable;
          await request.response.close();
          return;
        }
        final socket = await WebSocketTransformer.upgrade(request);
        streams.add(socket);
        socket.add(jsonEncode({'width': 64, 'height': 36, 'fps': 60, 'timestamps': true, 'frameWindow': 10}));
        socket.listen((_) {});
      });
    });
    final address = 'ws://127.0.0.1:${server.port}/video';

    // The widget's socket callbacks land in the test's fake zone, so each real wait is followed by a pump.
    Future<void> settle(bool Function() done, {int steps = 100}) async {
      for (var i = 0; i < steps && !done(); i++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
        await tester.pump();
      }
    }

    await tester.pumpWidget(MaterialApp(home: TvVideo(key: const ValueKey('first'), address: address, token: 't')));
    await settle(() => connections == 1);
    expect(connections, 1);
    // Flip away and back: the first renderer is disposed while its connection is still pending.
    await tester.pumpWidget(const MaterialApp(home: SizedBox()));
    await tester.pumpWidget(MaterialApp(home: TvVideo(key: const ValueKey('second'), address: address, token: 't')));
    await settle(() => calls.contains('open'));
    expect(calls, ['open']);

    // The widget reports the end of a connection just before it cleans up.
    final print = debugPrint;
    var stopped = false;
    debugPrint = (message, {wrapWidth}) => stopped |= message?.startsWith('TV video stopped') ?? false;
    try {
      release.complete();
      await settle(() => stopped);
    } finally {
      debugPrint = print;
    }
    expect(stopped, isTrue);
    await tester.pump();
    expect(calls, ['open'], reason: 'only the renderer that opened the decoder may close it');

    await tester.pumpWidget(const SizedBox());
    await settle(() => calls.contains('close'));
    expect(calls, ['open', 'close']);
    await tester.runAsync(() async {
      for (final socket in streams) {
        await socket.close();
      }
      await server.close(force: true);
    });
  });
}
