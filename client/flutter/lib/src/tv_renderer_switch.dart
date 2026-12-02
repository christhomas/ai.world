import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'state_engine.dart';

/// Which picture the TV shows: the world drawn by the TV itself, or the Ryzen's video of it.
enum TvRenderer { native, video }

/// Holds both TV renderers in one app. Clicking both thumbsticks together (each within [window] of
/// the other) flips between them.
///
/// Only one side is ever mounted. Both sides own the gamepad platform channel and the video side
/// owns a decoder surface, so the old side is fully disposed for one empty frame before the new
/// side is built.
class TvRendererSwitch extends StatefulWidget {
  const TvRendererSwitch({super.key, required this.native, required this.video,
    this.initial = TvRenderer.video, this.storageRoot});

  final WidgetBuilder native, video;
  final TvRenderer initial;

  /// Where the last choice is kept; the app's private storage when null.
  final Future<Directory> Function()? storageRoot;

  static final chord = {LogicalKeyboardKey.gameButtonThumbLeft, LogicalKeyboardKey.gameButtonThumbRight};
  static const window = Duration(milliseconds: 400);

  @override
  State<TvRendererSwitch> createState() => _TvRendererSwitchState();
}

class _TvRendererSwitchState extends State<TvRendererSwitch> {
  late TvRenderer _shown = widget.initial;
  // Nothing is shown until the kept choice is read, so the other side never starts a session.
  bool _switching = true;
  final Map<LogicalKeyboardKey, Duration> _pressed = {};
  File? _choice;
  String? _notice;
  Timer? _noticeTimer;

  @override
  void initState() {
    super.initState();
    HardwareKeyboard.instance.addHandler(_key);
    unawaited(_restore());
  }

  Future<void> _restore() async {
    try {
      final root = await (widget.storageRoot?.call() ?? StateEngine.storageRoot().then(Directory.new));
      final file = File('${root.path}/tv-renderer');
      _choice = file;
      if (file.existsSync()) {
        final kept = file.readAsStringSync().trim();
        _shown = TvRenderer.values.where((r) => r.name == kept).firstOrNull ?? _shown;
      }
    } catch (_) {
      // Without storage the build's default renderer is shown each time.
    }
    if (mounted) setState(() => _switching = false);
  }

  bool _key(KeyEvent event) {
    final key = event.logicalKey;
    if (!TvRendererSwitch.chord.contains(key)) return false;
    if (event is KeyDownEvent) {
      final other = _pressed[TvRendererSwitch.chord.firstWhere((k) => k != key)];
      _pressed[key] = event.timeStamp;
      if (other != null && (event.timeStamp - other).abs() <= TvRendererSwitch.window) {
        _pressed.clear();
        _flip(_shown == TvRenderer.native ? TvRenderer.video : TvRenderer.native);
      }
    }
    return true;
  }

  void _flip(TvRenderer next, {bool announce = true}) {
    if (_switching || next == _shown) return;
    setState(() => _switching = true);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      _noticeTimer?.cancel();
      setState(() {
        _switching = false;
        _shown = next;
        _notice = announce ? (next == TvRenderer.native ? 'TV renderer' : 'Ryzen video') : null;
      });
      if (announce) _noticeTimer = Timer(const Duration(seconds: 2), () { if (mounted) setState(() => _notice = null); });
      final file = _choice;
      try {
        file?.writeAsStringSync(next.name);
      } catch (_) {
        // The flip still happens; only the next launch forgets it.
      }
    });
  }

  @override
  void dispose() {
    HardwareKeyboard.instance.removeHandler(_key);
    _noticeTimer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Stack(fit: StackFit.expand, children: [
    if (_switching) const ColoredBox(color: Colors.black)
    else KeyedSubtree(key: ValueKey(_shown), child: (_shown == TvRenderer.native ? widget.native : widget.video)(context)),
    if (_notice case final notice?) Align(alignment: Alignment.topCenter, child: Padding(
      padding: const EdgeInsets.only(top: 24),
      child: DecoratedBox(decoration: BoxDecoration(color: Colors.black54, borderRadius: BorderRadius.circular(8)),
        child: Padding(padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: Text(notice, key: const ValueKey('tv-renderer-notice'),
            style: const TextStyle(color: Colors.white, fontSize: 18)))))),
  ]);
}
