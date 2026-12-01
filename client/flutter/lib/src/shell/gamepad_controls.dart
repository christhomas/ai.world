import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import 'input_owner.dart';

/// Routes the TV remote and Android gamepads through the same input owner as touch.
class GamepadControls {
  GamepadControls({
    required this.input,
    required this.playing,
    required this.canGoBack,
    required this.onTv,
    required this.interact,
    required this.attack,
    required this.openBook,
    required this.back,
  });

  final InputOwnerController input;
  final bool Function() playing, canGoBack;
  final VoidCallback onTv, interact, attack, back;
  final ValueChanged<String> openBook;
  static const channel = MethodChannel('ai.world/gamepad');
  static const _movement = [
    LogicalKeyboardKey.arrowLeft,
    LogicalKeyboardKey.arrowRight,
    LogicalKeyboardKey.arrowUp,
    LogicalKeyboardKey.arrowDown,
  ];
  static const _select = [
    LogicalKeyboardKey.gameButtonA,
    LogicalKeyboardKey.select,
    LogicalKeyboardKey.enter,
    LogicalKeyboardKey.numpadEnter,
  ];
  static final _tabs = {
    LogicalKeyboardKey.gameButtonY: 'pack',
    LogicalKeyboardKey.gameButtonSelect: 'map',
    LogicalKeyboardKey.gameButtonStart: 'options',
    LogicalKeyboardKey.contextMenu: 'options',
  };

  final Set<LogicalKeyboardKey> _held = {};
  List<double> _axes = const [0, 0, 0, 0, 0];
  TraversalDirection? _direction;
  bool _sent = false;
  bool _active = false;
  bool isTv = false;
  bool get _world => playing() && input.acceptsWorld;

  void attach() {
    _active = true;
    input.addListener(_inputChanged);
    FocusManager.instance.addEarlyKeyEventHandler(key);
    if (defaultTargetPlatform == TargetPlatform.android) {
      channel.setMethodCallHandler(platformEvent);
      unawaited(_detectTv());
    }
  }

  Future<void> _detectTv() async {
    try {
      isTv = await channel.invokeMethod<bool>('isTv') ?? false;
      if (_active && isTv) onTv();
    } on MissingPluginException {
      // A host without the Android channel has no TV-specific controls.
    }
  }

  Future<void> platformEvent(MethodCall call) async {
    if (call.method == 'reset') {
      reset();
      return;
    }
    if (call.method != 'axes') return;
    final values = call.arguments;
    if (values is! List ||
        values.length != 5 ||
        values.any(
          (value) => value is! num || !value.isFinite || value.abs() > 1,
        )) {
      return;
    }
    final axes = values.map((value) => (value as num).toDouble()).toList();
    if (_world) {
      _axes = axes;
      _hold();
    } else {
      final x = axes[3] != 0 ? axes[3] : axes[0];
      final y = axes[4] != 0 ? axes[4] : -axes[1];
      final direction = x.abs() >= y.abs() && x.abs() > .5
          ? (x < 0 ? TraversalDirection.left : TraversalDirection.right)
          : y.abs() > .5
          ? (y < 0 ? TraversalDirection.up : TraversalDirection.down)
          : null;
      if (direction != null && direction != _direction) {
        FocusManager.instance.primaryFocus?.focusInDirection(direction);
      }
      _direction = direction;
    }
  }

  KeyEventResult key(KeyEvent event) {
    final key = event.logicalKey;
    final down = event is KeyDownEvent && !event.synthesized;
    if (event is KeyUpEvent && _held.remove(key)) {
      _hold();
      return KeyEventResult.handled;
    }
    if ((canGoBack() && key == LogicalKeyboardKey.gameButtonB) ||
        (isTv && (key == LogicalKeyboardKey.goBack || key == LogicalKeyboardKey.escape))) {
      if (down) back();
      return KeyEventResult.handled;
    }
    if (!_world || event.synthesized) return KeyEventResult.ignored;
    if (_movement.contains(key) ||
        key == LogicalKeyboardKey.gameButtonLeft1 ||
        key == LogicalKeyboardKey.gameButtonRight1) {
      if (event is! KeyUpEvent && _held.add(key)) _hold();
      return KeyEventResult.handled;
    }
    if (_select.contains(key)) {
      if (down) interact();
      return KeyEventResult.handled;
    }
    if (key == LogicalKeyboardKey.gameButtonX) {
      if (down) attack();
      return KeyEventResult.handled;
    }
    final tab = _tabs[key];
    if (tab != null) {
      if (down) openBook(tab);
      return KeyEventResult.handled;
    }
    return KeyEventResult.ignored;
  }

  void _hold() {
    if (!_world) return;
    double pressed(LogicalKeyboardKey key) => _held.contains(key) ? 1.0 : 0.0;
    final x =
        pressed(LogicalKeyboardKey.arrowRight) -
        pressed(LogicalKeyboardKey.arrowLeft) +
        _axes[3];
    final y =
        pressed(LogicalKeyboardKey.arrowUp) -
        pressed(LogicalKeyboardKey.arrowDown) -
        _axes[4];
    final move = [
      x == 0 ? _axes[0] : x.clamp(-1.0, 1.0),
      y == 0 ? _axes[1] : y.clamp(-1.0, 1.0),
    ];
    final guard = _held.contains(LogicalKeyboardKey.gameButtonLeft1);
    final run = _held.contains(LogicalKeyboardKey.gameButtonRight1);
    if (move.every((n) => n == 0) && _axes[2] == 0 && !guard && !run) {
      if (_sent) input.release(this);
      _sent = false;
    } else {
      input.hold(this, move: move, look: [_axes[2], 0], guard: guard, run: run);
      _sent = true;
    }
  }

  void _inputChanged() {
    if (!_world) reset();
  }

  void reset() {
    _held.clear();
    _axes = const [0, 0, 0, 0, 0];
    _direction = null;
    if (_sent) input.release(this);
    _sent = false;
  }

  void dispose() {
    _active = false;
    input.removeListener(_inputChanged);
    FocusManager.instance.removeEarlyKeyEventHandler(key);
    if (defaultTargetPlatform == TargetPlatform.android) channel.setMethodCallHandler(null);
    reset();
  }
}
