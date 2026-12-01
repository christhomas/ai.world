import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/services.dart';
import 'host_contract.dart';
import 'tv_playtest_timing.dart';

/// An owned bundled engine in the app's own JavaScript VM: the hero alone (`open`), or the whole
/// shared game (`openGame`, #563). Requests and replies are the shared host contract either way.
class StateEngine {
  StateEngine._(this.session, this.sourceSha, this._token, this._channel, [this._remote]);
  static const _native = MethodChannel('world.ai/state-engine');
  final String session;
  final String sourceSha;
  final String _token;
  final MethodChannel _channel;
  final _RemoteEngine? _remote;
  int _sequence = 0;
  bool _retired = false;
  Future<void>? _disposal;
  Future<void> _tail = Future<void>.value();
  StateEngine? _jobs;
  Future<void> _jobTail = Future<void>.value();
  final List<String> _jobReplies = [];
  Object? _jobFailure;
  bool get isRetired => _retired;
  bool get isHosted => _remote != null;

  static Future<StateEngine> open(String session, {Object? savedHero, AssetBundle? assets, MethodChannel? channel}) =>
    _open(session, manifestPath: 'assets/engine/manifest.json', sourcePath: 'assets/engine/engine.js',
      scope: 'hero-state', arguments: {'savedHero': savedHero == null ? null : jsonEncode(savedHero)},
      assets: assets, channel: channel);

  /// The whole game: `options` names the seed, kind of world, save slot, hero and viewport (see
  /// `src/mobile/game-engine.ts`). Nothing in it is fetched; the bundle was built with the app.
  static Future<StateEngine> openGame(String session, Map<String, Object?> options,
      {AssetBundle? assets, MethodChannel? channel, String? remoteUrl, String? remoteToken}) async {
    if (remoteUrl != null) {
      HostRequestGate(session);
      final remote = await _RemoteEngine.connect(remoteUrl, remoteToken);
      try {
        final ready = jsonDecode(await remote.request(jsonEncode({
          'session': session, 'options': options, 'instanceMatrixEncoding': 'f32le', 'geometryEncoding': 'packed',
          'sceneryEncoding': 'merged',
        }))) as Map;
        final sha = ready['sourceSha'];
        if (ready['version'] != hostContractVersion || sha is! String || !RegExp(r'^[a-f0-9]{40}$').hasMatch(sha)) {
          throw const FormatException('The game host sent an invalid handshake');
        }
        return StateEngine._(session, sha, '', channel ?? _native, remote);
      } catch (_) {
        await remote.close();
        rethrow;
      }
    }
    final jobs = await _open(session, manifestPath: 'assets/engine/jobs-manifest.json', sourcePath: 'assets/engine/jobs.js',
      scope: 'jobs', arguments: {'entry': 'AiWorldJobEngine'}, assets: assets, channel: channel);
    StateEngine? game;
    try {
      game = await _open(session, manifestPath: 'assets/engine/game-manifest.json', sourcePath: 'assets/engine/game.js',
        scope: 'game', arguments: {'entry': 'AiWorldGameEngine', 'options': jsonEncode({...options, 'jobs': 'host'})},
        assets: assets, channel: channel);
      if (game.sourceSha != jobs.sourceSha) throw const FormatException('Game and jobs came from different sources');
      game._jobs = jobs;
      return game;
    } catch (_) {
      try { await game?.dispose(); } finally { await jobs.dispose(); }
      rethrow;
    }
  }

  static Future<StateEngine> _open(String session, {required String manifestPath, required String sourcePath,
      required String scope, required Map<String, Object?> arguments, AssetBundle? assets, MethodChannel? channel}) async {
    HostRequestGate(session);
    final bundle = assets ?? rootBundle;
    final manifest = jsonDecode(await bundle.loadString(manifestPath)) as Map<String, dynamic>;
    if (manifest['contractVersion'] != hostContractVersion || manifest['scope'] != scope ||
        manifest['sourceSha'] is! String || !RegExp(r'^[0-9a-f]{40}$').hasMatch(manifest['sourceSha'] as String) ||
        manifest['bundleSha256'] is! String || !RegExp(r'^[0-9a-f]{64}$').hasMatch(manifest['bundleSha256'] as String)) {
      throw const FormatException('Invalid engine manifest');
    }
    final source = await bundle.load(sourcePath);
    final native = channel ?? _native;
    final token = await native.invokeMethod<String>('create', {
      'session': session, 'source': source.buffer.asUint8List(source.offsetInBytes, source.lengthInBytes),
      'bundleSha256': manifest['bundleSha256'],
      ...arguments,
    });
    if (token == null || token.isEmpty) throw StateError('Native engine did not return an owner');
    return StateEngine._(session, manifest['sourceSha'] as String, token, native);
  }

  /// Native application-support/files directory, outside temporary and shared storage.
  static Future<String> storageRoot() async {
    final path = await _native.invokeMethod<String>('storageRoot');
    if (path == null || path.isEmpty) throw StateError('Native storage root unavailable');
    return path;
  }

  Future<Map<String, dynamic>> request(String type, Map<String, dynamic> payload) {
    if (_retired) return Future.error(StateError('Engine retired'));
    final sequence = _sequence;
    final value = validateHostRequest({'version': hostContractVersion, 'session': session,
      'sequence': sequence, 'id': 'request:$sequence', 'type': type, 'payload': payload});
    _sequence++;
    final timing = _remote?.timing;
    final queuedAt = timing?.now;
    final stage = type == 'step' && payload['scene'] == true ? 'scene' : type;
    final result = _tail.then((_) async {
      if (_retired) throw StateError('Engine retired');
      if (_jobFailure != null) throw StateError('Background game jobs failed: $_jobFailure');
      // Job replies are opaque wire strings. Dart never unpacks or copies their geometry arrays.
      final jobs = _jobReplies.isEmpty ? null : '[${_jobReplies.join(',')}]';
      _jobReplies.clear();
      final wire = jsonEncode(value);
      final remote = _remote;
      final sentAt = timing?.now;
      final text = remote != null ? await remote.request(wire) : await _channel.invokeMethod<String>('request', {
        'token': _token, 'request': wire, 'jobs': ?jobs,
      });
      if (_retired) throw StateError('Engine retired');
      final receivedAt = timing?.now;
      final reply = jsonDecode(text ?? '') as Map<String, dynamic>;
      if (timing != null) {
        timing.record('${stage}_queue', sentAt! - queuedAt!);
        timing.record('${stage}_reply', receivedAt! - sentAt);
        timing.record('${stage}_decode', timing.now - receivedAt);
      }
      if (reply['version'] != hostContractVersion || reply['session'] != session ||
          reply['sequence'] != sequence || reply['requestId'] != value['id'] ||
          !const ['result', 'error'].contains(reply['type']) || reply['payload'] is! Map) {
        throw const FormatException('Invalid engine result');
      }
      _relayJobs(reply['jobs']);
      return reply;
    });
    // A lost native reply leaves sequence consumption unknown. Retire rather than guess/replay.
    _tail = result.then<void>((_) {}, onError: (Object error, StackTrace stack) {
      _retired = true;
    });
    return result;
  }

  /// One ordered stream to the second context, without ever joining it to the game's request tail.
  /// A slow mesh may still be running when an action, save or next frame returns from the game.
  void _relayJobs(Object? commands) {
    if (commands == null) return;
    final owner = _jobs;
    if (owner == null || commands is! List || commands.any((command) => command is! String)) {
      throw const FormatException('Invalid game job commands');
    }
    for (final command in commands.cast<String>()) {
      _jobTail = _jobTail.then((_) async {
        if (_retired || _jobFailure != null) return;
        final reply = await _channel.invokeMethod<String>('request', {'token': owner._token, 'request': command});
        if (_retired) return;
        if (reply == null || reply.isEmpty) throw const FormatException('Missing game job reply');
        _jobReplies.add(reply);
      }).catchError((Object error) {
        if (!_retired) _jobFailure = error;
      });
    }
  }

  Future<void> dispose() {
    if (_disposal != null) return _disposal!;
    _retired = true;
    _jobReplies.clear();
    if (_remote case final remote?) return _disposal = remote.close();
    // Removing both native owners fences queued jobs now. Each context is released on its own
    // native thread after its current call; the game's thread never waits for that CPU work.
    return _disposal = Future.wait<void>([
      _tail.then((_) => _channel.invokeMethod<void>('dispose', {'token': _token})),
      if (_jobs case final jobs?) jobs.dispose(),
    ]).then((_) {});
  }
}

/// One reliable, ordered host-contract stream over the paired connection.
class _RemoteEngine {
  _RemoteEngine(this.socket) : replies = StreamIterator(socket);
  final WebSocket socket;
  final StreamIterator<dynamic> replies;
  final timing = tvPlaytestTiming ? TvPlaytestTiming('requests') : null;

  static Future<_RemoteEngine> connect(String address, String? token) async {
    final url = Uri.tryParse(address);
    if (url == null || !(url.scheme == 'wss' || (url.scheme == 'ws' && url.host == '127.0.0.1')) ||
        url.userInfo.isNotEmpty || url.host.isEmpty) {
      throw const FormatException('Configure a secure game host or the TV’s local tunnel');
    }
    try {
      final socket = await WebSocket.connect(address, headers: {if (token != null) 'Authorization': 'Bearer $token'})
        .timeout(const Duration(seconds: 10));
      return _RemoteEngine(socket);
    } catch (_) {
      throw StateError('The Ryzen game host is unreachable');
    }
  }

  Future<String> request(String text) async {
    socket.add(text);
    if (await replies.moveNext().timeout(const Duration(seconds: 90)) && replies.current is String) {
      return replies.current as String;
    }
    throw StateError('The game host stopped responding');
  }

  Future<void> close() async {
    await replies.cancel();
    await socket.close().timeout(const Duration(seconds: 2), onTimeout: () {});
  }
}
