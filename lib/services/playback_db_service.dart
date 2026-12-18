import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;
import 'package:sqflite/sqflite.dart';

import '../models/song.dart';

/// Snapshot of the temporary active playback session persisted in SQLite.
/// Enables seamless resumption from the exact interrupted timestamp after
/// multi-minute network drops or background process restarts.
class PlaybackCheckpoint {
  final Song song;
  final List<Song> queue;
  final int queueIndex;
  final Duration position;
  final Duration duration;
  final bool waitingForNetwork;
  final DateTime updatedAt;

  const PlaybackCheckpoint({
    required this.song,
    required this.queue,
    required this.queueIndex,
    required this.position,
    required this.duration,
    required this.waitingForNetwork,
    required this.updatedAt,
  });
}

/// SQLite-backed temporary playback store for interrupting/resuming songs reliably.
class PlaybackDbService {
  static final PlaybackDbService _instance = PlaybackDbService._internal();
  factory PlaybackDbService() => _instance;
  PlaybackDbService._internal();

  static const String _dbName = 'musico_temp_playback.db';
  static const int _dbVersion = 1;

  Database? _database;
  Future<Database?>? _openingFuture;

  Future<Database?> _getDb() async {
    if (kIsWeb) return null;
    if (_database != null && _database!.isOpen) return _database;
    return _openingFuture ??= _openDatabase();
  }

  Future<Database?> _openDatabase() async {
    try {
      final dbDir = await getDatabasesPath();
      final dbPath = p.join(dbDir, _dbName);
      final db = await openDatabase(
        dbPath,
        version: _dbVersion,
        onCreate: (db, version) async {
          await db.execute('''
            CREATE TABLE IF NOT EXISTS playback_checkpoint (
              id INTEGER PRIMARY KEY CHECK (id = 1),
              song_key TEXT NOT NULL,
              song_json TEXT NOT NULL,
              queue_json TEXT NOT NULL,
              queue_index INTEGER NOT NULL,
              position_ms INTEGER NOT NULL,
              duration_ms INTEGER NOT NULL,
              waiting_for_network INTEGER NOT NULL DEFAULT 0,
              updated_at INTEGER NOT NULL
            )
          ''');
          await db.execute('''
            CREATE TABLE IF NOT EXISTS song_resume_positions (
              song_key TEXT PRIMARY KEY,
              position_ms INTEGER NOT NULL,
              duration_ms INTEGER NOT NULL,
              updated_at INTEGER NOT NULL
            )
          ''');
        },
      );
      _database = db;
      return db;
    } catch (e) {
      debugPrint('PlaybackDbService open error: $e');
      _openingFuture = null;
      return null;
    }
  }

  /// Persists the current active song, queue slice, and exact millisecond timestamp.
  Future<void> saveCheckpoint({
    required Song song,
    required List<Song> queue,
    required int queueIndex,
    required Duration position,
    required Duration duration,
    bool waitingForNetwork = false,
  }) async {
    final db = await _getDb();
    if (db == null) return;
    try {
      final nowMs = DateTime.now().millisecondsSinceEpoch;
      final songKey = '${song.source}:${song.id}';
      // Store up to 120 tracks around the active index to keep JSON compact and fast.
      final boundedQueue = queue.take(120).map((s) => s.toJson()).toList();
      final clampedIndex =
          boundedQueue.isEmpty ? 0 : queueIndex.clamp(0, boundedQueue.length - 1);

      await db.insert(
        'playback_checkpoint',
        {
          'id': 1,
          'song_key': songKey,
          'song_json': jsonEncode(song.toJson()),
          'queue_json': jsonEncode(boundedQueue),
          'queue_index': clampedIndex,
          'position_ms': position.inMilliseconds,
          'duration_ms': duration.inMilliseconds,
          'waiting_for_network': waitingForNetwork ? 1 : 0,
          'updated_at': nowMs,
        },
        conflictAlgorithm: ConflictAlgorithm.replace,
      );

      if (position > Duration.zero) {
        await db.insert(
          'song_resume_positions',
          {
            'song_key': songKey,
            'position_ms': position.inMilliseconds,
            'duration_ms': duration.inMilliseconds,
            'updated_at': nowMs,
          },
          conflictAlgorithm: ConflictAlgorithm.replace,
        );
      }

      // Periodically prune old per-song checkpoints (keep newest 50).
      await db.execute('''
        DELETE FROM song_resume_positions
        WHERE song_key NOT IN (
          SELECT song_key FROM song_resume_positions
          ORDER BY updated_at DESC
          LIMIT 50
        )
      ''');
    } catch (e) {
      debugPrint('PlaybackDbService saveCheckpoint error: $e');
    }
  }

  /// Restores the latest temporary playback checkpoint from SQLite.
  Future<PlaybackCheckpoint?> loadCheckpoint() async {
    final db = await _getDb();
    if (db == null) return null;
    try {
      final rows = await db.query(
        'playback_checkpoint',
        where: 'id = 1',
        limit: 1,
      );
      if (rows.isEmpty) return null;
      final row = rows.first;

      final songMap = jsonDecode(row['song_json'] as String);
      if (songMap is! Map<String, dynamic>) return null;
      final song = Song.fromJson(songMap);
      if (song.id.isEmpty) return null;

      final queueListRaw = jsonDecode(row['queue_json'] as String);
      final queue = <Song>[];
      if (queueListRaw is List) {
        for (final item in queueListRaw) {
          if (item is Map<String, dynamic>) {
            final parsed = Song.fromJson(item);
            if (parsed.id.isNotEmpty) queue.add(parsed);
          }
        }
      }
      if (queue.isEmpty) queue.add(song);

      return PlaybackCheckpoint(
        song: song,
        queue: queue,
        queueIndex: (row['queue_index'] as int?) ?? 0,
        position: Duration(milliseconds: (row['position_ms'] as int?) ?? 0),
        duration: Duration(milliseconds: (row['duration_ms'] as int?) ?? 0),
        waitingForNetwork: ((row['waiting_for_network'] as int?) ?? 0) == 1,
        updatedAt: DateTime.fromMillisecondsSinceEpoch(
          (row['updated_at'] as int?) ?? 0,
        ),
      );
    } catch (e) {
      debugPrint('PlaybackDbService loadCheckpoint error: $e');
      return null;
    }
  }

  /// Retrieves the saved resume timestamp for a given song key (if within 24 hours).
  Future<Duration?> getSongResumePosition(String songKey) async {
    final db = await _getDb();
    if (db == null) return null;
    try {
      final rows = await db.query(
        'song_resume_positions',
        where: 'song_key = ?',
        whereArgs: [songKey],
        limit: 1,
      );
      if (rows.isEmpty) return null;
      final row = rows.first;
      final updatedAt = (row['updated_at'] as int?) ?? 0;
      if (DateTime.now().millisecondsSinceEpoch - updatedAt >
          const Duration(hours: 24).inMilliseconds) {
        return null;
      }
      final posMs = (row['position_ms'] as int?) ?? 0;
      return posMs > 0 ? Duration(milliseconds: posMs) : null;
    } catch (e) {
      debugPrint('PlaybackDbService getSongResumePosition error: $e');
      return null;
    }
  }

  /// Clears a song's temporary resume position once the track has genuinely completed.
  Future<void> clearSongResumePosition(String songKey) async {
    final db = await _getDb();
    if (db == null) return;
    try {
      await db.delete(
        'song_resume_positions',
        where: 'song_key = ?',
        whereArgs: [songKey],
      );
    } catch (e) {
      debugPrint('PlaybackDbService clearSongResumePosition error: $e');
    }
  }

  /// Clears the active checkpoint when user explicitly closes the player.
  Future<void> clearCheckpoint() async {
    final db = await _getDb();
    if (db == null) return;
    try {
      await db.delete('playback_checkpoint', where: 'id = 1');
    } catch (e) {
      debugPrint('PlaybackDbService clearCheckpoint error: $e');
    }
  }
}
