import 'dart:convert';
import 'dart:typed_data';

/// A packet is unusable until the engine supplies a fresh full scene.
final class SceneResyncRequired extends FormatException {
  const SceneResyncRequired(super.message);
}

/// Geometry and stable node records for one local engine (or legacy scene-feed connection).
/// Changes are staged and resolved completely before any cache state is committed.
final class SceneGeometryCache {
  Map<String, Map<String, dynamic>> _geometries = {};
  Map<String, Map<String, dynamic>> _nodes = {};
  List<String> _order = [];
  /// The last packet's resolved nodes in draw order, and each key's place among them.
  List<Map<String, dynamic>> _resolved = [];
  Map<String, int> _places = {};
  int? _generation;
  bool _needsResync = true;

  int get length => _geometries.length;
  bool get needsResync => _needsResync;

  /// A native reset or rejected submission makes every following delta unsafe.
  void invalidate() { _needsResync = true; }

  /// [build] gets the frame, every node in draw order and, for a delta, the keys of the nodes this
  /// packet added or changed; null when everything must be looked at again.
  T resolve<T>(Map<String, dynamic> json,
      T Function(Map<String, dynamic> frame, List<Map<String, dynamic>> nodes, Set<String>? touched,
          Map<String, int>? places) build) {
    final versioned = json.containsKey('version') || json.containsKey('generation') || _generation != null;
    try {
      final frame = json['frame'] is Map ? Map<String, dynamic>.from(json['frame'] as Map) : json;
      final generation = json['generation'];
      final full = json['full'] == true;
      if (versioned) {
        if (json['version'] != 1 || generation is! int || generation < 1 || json['full'] is! bool) {
          throw const SceneResyncRequired('Invalid scene packet version or generation');
        }
        if (_generation != null && generation <= _generation!) {
          throw const SceneResyncRequired('Stale or out-of-order scene packet');
        }
        if (!full && (_needsResync || generation != (_generation ?? 0) + 1)) {
          throw const SceneResyncRequired('Scene generation gap or reset');
        }
        _matrix((frame['camera'] as Map)['projection']);
        _matrix((frame['camera'] as Map)['world']);
      }
      final geometries = versioned && full ? <String, Map<String, dynamic>>{} : Map.of(_geometries);
      final definitions = json['geometries'];
      if (definitions != null) {
        for (final entry in (definitions as Map).entries) {
          if (versioned && geometries.containsKey(entry.key)) {
            throw SceneResyncRequired('Scene geometry ${entry.key} was redefined');
          }
          geometries[entry.key as String] = _unpackGeometry(Map<String, dynamic>.from(entry.value as Map));
        }
      }
      final released = ((json['released'] as List?) ?? const []).cast<String>().toSet();
      var records = <String, Map<String, dynamic>>{};
      var order = <String>[];
      List<Map<String, dynamic>> nodes;
      Set<String>? delta;
      var places = _places;
      // each node's place, for a delta that changed nodes in place and nothing else
      Map<String, int>? inPlaces;
      if (versioned) {
        records = full ? {} : Map.of(_nodes);
        final touched = <String>{};
        final removed = (json['removed'] as List).cast<String>();
        final changes = (json['changes'] as List).cast<Map>();
        if (full && (removed.isNotEmpty || changes.isNotEmpty || json['order'] == null)) {
          throw const SceneResyncRequired('A full scene must define its complete node inventory');
        }
        for (final key in removed) {
          if (!touched.add(key) || records.remove(key) == null) {
            throw SceneResyncRequired('Unknown or duplicate scene removal $key');
          }
        }
        for (final raw in (frame['nodes'] as List).cast<Map>()) {
          final node = Map<String, dynamic>.from(raw);
          final key = _key(node);
          if (!touched.add(key)) throw SceneResyncRequired('Duplicate scene node $key');
          records[key] = _unpackInstances(node);
        }
        for (final raw in changes) {
          final change = Map<String, dynamic>.from(raw);
          final key = _key(change);
          if (!touched.add(key) || !records.containsKey(key)) {
            throw SceneResyncRequired('Unknown or duplicate scene change $key');
          }
          if (change.keys.any((key) => !const {'id', 'part', 'world', 'visible', 'instanceMatrices'}.contains(key)) ||
              (!change.containsKey('world') && !change.containsKey('visible') && !change.containsKey('instanceMatrices'))) {
            throw const SceneResyncRequired('Invalid node change');
          }
          records[key] = {...records[key]!, ..._unpackInstances(change)};
        }
        if (!full) delta = touched;
        order = json['order'] == null ? List.of(_order) : (json['order'] as List).cast<String>().toList();
        if (order.length != records.length || order.toSet().length != order.length || order.any((key) => !records.containsKey(key))) {
          throw const SceneResyncRequired('Scene order does not match its nodes');
        }
        Map<String, dynamic> resolveNode(String key, Map<String, int> places) {
          final node = records[key]!;
          final parent = node['parent'];
          if (parent != null && (parent is! String || !places.containsKey(parent) || places[parent]! >= places[key]!)) {
            throw SceneResyncRequired('Unknown or out-of-order parent of $key');
          }
          _matrix(node['world']);
          if (node['kind'] == 'instances' || node.containsKey('instanceMatrices')) {
            final matrices = node['instanceMatrices'];
            if (matrices is! List || matrices.length % 16 != 0 || matrices.any((n) => n is! num || !n.isFinite)) {
              throw const SceneResyncRequired('Invalid instance transforms');
            }
          }
          if (node['visible'] is! bool) throw const SceneResyncRequired('Invalid node visibility');
          return _geometry({...node, 'parent': parent == null ? -1 : places[parent]}, geometries, released);
        }
        // A delta that only changes nodes already in place leaves the order and every other node as
        // the last packet resolved them, so only what it changed is checked and resolved again.
        final inPlace = !full && json['order'] == null && released.isEmpty && removed.isEmpty &&
            _resolved.length == order.length && touched.every(_places.containsKey);
        if (inPlace) {
          inPlaces = places;
          nodes = List.of(_resolved);
          for (final key in touched) { nodes[places[key]!] = resolveNode(key, places); }
        } else {
          places = <String, int>{for (var i = 0; i < order.length; i++) order[i]: i};
          nodes = [for (final key in order) resolveNode(key, places)];
        }
      } else {
        nodes = (frame['nodes'] as List).map((raw) =>
          _geometry(Map<String, dynamic>.from(raw as Map), geometries, released)).toList();
      }
      // Parsing the globals is part of the transaction too.
      final result = build(frame, nodes, delta, inPlaces);
      for (final id in released) { geometries.remove(id); }
      _geometries = geometries;
      if (versioned) {
        _nodes = records;
        _order = order;
        _resolved = nodes;
        _places = places;
        _generation = generation as int;
        _needsResync = false;
      }
      return result;
    } catch (error) {
      if (!versioned) rethrow;
      _needsResync = true;
      if (error is SceneResyncRequired) rethrow;
      throw SceneResyncRequired('Invalid scene packet: $error');
    }
  }

  static String _key(Map<String, dynamic> node) {
    final id = node['id'], part = node['part'];
    if (id is! int || id < 0 || (part != null && (part is! int || part < 0))) {
      throw const SceneResyncRequired('Invalid stable scene node id');
    }
    return part == null ? '$id' : '$id.$part';
  }

  /// Geometry a host sent packed (`geometryEncoding: packed`): each attribute's values and the
  /// indices as `f32le:`, `u16le:` or `u32le:` and base64 bytes, rather than JSON numbers to parse.
  static Map<String, dynamic> _unpackGeometry(Map<String, dynamic> geometry) {
    final attributes = geometry['attributes'];
    if (attributes is Map) {
      geometry['attributes'] = attributes.map((name, raw) {
        final attribute = Map<String, dynamic>.from(raw as Map);
        final values = attribute['values'];
        if (values is String) attribute['values'] = _unpackArray(values);
        return MapEntry(name as String, attribute);
      });
    }
    final indices = geometry['indices'];
    if (indices is String) geometry['indices'] = _unpackArray(indices);
    return geometry;
  }

  static List<num> _unpackArray(String packed) {
    final colon = packed.indexOf(':');
    final type = colon < 0 ? '' : packed.substring(0, colon);
    final size = switch (type) { 'f32le' => 4, 'u32le' => 4, 'u16le' => 2, _ => 0 };
    if (size == 0) throw SceneResyncRequired('Unknown packed geometry type $type');
    final bytes = base64Decode(packed.substring(colon + 1));
    if (bytes.lengthInBytes % size != 0) throw const SceneResyncRequired('Invalid packed geometry');
    final length = bytes.lengthInBytes ~/ size;
    // base64Decode gives a fresh, aligned buffer; a view of it is the array without copying
    if (Endian.host == Endian.little && bytes.offsetInBytes % size == 0) {
      return switch (type) {
        'f32le' => bytes.buffer.asFloat32List(bytes.offsetInBytes, length),
        'u32le' => bytes.buffer.asUint32List(bytes.offsetInBytes, length),
        _ => bytes.buffer.asUint16List(bytes.offsetInBytes, length),
      };
    }
    final data = ByteData.sublistView(bytes);
    return switch (type) {
      'f32le' => Float32List.fromList([for (var i = 0; i < length; i++) data.getFloat32(i * 4, Endian.little)]),
      'u32le' => Uint32List.fromList([for (var i = 0; i < length; i++) data.getUint32(i * 4, Endian.little)]),
      _ => Uint16List.fromList([for (var i = 0; i < length; i++) data.getUint16(i * 2, Endian.little)]),
    };
  }

  static Map<String, dynamic> _unpackInstances(Map<String, dynamic> node) {
    final packed = node['instanceMatrices'];
    if (packed is! String || !packed.startsWith('f32le:')) return node;
    final bytes = base64Decode(packed.substring(6));
    if (bytes.lengthInBytes % (16 * Float32List.bytesPerElement) != 0) {
      throw const SceneResyncRequired('Invalid packed instance transforms');
    }
    final length = bytes.lengthInBytes ~/ Float32List.bytesPerElement;
    if (Endian.host == Endian.little && bytes.offsetInBytes % Float32List.bytesPerElement == 0) {
      node['instanceMatrices'] = bytes.buffer.asFloat32List(bytes.offsetInBytes, length);
    } else {
      final data = ByteData.sublistView(bytes);
      final matrices = Float32List(length);
      for (var i = 0; i < length; i++) {
        matrices[i] = data.getFloat32(i * Float32List.bytesPerElement, Endian.little);
      }
      node['instanceMatrices'] = matrices;
    }
    return node;
  }

  static void _matrix(Object? raw) {
    if (raw is! List || raw.length != 16 || raw.any((n) => n is! num || !n.isFinite)) {
      throw const SceneResyncRequired('Scene matrix must have 16 finite elements');
    }
  }

  static Map<String, dynamic> _geometry(Map<String, dynamic> node,
      Map<String, Map<String, dynamic>> geometries, Set<String> released) {
    final id = node['geometryId'];
    if (id == null) return node;
    final geometry = geometries[id];
    if (geometry == null || released.contains(id)) {
      throw SceneResyncRequired('Frame refers to unknown or released geometry $id');
    }
    return {...node, ...geometry};
  }
}
