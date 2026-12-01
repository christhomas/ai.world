import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:convert';

import 'colour.dart';
import 'native_world_renderer.dart';
import 'render_mesh.dart';
import 'scene_geometry_cache.dart';
import 'tv_playtest_timing.dart';
export 'scene_geometry_cache.dart';

/// Dart's consumer of the engine-owned FrameDescription in src/core/scene.ts.
/// The JSON form uses ordinary arrays for typed geometry buffers.
final class SceneFrame {
  factory SceneFrame.fromJson(
    Map<String, dynamic> json, {
    SceneGeometryCache? geometryCache,
  }) {
    return (geometryCache ?? SceneGeometryCache()).resolve(json, (packet, nodes, touched, places) {
      final time = packet['renderTimeMs'];
      if (time != null && (time is! num || !time.isFinite || time < 0)) {
        throw const FormatException('Scene animation time must be finite nonnegative milliseconds');
      }
      return SceneFrame._(
        generation: json['generation'] as int?,
        full: json['full'] == true,
        renderTimeMs: (time as num?)?.toDouble(),
        camera: Map<String, dynamic>.from(packet['camera'] as Map),
        background: packet['background'] as int?,
        coast: packet['coast'] == null
            ? null
            : Map<String, dynamic>.from(packet['coast'] as Map),
        cutaway: packet['cutaway'] == null
            ? null
            : Map<String, dynamic>.from(packet['cutaway'] as Map),
        season: packet['season'] == null
            ? null
            : SeasonTint.fromJson(
                Map<String, dynamic>.from(packet['season'] as Map),
              ),
        fog: packet['fog'] == null
            ? null
            : Map<String, dynamic>.from(packet['fog'] as Map),
        nodes: nodes,
        touched: touched,
        places: places,
      );
    });
  }

  const SceneFrame._({
    required this.generation,
    required this.full,
    required this.renderTimeMs,
    required this.camera,
    required this.background,
    required this.coast,
    required this.cutaway,
    required this.season,
    required this.fog,
    required this.nodes,
    this.touched,
    this.places,
  });

  final int? generation;
  final bool full;
  final Map<String, dynamic> camera;
  final double? renderTimeMs;
  final int? background;
  final Map<String, dynamic>? coast;
  final Map<String, dynamic>? cutaway;

  /// Colours every material whose effects name 'season'; null draws them untinted.
  final SeasonTint? season;
  final Map<String, dynamic>? fog;
  final List<Map<String, dynamic>> nodes;

  /// For a delta, the keys (`id` or `id.part`) of the nodes it added or changed; every other node is
  /// as the previous frame left it. Null for a full scene or an unversioned frame.
  final Set<String>? touched;

  /// For a delta that only changed nodes in place, each node key's index in [nodes]; otherwise null.
  final Map<String, int>? places;
}

/// The frame's season: `FrameDescription.season` in src/core/scene.ts.
///
/// WebGL draws it as a shader uniform, `mix(colour * multiply, snow, frost)`
/// on the unlit colour. Here it is the same sum on the colour baked into each
/// vertex, so the native renderers draw autumn and winter without knowing
/// either exists.
final class SeasonTint {
  const SeasonTint({
    required this.multiply,
    required this.frost,
    required this.snow,
  });

  factory SeasonTint.fromJson(Map<String, dynamic> json) {
    final multiply = _numbers(json['multiply']);
    if (multiply.length != 3) {
      throw const FormatException('Season multiply must have three channels');
    }
    return SeasonTint(
      multiply: multiply,
      frost: (json['frost'] as num?)?.toDouble() ?? 0,
      snow: (json['snow'] as num?)?.toInt() ?? 0xffffff,
    );
  }

  /// Linear, and free to pass one.
  final List<double> multiply;

  /// How far toward [snow] the colour is blended, nought to one.
  final double frost;

  /// sRGB hex, like every other authored colour in the frame.
  final int snow;

  /// One linear colour channel, tinted.
  double apply(double colour, int channel, List<double> snowLinear) =>
      colour * multiply[channel] * (1 - frost) + snowLinear[channel] * frost;

  Map<String, Object> toJson() => <String, Object>{
    'multiply': multiply,
    'frost': frost,
    'snow': snow,
  };
}

/// Maps the same neutral frame submitted to WebGL and recording onto native buffers.
final class FlutterFramePipeline {
  FlutterFramePipeline(this.renderer, {this.retainTransforms = false});

  final NativeWorldRenderer renderer;
  final bool retainTransforms;
  final Set<String> _mounted = <String>{};
  final Map<String, Object> _fingerprints = <String, Object>{};
  Map<String, Object?> _worldMatrices = {};
  /// Each mounted mesh's opacity. It is a uniform the renderer sets per mesh, not baked into the
  /// vertices, so fading rain sends a number instead of its every drop again.
  Map<String, double> _opacities = {};
  Object? _season;
  /// The draw order last sent: a scene that keeps it sends none, rather than a thousand names again.
  List<String> _sentOrder = const [];
  /// Instanced nodes seen to move. GLES2 draws a placed instance with a call of its own, so a node
  /// is baked into one buffer, drawn at once, until its instances first move; then its one copy of
  /// the geometry is placed per instance from then on, and moving costs no more uploads.
  final Set<String> _moving = <String>{};
  static const _identity = <double>[1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1];
  final _timing = tvPlaytestTiming ? TvPlaytestTiming('submit') : null;

  Future<void> _drawing = Future<void>.value();
  bool _needsFull = true;

  Future<void> draw(SceneFrame frame) {
    final next = _drawing.then((_) => _draw(frame));
    // A failed frame is reported to its caller; it must not poison the submission queue.
    _drawing = next.catchError((Object error) { _needsFull = true; });
    return next;
  }

  Future<void> _draw(SceneFrame frame) async {
    final timing = _timing;
    final began = timing?.now;
    if (frame.generation != null && _needsFull && !frame.full) {
      throw const SceneResyncRequired('Native renderer needs a full scene');
    }
    final camera = frame.camera;
    if (camera['orthographic'] != true) {
      throw UnsupportedError('Flutter supports orthographic scene cameras');
    }
    final projection = _numbers(camera['projection']);
    final world = _numbers(camera['world']);
    if (projection.length != 16 || world.length != 16) {
      throw FormatException('Scene camera matrices must have 16 elements');
    }
    final lights = frame.nodes.where((node) => const {'directional', 'ambient', 'hemisphere', 'point'}.contains(node['kind']))
      .map(nativeLight).toList();
    var cutaway = const CutawayState(enabled: false, heroX: 0, heroY: 0, heroZ: 0);
    if (frame.cutaway case final state?) {
      final hero = _numbers(state['hero']);
      if (hero.length != 3) throw const FormatException('Cutaway hero must have three coordinates');
      cutaway = CutawayState(enabled: state['enabled'] == true, heroX: hero[0], heroY: hero[1], heroZ: hero[2]);
    }
    final uploads = <RenderMesh>[];
    final transforms = <String, Map<String, Object>>{};
    final opacityChanges = <String, double>{};
    var baking = 0;
    final reasons = timing == null ? null : <String, int>{};
    // A delta names the few nodes it changed. Every other mounted mesh keeps its state as it was,
    // rather than rebuilding and comparing the state of every node in the scene each packet. A
    // season changes what every seasoned mesh bakes, so it looks at them all again.
    final seasonState = frame.season?.toJson();
    final touched = frame.full || _needsFull || !_sameMeshValue(_season, seasonState) ? null : frame.touched;
    // When the delta changed nodes in place and none of them comes or goes from the meshes mounted,
    // the order and every other mesh stand as they were: only the changed nodes are visited, and
    // their state is written straight into what is kept, rather than every node's copied anew.
    final places = frame.places;
    var inPlace = touched != null && places != null;
    if (inPlace) {
      for (final key in touched) {
        final at = places[key];
        if (at == null) { inPlace = false; break; }
        final node = frame.nodes[at];
        final kind = node['kind'];
        final drawn = node['visible'] != false && (kind == 'mesh' || kind == 'instances' || kind == 'points') &&
            (kind != 'instances' || (node['instanceMatrices'] as List?)?.isNotEmpty == true);
        if (drawn != _mounted.contains(_meshId(node))) { inPlace = false; break; }
      }
    }
    final worldMatrices = inPlace ? _worldMatrices : <String, Object?>{};
    final opacities = inPlace ? _opacities : <String, double>{};
    final fingerprints = inPlace ? _fingerprints : <String, Object>{};
    final next = inPlace ? _mounted : <String>{};
    final visit = inPlace ? [for (final key in touched!) frame.nodes[places![key]!]] : frame.nodes;
    for (final node in visit) {
      if (touched != null && !inPlace) {
        final id = _meshId(node);
        if (!touched.contains(id.substring(6))) {
          if (_mounted.contains(id)) {
            next.add(id);
            fingerprints[id] = _fingerprints[id]!;
            if (_worldMatrices.containsKey(id)) worldMatrices[id] = _worldMatrices[id];
            if (_opacities[id] case final opacity?) opacities[id] = opacity;
          }
          continue;
        }
      }
      if (node['visible'] == false) continue;
      final kind = node['kind'];
      if (kind == 'group' ||
          kind == 'ambient' ||
          kind == 'hemisphere' ||
          kind == 'directional' ||
          kind == 'point') {
        continue;
      }
      if (kind == 'prop-batch') {
        throw UnsupportedError(
          'Expand prop batches before submitting a Flutter frame',
        );
      }
      if (kind != 'mesh' && kind != 'instances' && kind != 'points') {
        throw UnsupportedError('Unknown scene node kind: $kind');
      }
      final id = _meshId(node);
      // what was kept for it, read before anything is written over it
      final before = _fingerprints[id];
      final placedBefore = _worldMatrices[id];
      final opacityBefore = _opacities[id];
      final season = _seasoned(node) ? frame.season : null;
      // A retained mesh is uploaded once where it was authored and moved by its matrix. An instanced
      // node keeps one copy of its geometry, drawn once per instance with that instance's matrix and
      // colour, so its creatures and figures moving no longer bake and send it again every scene.
      // A season multiplies the baked colour and blends it toward snow by its frost. Without frost,
      // or with no colour per instance, tinting each instance afterwards gives the same colour, so
      // only frosted nodes with coloured instances are still baked.
      final instanced = kind == 'instances';
      final tintable = season == null || season.frost == 0 || _plainInstances(node['instanceColours']);
      var placeInstances = instanced && tintable && _moving.contains(id);
      if (instanced && tintable && !placeInstances && retainTransforms && _mounted.contains(id)) {
        // moving is the same instances standing somewhere else; a batch that gains or loses some
        // (scenery joined a cell at a time as the ground arrives) is baked again instead
        final was = before is Map ? before['instanceMatrices'] : null;
        final now = node['instanceMatrices'];
        if (before is Map && was is List && now is List && was.length == now.length &&
            (!_sameMeshValue(was, now) || !_sameMeshValue(before['world'], node['world']))) {
          _moving.add(id);
          placeInstances = true;
        }
      }
      final retained = retainTransforms && frame.generation != null && (kind == 'mesh' || placeInstances) &&
          node['geometryId'] != null && (node['material'] as Map)['intent'] != 'water';
      final meshState = <String, Object?>{
        'geometryId': node['geometryId'],
        // Older/local test fixtures can still supply raw geometry directly.
        if (node['geometryId'] == null) ...{
          'attributes': node['attributes'],
          'indices': node['indices'],
        },
        if (!retained) 'world': node['world'],
        if (!(retained && instanced)) ...{
          'instanceMatrices': node['instanceMatrices'],
          'instanceColours': node['instanceColours'],
        },
        'material': _withoutOpacity(node['material']),
        'visible': node['visible'],
        'kind': kind,
        'castShadow': node['castShadow'],
        'receiveShadow': node['receiveShadow'],
        'renderOrder': node['renderOrder'],
        // baked into the vertices, so a new season is a new upload of what it colours
        'season': season?.toJson(),
      };
      // Packet records keep their unchanged arrays across deltas. Compare those by identity
      // before looking at their contents. Unversioned callers may edit their own arrays in place.
      final fingerprint = frame.generation == null ? jsonEncode(meshState) : meshState;
      if (!next.add(id) && !inPlace) {
        throw FormatException('Two scene nodes are both named $id');
      }
      fingerprints[id] = fingerprint;
      final upload = frame.full || !_sameMeshValue(before, fingerprint);
      if (reasons != null && upload && !frame.full) {
        // why this mesh goes again, for the playtest log: new, or the first field that differs
        final reason = before is! Map ? 'new_$kind' : (meshState.keys.firstWhere(
            (key) => !_sameMeshValue(before[key], meshState[key]), orElse: () => 'other'));
        reasons[reason] = (reasons[reason] ?? 0) + 1;
      }
      if (retained) {
        final placement = instanced
            ? [node['world'], node['instanceMatrices'], node['instanceColours']]
            : node['world'];
        if (upload || !_sameMeshValue(placedBefore, placement)) {
          final placed = instanced ? _instancePlacements(node) : _placement(_numbers(placement));
          if (placed == null) {
            // no instances left to draw: nothing to mount until some come back
            next.remove(id);
            fingerprints.remove(id);
            continue;
          }
          transforms[id] = placed;
        }
        worldMatrices[id] = placement;
      }
      final opacity = ((node['material'] as Map)['opacity'] as num?)?.toDouble() ?? 1;
      opacities[id] = opacity;
      if (!upload && opacityBefore != opacity) opacityChanges[id] = opacity;
      if (!upload) continue;
      final bakeBegan = timing?.now;
      final mesh = _mesh(
        kind == 'points'
            ? _expandPoints(node)
            : retained
            ? {...node, 'kind': 'mesh', 'world': _identity, 'instanceMatrices': null, 'instanceColours': null}
            : node,
        id,
        season,
      );
      if (bakeBegan != null) baking += timing!.now - bakeBegan;
      if (mesh == null) {
        next.remove(id);
        fingerprints.remove(id);
        transforms.remove(id);
        worldMatrices.remove(id);
        opacities.remove(id);
        continue;
      }
      uploads.add(mesh);
    }
    final removed = inPlace ? const <String>[] : _mounted.difference(next).toList();
    final order = inPlace ? _sentOrder : next.toList();
    var sameOrder = inPlace || (!frame.full && removed.isEmpty && order.length == _sentOrder.length);
    for (var i = 0; !inPlace && sameOrder && i < order.length; i++) { sameOrder = order[i] == _sentOrder[i]; }
    if (frame.generation case final generation?) {
      final prepared = timing?.now;
      await renderer.applyScene(generation: generation, full: frame.full,
        projection: Float32List.fromList(projection), world: Float32List.fromList(world),
        background: frame.background ?? 0x080b18, renderTimeMs: frame.renderTimeMs,
        fog: frame.fog, coast: frame.coast, nodes: lights, cutaway: cutaway,
        meshes: uploads, removed: frame.full ? [] : removed, meshIds: sameOrder ? null : order, transforms: transforms,
        opacities: opacityChanges);
      if (timing != null) {
        final ready = timing.now;
        timing.record('bake', prepared! - began!);
        // what the bake was: time in the meshes themselves, and how many were sent, and how big
        // (counts are written as milliseconds so they share the report's format)
        timing.record('mesh', baking);
        timing.record('uploads', uploads.length * 1000);
        reasons?.forEach((reason, count) => timing.record('why_$reason', count * 1000));
        timing.record('kfloats', uploads.fold<int>(0, (n, mesh) => n + mesh.vertices.length) ~/ 1000 * 1000);
        timing.record('native', ready - prepared);
      }
    } else {
      await renderer.setSceneFrame(projection: Float32List.fromList(projection), world: Float32List.fromList(world),
        background: frame.background ?? 0x080b18, renderTimeMs: frame.renderTimeMs,
        fog: frame.fog, coast: frame.coast, nodes: lights);
      await renderer.setCutaway(cutaway);
      for (final mesh in uploads) { await renderer.putMesh(mesh); }
      for (final old in removed) { await renderer.removeMesh(old); }
    }
    _needsFull = false;
    _season = seasonState;
    // a delta in place wrote what it changed into what is kept already
    if (inPlace) return;
    _sentOrder = order;
    _opacities = opacities;
    _moving.retainAll(next);
    _worldMatrices = worldMatrices;
    _fingerprints
      ..clear()
      ..addAll(fingerprints);
    _mounted
      ..clear()
      ..addAll(next);
  }

  /// Whether an instanced node's instances are all left their own colour (none given, or white).
  static bool _plainInstances(Object? colours) => colours == null || _numbers(colours).every((c) => c == 1);

  /// A material as it decides what is baked: everything but its opacity, which is sent on its own.
  static Object? _withoutOpacity(Object? material) =>
      material is Map && material.containsKey('opacity') ? ({...material}..remove('opacity')) : material;

  static final _scratch = Float64List(16);

  /// Where one retained mesh stands: its matrix, the matrix for its normals, and whether it mirrors.
  static Map<String, Object> _placement(List<double> model) {
    final normal = Float32List(9);
    final mirrored = _normalInto(model, normal, 0);
    return {'world': Float32List.fromList(model), 'normal': normal, 'mirrored': mirrored};
  }

  /// Every instance of a retained instanced node, packed: sixteen numbers of matrix, nine of normal
  /// matrix, a mirror flag and three of colour for each. Null when it has no instance to draw.
  static Map<String, Object>? _instancePlacements(Map<String, dynamic> node) {
    final world = _numbers(node['world']);
    final matrices = _numbers(node['instanceMatrices']);
    if (world.length != 16 || matrices.length % 16 != 0) {
      throw const FormatException('Instance matrices must have 16 elements each');
    }
    final count = matrices.length ~/ 16;
    if (count == 0) return null;
    final colours = node['instanceColours'] == null ? null : _numbers(node['instanceColours']);
    if (colours != null && colours.length != count * 3) {
      throw const FormatException('Instance colours have the wrong length');
    }
    final models = Float32List(count * 16), normals = Float32List(count * 9);
    final mirrors = Float32List(count), tints = Float32List(count * 3)..fillRange(0, count * 3, 1);
    // every scene, for every moving instance: no list is made along the way
    final model = _scratch;
    for (var i = 0; i < count; i++) {
      _multiplyInto(world, matrices, i * 16, model);
      models.setRange(i * 16, i * 16 + 16, model);
      mirrors[i] = _normalInto(model, normals, i * 9) ? 1 : 0;
      if (colours != null) tints.setRange(i * 3, i * 3 + 3, colours, i * 3);
    }
    return {'world': models, 'normal': normals, 'mirrors': mirrors, 'tints': tints};
  }

  /// The native mesh's name: the node's own id, which it keeps while nodes
  /// before it come and go, and its part where one node was split into
  /// several. Its place in the frame would rename every later mesh whenever
  /// one left the middle, and each of them would be baked and sent again.
  static String _meshId(Map<String, dynamic> node) {
    final id = node['id'];
    if (id is! num) throw const FormatException('Scene node has no id');
    final part = node['part'] as num?;
    return part == null ? 'scene:${id.toInt()}' : 'scene:${id.toInt()}.${part.toInt()}';
  }

  /// Whether a node's material takes the frame's season.
  static bool _seasoned(Map<String, dynamic> node) {
    final paint = node['material'];
    if (paint is! Map) return false;
    return (paint['effects'] as List?)?.contains('season') == true;
  }

  RenderMesh? _mesh(Map<String, dynamic> node, String id, SeasonTint? season) {
    final attributes = Map<String, dynamic>.from(node['attributes'] as Map);
    List<double>? attribute(String name, int size) {
      final value = attributes[name];
      if (value == null) return null;
      final entry = Map<String, dynamic>.from(value as Map);
      if (entry['size'] != size) {
        throw FormatException('$name must have $size components');
      }
      return _numbers(entry['values']);
    }

    final positions = attribute('position', 3);
    if (positions == null) {
      throw const FormatException('Scene mesh has no positions');
    }
    final normals = attribute('normal', 3);
    final colours = attribute('color', 3);
    final flow = attribute('flow', 1);
    final sea = attribute('sea', 1);
    if (positions.length % 3 != 0 ||
        (normals != null && normals.length != positions.length) ||
        (colours != null && colours.length != positions.length) ||
        (flow != null && flow.length != positions.length ~/ 3) ||
        (sea != null && sea.length != positions.length ~/ 3)) {
      throw const FormatException(
        'Scene mesh attributes have different vertex counts',
      );
    }
    final count = positions.length ~/ 3;
    final rawIndices = node['indices'] == null
        ? List<int>.generate(count, (i) => i)
        : (node['indices'] as List)
              .map((value) => (value as num).toInt())
              .toList();
    if (rawIndices.length % 3 != 0 ||
        rawIndices.any((i) => i < 0 || i >= count)) {
      throw const FormatException('Scene mesh has invalid triangle indices');
    }
    final paint = Map<String, dynamic>.from(node['material'] as Map);
    final tint = linearFromHex((paint['colour'] as num?)?.toInt() ?? 0xffffff);
    final snow = season == null ? null : linearFromHex(season.snow);
    final material = paint['intent'] == 'water'
        ? RenderMesh.waterMaterial
        : (paint['effects'] as List?)?.any(
                (effect) => effect == 'cutaway' || effect == 'mountain-cutaway',
              ) ==
              true
        ? RenderMesh.cuttableMaterial
        : paint['intent'] == 'unlit' || paint['intent'] == 'points'
        ? RenderMesh.unlitMaterial
        : RenderMesh.terrainMaterial;
    final world = _numbers(node['world']);
    if (world.length != 16) {
      throw const FormatException('Scene node matrix must have 16 elements');
    }
    final matrices = node['kind'] == 'instances'
        ? _numbers(node['instanceMatrices'])
        : <double>[];
    if (matrices.length % 16 != 0) {
      throw const FormatException(
        'Instance matrices must have 16 elements each',
      );
    }
    final instanceCount = node['kind'] == 'instances'
        ? matrices.length ~/ 16
        : 1;
    final instanceColours = node['instanceColours'] == null
        ? null
        : _numbers(node['instanceColours']);
    if (instanceColours != null &&
        instanceColours.length != instanceCount * 3) {
      throw const FormatException('Instance colours have the wrong length');
    }
    if (instanceCount == 0 || rawIndices.isEmpty) return null;
    final vertices = Float32List(
      count * instanceCount * RenderMesh.floatsPerVertex,
    );
    final indices = Int32List(rawIndices.length * instanceCount);
    for (var instance = 0; instance < instanceCount; instance++) {
      final transform = node['kind'] == 'instances'
          ? _multiply(
              world,
              matrices.sublist(instance * 16, instance * 16 + 16),
            )
          : world;
      final normalTransform = _normalMatrix(transform);
      // Baking a reflection changes triangle winding. Keep the authored front face
      // alongside its inverse-transformed normal, as WebGL does for mirrored objects.
      final mirrored = _linearDeterminant(transform) < 0;
      final shade = instanceColours == null
          ? const <double>[1, 1, 1]
          : instanceColours.sublist(instance * 3, instance * 3 + 3);
      for (var vertex = 0; vertex < count; vertex++) {
        final source = vertex * 3,
            target = (instance * count + vertex) * RenderMesh.floatsPerVertex;
        final x = positions[source],
            y = positions[source + 1],
            z = positions[source + 2];
        vertices[target] =
            transform[0] * x +
            transform[4] * y +
            transform[8] * z +
            transform[12];
        vertices[target + 1] =
            transform[1] * x +
            transform[5] * y +
            transform[9] * z +
            transform[13];
        vertices[target + 2] =
            transform[2] * x +
            transform[6] * y +
            transform[10] * z +
            transform[14];
        final nx = normals?[source] ?? 0,
            ny = normals?[source + 1] ?? 1,
            nz = normals?[source + 2] ?? 0;
        final normalX =
            normalTransform[0] * nx +
            normalTransform[3] * ny +
            normalTransform[6] * nz;
        final normalY =
            normalTransform[1] * nx +
            normalTransform[4] * ny +
            normalTransform[7] * nz;
        final normalZ =
            normalTransform[2] * nx +
            normalTransform[5] * ny +
            normalTransform[8] * nz;
        final length = math.sqrt(
          normalX * normalX + normalY * normalY + normalZ * normalZ,
        );
        final divisor = length == 0 ? 1 : length;
        vertices[target + 3] = normalX / divisor;
        vertices[target + 4] = normalY / divisor;
        vertices[target + 5] = normalZ / divisor;
        for (var channel = 0; channel < 3; channel++) {
          final colour =
              (paint['vertexColours'] == true
                  ? (colours?[source + channel] ?? 1.0)
                  : 1.0) *
              tint[channel] *
              shade[channel];
          vertices[target + 6 + channel] = season == null
              ? colour
              : season.apply(colour, channel, snow!);
        }
        vertices[target + 9] = material;
        vertices[target + 14] = flow?[vertex] ?? 0;
        vertices[target + 15] = sea?[vertex] ?? 0;
      }
      for (var index = 0; index < rawIndices.length; index += 3) {
        final target = instance * rawIndices.length + index;
        final base = instance * count;
        indices[target] = rawIndices[index] + base;
        indices[target + 1] = rawIndices[index + (mirrored ? 2 : 1)] + base;
        indices[target + 2] = rawIndices[index + (mirrored ? 1 : 2)] + base;
      }
    }
    return RenderMesh(
      id: id,
      vertices: vertices,
      indices: indices,
      castShadow: node['castShadow'] == true,
      receiveShadow: node['receiveShadow'] == true,
      opacity: (paint['opacity'] as num?)?.toDouble() ?? 1,
      emissive: (paint['emissive'] as num?)?.toInt() ?? 0,
      blend: (paint['effects'] as List?)?.contains('additive-blending') == true
          ? 'additive'
          : paint['transparent'] == true
          ? 'alpha'
          : 'opaque',
      depthWrite: paint['depthWrite'] != false,
      depthTest: paint['depthTest'] != false,
      doubleSided: paint['side'] == 'double',
      backSide: paint['side'] == 'back',
      renderOrder: (node['renderOrder'] as num?)?.toInt() ?? 0,
      transparent: paint['transparent'] == true,
    );
  }

  Map<String, dynamic> _expandPoints(Map<String, dynamic> node) {
    final attributes = Map<String, dynamic>.from(node['attributes'] as Map);
    final position = Map<String, dynamic>.from(attributes['position'] as Map);
    final source = _numbers(position['values']);
    if (source.length % 3 != 0) {
      throw const FormatException('Points have invalid positions');
    }
    final paint = Map<String, dynamic>.from(node['material'] as Map);
    final half = ((paint['size'] as num?)?.toDouble() ?? 1) / 2;
    final vertices = <double>[], indices = <int>[];
    for (var at = 0; at < source.length; at += 3) {
      final x = source[at], y = source[at + 1], z = source[at + 2];
      final base = vertices.length ~/ 3;
      vertices.addAll(<double>[
        x - half,
        y - half,
        z,
        x + half,
        y - half,
        z,
        x + half,
        y + half,
        z,
        x - half,
        y + half,
        z,
      ]);
      indices.addAll(<int>[base, base + 1, base + 2, base, base + 2, base + 3]);
    }
    return <String, dynamic>{
      ...node,
      'kind': 'mesh',
      'attributes': <String, dynamic>{
        'position': <String, dynamic>{'size': 3, 'values': vertices},
      },
      'indices': indices,
    };
  }
}

bool _sameMeshValue(Object? before, Object? after) {
  if (identical(before, after)) return true;
  if (before is List && after is List) {
    if (before.length != after.length) return false;
    for (var i = 0; i < before.length; i++) {
      if (!_sameMeshValue(before[i], after[i])) return false;
    }
    return true;
  }
  if (before is Map && after is Map) {
    if (before.length != after.length) return false;
    for (final key in before.keys) {
      if (!after.containsKey(key) || !_sameMeshValue(before[key], after[key])) return false;
    }
    return true;
  }
  return before == after;
}

List<double> _numbers(Object? values) =>
    values is Float32List ? values :
      (values as List).map((value) => (value as num).toDouble()).toList();

/// [a] times the matrix at [offset] in [b], column-major, into [out]: the product without a list
/// made for every row and column of it.
void _multiplyInto(List<double> a, List<double> b, int offset, List<double> out) {
  for (var column = 0; column < 4; column++) {
    final b0 = b[offset + column * 4], b1 = b[offset + column * 4 + 1];
    final b2 = b[offset + column * 4 + 2], b3 = b[offset + column * 4 + 3];
    for (var row = 0; row < 4; row++) {
      out[column * 4 + row] = a[row] * b0 + a[4 + row] * b1 + a[8 + row] * b2 + a[12 + row] * b3;
    }
  }
}

/// The normal matrix of [m] into [out] at [at], as [_normalMatrix] makes it; whether [m] mirrors.
bool _normalInto(List<double> m, List<double> out, int at) {
  final a0 = m[0], a1 = m[1], a2 = m[2];
  final b0 = m[4], b1 = m[5], b2 = m[6];
  final c0 = m[8], c1 = m[9], c2 = m[10];
  final u0 = b1 * c2 - b2 * c1, u1 = b2 * c0 - b0 * c2, u2 = b0 * c1 - b1 * c0;
  final determinant = a0 * u0 + a1 * u1 + a2 * u2;
  if (determinant == 0) throw const FormatException('Scene node transform is singular');
  out[at] = u0 / determinant; out[at + 1] = u1 / determinant; out[at + 2] = u2 / determinant;
  out[at + 3] = (c1 * a2 - c2 * a1) / determinant; out[at + 4] = (c2 * a0 - c0 * a2) / determinant;
  out[at + 5] = (c0 * a1 - c1 * a0) / determinant;
  out[at + 6] = (a1 * b2 - a2 * b1) / determinant; out[at + 7] = (a2 * b0 - a0 * b2) / determinant;
  out[at + 8] = (a0 * b1 - a1 * b0) / determinant;
  return determinant < 0;
}

List<double> _multiply(List<double> a, List<double> b) =>
    List<double>.generate(16, (index) {
      final row = index % 4, column = index ~/ 4;
      return List<double>.generate(
        4,
        (k) => a[k * 4 + row] * b[column * 4 + k],
      ).reduce((x, y) => x + y);
    });

/// Inverse transpose of a column-major affine transform's upper three rows.
double _linearDeterminant(List<double> m) =>
    m[0] * (m[5] * m[10] - m[6] * m[9]) +
    m[1] * (m[6] * m[8] - m[4] * m[10]) +
    m[2] * (m[4] * m[9] - m[5] * m[8]);

List<double> _normalMatrix(List<double> m) {
  final a0 = m[0], a1 = m[1], a2 = m[2];
  final b0 = m[4], b1 = m[5], b2 = m[6];
  final c0 = m[8], c1 = m[9], c2 = m[10];
  final u0 = b1 * c2 - b2 * c1, u1 = b2 * c0 - b0 * c2, u2 = b0 * c1 - b1 * c0;
  final v0 = c1 * a2 - c2 * a1, v1 = c2 * a0 - c0 * a2, v2 = c0 * a1 - c1 * a0;
  final w0 = a1 * b2 - a2 * b1, w1 = a2 * b0 - a0 * b2, w2 = a0 * b1 - a1 * b0;
  final determinant = a0 * u0 + a1 * u1 + a2 * u2;
  if (determinant == 0) {
    throw const FormatException('Scene node transform is singular');
  }
  return <double>[
    u0,
    u1,
    u2,
    v0,
    v1,
    v2,
    w0,
    w1,
    w2,
  ].map((v) => v / determinant).toList();
}
