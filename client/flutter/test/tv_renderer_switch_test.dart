import 'dart:io';

import 'package:ai_world_flutter/src/tv_renderer_switch.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

class _Side extends StatefulWidget {
  const _Side(this.name, this.log);
  final String name;
  final List<String> log;
  @override
  State<_Side> createState() => _SideState();
}

class _SideState extends State<_Side> {
  @override
  void initState() {
    super.initState();
    widget.log.add('${widget.name} up');
  }

  @override
  void dispose() {
    widget.log.add('${widget.name} down');
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Text(widget.name, textDirection: TextDirection.ltr);
}

void main() {
  late Directory root;
  setUp(() => root = Directory.systemTemp.createTempSync('tv-renderer-'));
  tearDown(() => root.deleteSync(recursive: true));

  Widget app(List<String> log) => MaterialApp(home: TvRendererSwitch(
    native: (_) => _Side('native', log), video: (_) => _Side('video', log),
    storageRoot: () async => root));

  Future<void> chord(WidgetTester tester) async {
    await simulateKeyDownEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await simulateKeyDownEvent(LogicalKeyboardKey.gameButtonThumbRight);
    await simulateKeyUpEvent(LogicalKeyboardKey.gameButtonThumbRight);
    await simulateKeyUpEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await tester.pump();
    await tester.pump();
  }

  testWidgets('both thumbsticks flip renderers, disposing the old one first', (tester) async {
    final log = <String>[];
    await tester.pumpWidget(app(log));
    await tester.pumpAndSettle();
    expect(find.text('video'), findsOneWidget);

    await chord(tester);
    expect(find.text('native'), findsOneWidget);
    expect(find.text('video'), findsNothing);
    // The gamepad channel and decoder surface belong to one side at a time.
    expect(log, ['video up', 'video down', 'native up']);
    expect(File('${root.path}/tv-renderer').readAsStringSync(), 'native');

    // One stick alone does nothing.
    await simulateKeyDownEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await simulateKeyUpEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await tester.pump();
    await tester.pump();
    expect(find.text('native'), findsOneWidget);
    await tester.pump(const Duration(seconds: 3));
    await tester.pump();
    expect(find.byKey(const ValueKey('tv-renderer-notice')), findsNothing);
  });

  testWidgets('both sticks clicked one after the other also flip, as a remote key script sends them', (tester) async {
    final log = <String>[];
    await tester.pumpWidget(app(log));
    await tester.pumpAndSettle();
    await simulateKeyDownEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await simulateKeyUpEvent(LogicalKeyboardKey.gameButtonThumbLeft);
    await simulateKeyDownEvent(LogicalKeyboardKey.gameButtonThumbRight);
    await simulateKeyUpEvent(LogicalKeyboardKey.gameButtonThumbRight);
    await tester.pump();
    await tester.pump();
    expect(find.text('native'), findsOneWidget);
    await tester.pump(const Duration(seconds: 3));
    await tester.pump();
  });

  testWidgets('the kept choice is shown first, without starting the other side', (tester) async {
    File('${root.path}/tv-renderer').writeAsStringSync('native');
    final log = <String>[];
    await tester.pumpWidget(app(log));
    await tester.pumpAndSettle();
    expect(find.text('native'), findsOneWidget);
    expect(log, ['native up']);
  });
}
