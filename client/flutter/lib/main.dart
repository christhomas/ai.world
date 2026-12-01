import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'ai_world_flutter.dart';
import 'src/app_shell.dart';
import 'src/shell/ledger_fonts.dart';
import 'src/tv_renderer_switch.dart';
import 'src/tv_video.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  registerLedgerFontLicences();
  await SystemChrome.setPreferredOrientations(const [
    DeviceOrientation.landscapeLeft,
    DeviceOrientation.landscapeRight,
  ]);
  await SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  runApp(const AiWorldClient());
}

/// The game, played on the phone. A renderer developer can instead point the app at the scene
/// feed with `--dart-define=SCENE_FEED_URL=ws://…` (client/flutter/README.md); a normal build never
/// looks for one, and has no address to fall back on.
class AiWorldClient extends StatelessWidget {
  const AiWorldClient({super.key});
  static const sceneFeed = String.fromEnvironment('SCENE_FEED_URL');
  static const tvGameHost = String.fromEnvironment('TV_GAME_HOST');
  static const tvGameToken = String.fromEnvironment('TV_GAME_TOKEN');
  static const tvVideoHost = String.fromEnvironment('TV_VIDEO_HOST');
  static const tvRenderer = String.fromEnvironment('TV_RENDERER', defaultValue: 'video');

  /// The player's own text size, as far as a phone held sideways has room for it (#578): smaller
  /// as asked, and larger by up to a third, which is what the HUD and the books are laid out to take.
  static const maxTextScale = 1.3;
  static Widget readable(BuildContext context, Widget? child) =>
    MediaQuery.withClampedTextScaling(maxScaleFactor: maxTextScale, child: child ?? const SizedBox.shrink());

  static Widget _native(BuildContext context) =>
    AppShell(tvGameHost: tvGameHost, tvGameToken: tvGameToken == '' ? null : tvGameToken);
  static Widget _video(BuildContext context) => const TvVideo(address: tvVideoHost, token: tvGameToken);

  @override
  Widget build(BuildContext context) => MaterialApp(
    debugShowCheckedModeBanner: false,
    builder: readable,
    // A build that knows both hosts carries both TV renderers; both thumbsticks flip between them.
    home: Scaffold(body: sceneFeed != '' ? const _WorldFeed()
      : tvVideoHost == '' ? _native(context)
      : tvGameHost == '' ? _video(context)
      : TvRendererSwitch(native: _native, video: _video,
          initial: tvRenderer == 'native' ? TvRenderer.native : TvRenderer.video)),
  );
}

class _WorldFeed extends StatefulWidget {
  const _WorldFeed();
  @override
  State<_WorldFeed> createState() => _WorldFeedState();
}

class _WorldFeedState extends State<_WorldFeed> {
  static const address = AiWorldClient.sceneFeed;
  WebSocket? _socket;
  StreamSubscription<dynamic>? _subscription;
  List<int>? _latest;
  SceneGeometryCache? _geometryCache;
  FlutterFramePipeline? _pipeline;
  bool _applying = false;
  bool _connecting = false;
  String _status = 'Connecting to scene feed';

  Future<void> _ready(NativeWorldRenderer renderer) async {
    _pipeline = FlutterFramePipeline(renderer);
    await _connect(renderer, retry: true);
  }

  Future<void> _connect(NativeWorldRenderer renderer, {required bool retry}) async {
    if (_connecting || _socket != null) return;
    _connecting = true;
    try {
      final socket = await WebSocket.connect(address);
      if (!mounted) {
        await socket.close();
        return;
      }
      _socket = socket;
      final geometryCache = SceneGeometryCache();
      _geometryCache = geometryCache;
      setState(() => _status = 'Waiting for scene');
      _subscription = socket.listen(
        (message) {
          if (message is! List<int>) return;
          _latest = message;
          if (!_applying) unawaited(_consume());
        },
        onDone: () {
          if (!identical(_socket, socket)) return;
          _socket = null;
          _geometryCache = null;
          _latest = null;
          _scheduleReconnect(renderer);
          if (mounted) setState(() => _status = 'Scene feed disconnected');
        },
        onError: (Object error) {
          if (!identical(_socket, socket)) return;
          _socket = null;
          _geometryCache = null;
          _latest = null;
          unawaited(socket.close());
          _scheduleReconnect(renderer);
          if (mounted) setState(() => _status = 'Scene feed error: $error');
        },
      );
    } catch (error) {
      if (mounted) {
        setState(() => _status = 'Scene feed unavailable at $address: $error');
      }
      if (retry) _scheduleReconnect(renderer);
    } finally {
      _connecting = false;
    }
  }

  Timer? _reconnectTimer;
  var _retryDelay = const Duration(seconds: 1);

  void _scheduleReconnect(NativeWorldRenderer renderer) {
    if (!mounted || _reconnectTimer?.isActive == true) return;
    final delay = _retryDelay;
    _retryDelay = Duration(
      milliseconds: (_retryDelay.inMilliseconds * 2).clamp(1000, 30000).toInt(),
    );
    _reconnectTimer = Timer(delay, () {
      _reconnectTimer = null;
      if (mounted) unawaited(_connect(renderer, retry: true));
    });
  }

  Future<void> _consume() async {
    _applying = true;
    try {
      while (mounted && _latest != null) {
        final message = _latest!;
        _latest = null;
        try {
          final frame = SceneFrame.fromJson(
            jsonDecode(utf8.decode(gzip.decode(message)))
                as Map<String, dynamic>,
            geometryCache: _geometryCache,
          );
          await _pipeline!.draw(frame);
          if (mounted && _status.isNotEmpty) setState(() => _status = '');
          _retryDelay = const Duration(seconds: 1);
        } catch (error) {
          if (mounted) setState(() => _status = 'Scene error: $error');
        }
      }
    } finally {
      _applying = false;
      if (mounted && _latest != null) unawaited(_consume());
    }
  }

  @override
  void dispose() {
    _reconnectTimer?.cancel();
    _latest = null;
    _subscription?.cancel();
    _socket?.close();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Stack(
    fit: StackFit.expand,
    children: [
      NativeWorldView(onCreated: _ready),
      if (_status.isNotEmpty)
        SafeArea(
          child: Align(
            alignment: Alignment.topCenter,
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Text(
                _status,
                style: const TextStyle(color: Colors.white, fontSize: 16),
              ),
            ),
          ),
        ),
    ],
  );
}
