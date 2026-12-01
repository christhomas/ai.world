import 'package:flutter/foundation.dart';

const tvPlaytestTiming = kProfileMode && bool.fromEnvironment('TV_SHARED_PLAYTEST');

/// Short intervals of wall-clock timings for the hosted TV development build.
final class TvPlaytestTiming {
  TvPlaytestTiming(this.label);

  final String label;
  final _clock = Stopwatch()..start();
  final _samples = <String, List<int>>{};
  int _lastReport = 0;

  int get now => _clock.elapsedMicroseconds;

  void record(String stage, int duration) {
    (_samples[stage] ??= []).add(duration);
    final at = now;
    if (at - _lastReport < 5000000) return;
    final report = _samples.entries.map((entry) {
      final values = entry.value..sort();
      String ms(int usec) => (usec / 1000).toStringAsFixed(1);
      return '${entry.key}=${values.length}x/${ms(values[values.length ~/ 2])}ms/'
        '${ms(values[(values.length * .95).ceil() - 1])}ms';
    }).join(' ');
    debugPrint('TV_PIPELINE $label ${(at - _lastReport) ~/ 1000}ms $report');
    _samples.clear();
    _lastReport = at;
  }
}
