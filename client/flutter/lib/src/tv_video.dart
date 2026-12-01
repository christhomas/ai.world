import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'shell/gamepad_controls.dart';
import 'shell/input_owner.dart';

class TvVideo extends StatefulWidget {
  const TvVideo({super.key, required this.address, required this.token});
  final String address, token;

  @override
  State<TvVideo> createState() => _TvVideoState();
}

class _TvVideoState extends State<TvVideo> with WidgetsBindingObserver {
  static const _video = MethodChannel('world.ai/video');
  // The decoder and its surface are shared by every TvVideo. One holds them at a time, and only the
  // holder closes them, so a renderer flipped away mid-connect cannot close its successor's decoder.
  static Completer<void>? _videoHeld;
  Completer<void>? _holding;
  WebSocket? _socket;
  bool _ready = false;
  bool _connecting = false;
  bool _flowControl = false;
  int _inputId = 0;
  final _inputClock = Stopwatch()..start();
  final _keyClock = Stopwatch()..start();
  final _pendingInput = <int, int>{};
  String _status = 'Connecting to AI World…';
  bool _failed = false;
  Offset _drag = Offset.zero;
  Object? _lastMotion;
  late final _input = InputOwnerController(_sendInput);
  late final _gamepad = GamepadControls(input: _input, playing: () => _ready || _failed,
    canGoBack: () => true, onTv: () {}, interact: _interact,
    attack: () => _input.action('attack'), openBook: (page) => _input.action(page),
    back: () => unawaited(SystemNavigator.pop()));

  void _sendInput(Map<String, Object?> input) {
    final socket = _socket;
    if (socket == null || socket.readyState != WebSocket.open) return;
    final move = input['move'] as List<double>, look = input['look'] as List<double>;
    final buttons = input['held'] as Map, actions = input['actions'] as List;
    // The host drives keyboard bindings. Analog jitter inside one direction changes nothing.
    final motion = (move[0] < -.26, move[0] > .26, move[1] < -.26, move[1] > .26,
      look[0] < -.5, look[0] > .5, buttons['guard'], buttons['run']);
    if (motion == _lastMotion && actions.isEmpty) return;
    _lastMotion = motion;
    if (_flowControl) {
      if (_pendingInput.length == 32) _pendingInput.remove(_pendingInput.keys.first);
      _pendingInput[++_inputId] = _inputClock.elapsedMilliseconds;
    }
    socket.add(jsonEncode({'input': input, if (_flowControl) 'inputId': _inputId}));
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _gamepad.attach();
    unawaited(_connect());
  }

  Future<void> _connect() async {
    if (_connecting) return;
    _connecting = true;
    final address = Uri.tryParse(widget.address);
    try {
      if (address == null || (address.scheme != 'wss' && !(address.scheme == 'ws' && address.host == '127.0.0.1'))) {
        throw const FormatException('Use the paired TV connection');
      }
      final socket = await WebSocket.connect(widget.address, headers: {
        'Authorization': 'Bearer ${widget.token}',
        'X-AI-World-Video-Timestamps': '2',
      });
      if (!mounted) { await socket.close(); return; }
      _lastMotion = null;
      _socket = socket;
      var frames = 0;
      await for (final data in socket) {
        if (!mounted) break;
        if (data is String) {
          final message = jsonDecode(data) as Map;
          if (message['inputApplied'] case final int id) {
            final start = _pendingInput.remove(id);
            if (start != null) {
              debugPrint('TV_INPUT_ROUND_TRIP ms=${_inputClock.elapsedMilliseconds - start} host_ms=${message['hostMs']}');
            }
            continue;
          }
          _flowControl = (message['frameWindow'] as int? ?? 0) > 0;
          if (_holding == null) {
            // A renderer flipped away may still be releasing them.
            for (var held = _videoHeld; held != null; held = _videoHeld) {
              await held.future;
            }
            if (!mounted) break;
            _holding = _videoHeld = Completer<void>();
          }
          await _video.invokeMethod<void>('open', {
            'width': message['width'] as int,
            'height': message['height'] as int,
            'fps': message['fps'],
            'timestamps': message['timestamps'] == true,
          });
          if (!mounted) break;
          setState(() => _ready = true);
        } else if (data is List<int>) {
          final waiting = await _video.invokeMethod<bool>('frame', {'bytes': data is Uint8List ? data : Uint8List.fromList(data)});
          // A decoder that lost its place asks for a key frame instead of waiting for the next one.
          if (waiting == true && _flowControl && _keyClock.elapsedMilliseconds >= 500) {
            _keyClock.reset();
            socket.add(jsonEncode({'keyFrame': true}));
          }
          if (_flowControl && ++frames % 2 == 0) socket.add(jsonEncode({'videoAck': frames}));
        }
      }
      if (mounted) throw StateError('The video connection closed');
    } catch (error) {
      debugPrint('TV video stopped: $error');
    } finally {
      final socket = _socket;
      _socket = null;
      _flowControl = false;
      _pendingInput.clear();
      if (_holding case final holding?) {
        _holding = null;
        try {
          await _video.invokeMethod<void>('close');
        } catch (error) {
          debugPrint('TV video close failed: $error');
        } finally {
          if (identical(_videoHeld, holding)) _videoHeld = null;
          holding.complete();
        }
      }
      await socket?.close();
      _connecting = false;
      if (mounted) {
        setState(() {
          _ready = false;
          _failed = true;
          _status = 'AI World stream stopped. Press OK to reconnect.';
        });
      }
    }
  }

  void _interact() {
    if (!_failed) {
      _input.action('interact');
      return;
    }
    setState(() {
      _failed = false;
      _status = 'Connecting to AI World…';
    });
    unawaited(_connect());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _input.lifecycle(state == AppLifecycleState.resumed);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _gamepad.dispose();
    _input.dispose();
    unawaited(_socket?.close());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ColoredBox(color: Colors.black, child: _ready
    ? GestureDetector(behavior: HitTestBehavior.opaque, onPanStart: (_) => _drag = Offset.zero,
        onPanUpdate: (event) {
          _drag += event.delta;
          _input.hold(this, move: [(_drag.dx / 32).clamp(-1.0, 1.0), (-_drag.dy / 32).clamp(-1.0, 1.0)]);
        }, onPanEnd: (_) => _input.release(this), onPanCancel: () => _input.release(this),
        child: const SizedBox.expand())
    : Center(child: _failed ? TextButton(autofocus: true, onPressed: _interact,
        child: Text(_status)) : Text(_status, style: const TextStyle(color: Colors.white))));
}
