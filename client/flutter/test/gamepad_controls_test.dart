import 'package:ai_world_flutter/src/shell/gamepad_controls.dart';
import 'package:ai_world_flutter/src/shell/input_owner.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  testWidgets('sticks, buttons and D-pad share the world input owner', (
    tester,
  ) async {
    final inputs = <Map<String, Object?>>[];
    final actions = <String>[];
    final owner = InputOwnerController(inputs.add);
    final gamepad = GamepadControls(
      input: owner,
      playing: () => true,
      canGoBack: () => true,
      onTv: () {},
      interact: () => actions.add('interact'),
      attack: () => actions.add('attack'),
      openBook: (page) {
        actions.add(page);
        owner.focus(InputOwner.book, busy: 'reading');
      },
      back: () => owner.focus(InputOwner.world),
    )..attach();
    addTearDown(gamepad.dispose);
    await tester.pumpWidget(const MaterialApp(home: Scaffold()));

    await gamepad.platformEvent(const MethodCall('axes', [.4, .7, -.5, 0, 0]));
    expect(inputs.last['move'], [.4, .7]);
    expect(inputs.last['look'], [-.5, 0]);
    await tester.sendKeyDownEvent(LogicalKeyboardKey.gameButtonRight1);
    expect(inputs.last['held'], {'run': true, 'guard': false});
    await tester.sendKeyDownEvent(LogicalKeyboardKey.arrowLeft);
    expect(inputs.last['move'], [-1, .7]);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.arrowLeft);
    expect(inputs.last['move'], [.4, .7]);

    await tester.sendKeyEvent(LogicalKeyboardKey.gameButtonA);
    await tester.sendKeyEvent(LogicalKeyboardKey.gameButtonX);
    await tester.sendKeyEvent(LogicalKeyboardKey.gameButtonStart);
    expect(actions, ['interact', 'attack', 'options']);
    expect(inputs.last['move'], [0, 0]);
    expect(inputs.last['look'], [0, 0]);
    expect(inputs.last['held'], {'run': false, 'guard': false});
    await gamepad.platformEvent(const MethodCall('axes', [1, 1, 1, 0, 0]));
    await tester.sendKeyUpEvent(LogicalKeyboardKey.gameButtonRight1);
    await tester.sendKeyEvent(LogicalKeyboardKey.gameButtonB);
    expect(inputs.last['move'], [0, 0]);
    await gamepad.platformEvent(const MethodCall('axes', [1, 0, 0, 0, 0]));
    expect(inputs.last['move'], [1, 0]);
    await gamepad.platformEvent(const MethodCall('reset'));
    expect(inputs.last['move'], [0, 0]);
  });

  testWidgets('gamepad hat and A operate the menu without moving the player', (
    tester,
  ) async {
    final owner = InputOwnerController(
      (_) => fail('A menu must not send world input'),
    );
    final gamepad = GamepadControls(
      input: owner,
      playing: () => false,
      canGoBack: () => false,
      onTv: () {},
      interact: () => fail('Expected menu activation'),
      attack: () {},
      openBook: (_) {},
      back: () {},
    )..attach();
    addTearDown(gamepad.dispose);
    var selected = '';
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Column(
            children: [
              TextButton(
                autofocus: true,
                onPressed: () => selected = 'new',
                child: const Text('New game'),
              ),
              TextButton(
                onPressed: () => selected = 'join',
                child: const Text('Join a world'),
              ),
            ],
          ),
        ),
      ),
    );
    await tester.pump();
    await gamepad.platformEvent(const MethodCall('axes', [0, 0, 0, 0, 1]));
    await tester.pump();
    await tester.sendKeyEvent(LogicalKeyboardKey.gameButtonA);
    expect(selected, 'join');
  });
}
