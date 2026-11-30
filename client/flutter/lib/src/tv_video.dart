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
  WebSocket? _socket;
  int? _texture;
  String _status = 'Connecting to AI World…';
  bool _failed = false;
  Offset _drag = Offset.zero;
  Object? _lastMotion;
  late final _input = InputOwnerController(_sendInput);
  late final _gamepad = GamepadControls(input: _input, playing: () => _texture != null,
    canGoBack: () => true, onTv: () {}, interact: () => _input.action('interact'),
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
    socket.add(jsonEncode({'input': input}));
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _gamepad.attach();
    unawaited(_connect());
  }

  Future<void> _connect() async {
    final address = Uri.tryParse(widget.address);
    try {
      if (address == null || (address.scheme != 'wss' && !(address.scheme == 'ws' && address.host == '127.0.0.1'))) {
        throw const FormatException('Use the paired TV connection');
      }
      final socket = await WebSocket.connect(widget.address, headers: {'Authorization': 'Bearer ${widget.token}'});
      if (!mounted) { await socket.close(); return; }
      _lastMotion = null;
      _socket = socket;
      await for (final data in socket) {
        if (!mounted) break;
        if (data is String) {
          final message = jsonDecode(data) as Map;
          final size = {'width': message['width'] as int, 'height': message['height'] as int};
          final texture = await _video.invokeMethod<int>('open', size);
          if (!mounted) break;
          setState(() => _texture = texture);
        } else if (data is List<int>) {
          await _video.invokeMethod<void>('frame', {'bytes': data is Uint8List ? data : Uint8List.fromList(data)});
        }
      }
      if (mounted) throw StateError('The video connection closed');
    } catch (error) {
      debugPrint('TV video stopped: $error');
      if (mounted) setState(() { _failed = true; _status = 'AI World stream stopped. Press OK to reconnect.'; });
    } finally {
      await _socket?.close();
      _socket = null;
      await _video.invokeMethod<void>('close');
      if (mounted) setState(() => _texture = null);
    }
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
  Widget build(BuildContext context) => ColoredBox(color: Colors.black, child: _texture != null
    ? GestureDetector(onPanStart: (_) => _drag = Offset.zero,
        onPanUpdate: (event) {
          _drag += event.delta;
          _input.hold(this, move: [(_drag.dx / 32).clamp(-1.0, 1.0), (-_drag.dy / 32).clamp(-1.0, 1.0)]);
        }, onPanEnd: (_) => _input.release(this), onPanCancel: () => _input.release(this),
        child: SizedBox.expand(child: Texture(textureId: _texture!, filterQuality: FilterQuality.none)))
    : Center(child: _failed ? TextButton(autofocus: true, onPressed: () {
        setState(() { _failed = false; _status = 'Connecting to AI World…'; });
        unawaited(_connect());
      }, child: Text(_status)) : Text(_status, style: const TextStyle(color: Colors.white))));
}
