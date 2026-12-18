import 'dart:async';

import 'package:cached_network_image/cached_network_image.dart';
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';
import 'package:share_plus/share_plus.dart';

import '../models/song.dart';
import '../providers/account_provider.dart';
import '../providers/player_provider.dart';
import '../services/storage_service.dart';
import '../services/youtube_account_service.dart';
import 'add_to_playlist_sheet.dart';

/// Displays a YouTube Music-style action sheet for any song across the app:
/// Play Next, Add to Queue, Save to Playlist, Download Offline, Download to Device
/// (normal or with effects), Like, Share, and optional Remove / Quick-Add actions.
void showSongContextMenu(
  BuildContext context,
  Song song, {
  VoidCallback? onRemove,
  String removeLabel = 'Remove from this list',
  VoidCallback? onAddToCurrentPlaylist,
  String addToCurrentPlaylistLabel = 'Add to this playlist',
}) {
  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: const Color(0xFF141420),
    shape: const RoundedRectangleBorder(
      borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
    ),
    builder: (sheetCtx) {
      return SafeArea(
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const SizedBox(height: 10),
              Container(
                width: 36,
                height: 4,
                decoration: BoxDecoration(
                  color: Colors.white24,
                  borderRadius: BorderRadius.circular(99),
                ),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 14, 16, 12),
                child: Row(
                  children: [
                    ClipRRect(
                      borderRadius: BorderRadius.circular(8),
                      child: song.bestThumbnailUrl.isNotEmpty
                          ? CachedNetworkImage(
                              imageUrl: song.bestThumbnailUrl,
                              width: 50,
                              height: 50,
                              fit: BoxFit.cover,
                              placeholder: (_, __) => _menuArtFallback(),
                              errorWidget: (_, __, ___) => _menuArtFallback(),
                            )
                          : _menuArtFallback(),
                    ),
                    const SizedBox(width: 14),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            song.title,
                            style: const TextStyle(
                              color: Colors.white,
                              fontSize: 16,
                              fontWeight: FontWeight.bold,
                            ),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                          const SizedBox(height: 3),
                          Text(
                            song.artist,
                            style: const TextStyle(
                              color: Colors.white70,
                              fontSize: 13,
                            ),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
              const Divider(color: Colors.white12, height: 1),
              ListTile(
                leading: const Icon(Icons.playlist_play_rounded, color: Colors.white),
                title: const Text('Play Next', style: TextStyle(color: Colors.white)),
                onTap: () {
                  Navigator.pop(sheetCtx);
                  context.read<PlayerProvider>().insertNext(song);
                  _snack(context, 'Playing next: ${song.title}');
                },
              ),
              ListTile(
                leading: const Icon(Icons.queue_music_rounded, color: Colors.white),
                title: const Text('Add to Queue', style: TextStyle(color: Colors.white)),
                onTap: () {
                  Navigator.pop(sheetCtx);
                  context.read<PlayerProvider>().addToQueue(song);
                  _snack(context, 'Added to queue: ${song.title}');
                },
              ),
              if (onAddToCurrentPlaylist != null)
                ListTile(
                  leading: const Icon(Icons.add_circle_outline_rounded, color: Color(0xFF6EF3E9)),
                  title: Text(
                    addToCurrentPlaylistLabel,
                    style: const TextStyle(
                      color: Color(0xFF6EF3E9),
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  onTap: () {
                    Navigator.pop(sheetCtx);
                    onAddToCurrentPlaylist();
                  },
                ),
              ListTile(
                leading: const Icon(Icons.playlist_add_rounded, color: Colors.white),
                title: const Text('Save to Playlist', style: TextStyle(color: Colors.white)),
                onTap: () {
                  Navigator.pop(sheetCtx);
                  showAddToPlaylistSheet(context, song);
                },
              ),
              FutureBuilder<bool>(
                future: StorageService().isLiked(song.id),
                builder: (_, snap) {
                  final liked = snap.data ?? false;
                  return ListTile(
                    leading: Icon(
                      liked ? Icons.favorite_rounded : Icons.favorite_border_rounded,
                      color: liked ? const Color(0xFFB06EF3) : Colors.white,
                    ),
                    title: Text(
                      liked ? 'Remove from Liked Songs' : 'Add to Liked Songs',
                      style: const TextStyle(color: Colors.white),
                    ),
                    onTap: () async {
                      Navigator.pop(sheetCtx);
                      await _toggleLikeAnySong(context, song);
                    },
                  );
                },
              ),
              Consumer<PlayerProvider>(
                builder: (_, player, __) {
                  final isDownloaded = player.isDownloaded(song);
                  final isDownloading = player.isDownloading(song);
                  return Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      ListTile(
                        leading: Icon(
                          isDownloaded
                              ? Icons.download_done_rounded
                              : Icons.download_rounded,
                          color: isDownloaded
                              ? const Color(0xFF6EF3E9)
                              : Colors.white,
                        ),
                        title: Text(
                          isDownloading
                              ? 'Downloading offline...'
                              : isDownloaded
                                  ? 'Remove Offline Copy'
                                  : 'Download for Offline',
                          style: const TextStyle(color: Colors.white),
                        ),
                        onTap: isDownloading
                            ? null
                            : () async {
                                Navigator.pop(sheetCtx);
                                if (isDownloaded) {
                                  await player.removeDownload(song);
                                  if (context.mounted) {
                                    _snack(context, 'Removed offline copy');
                                  }
                                } else {
                                  if (context.mounted) {
                                    _snack(context, 'Downloading ${song.title}...');
                                  }
                                  final ok = await player.downloadSong(song);
                                  if (context.mounted) {
                                    _snack(
                                      context,
                                      ok
                                          ? 'Downloaded ${song.title}'
                                          : 'Could not download ${song.title}',
                                    );
                                  }
                                }
                              },
                      ),
                      ListTile(
                        leading: const Icon(Icons.save_alt_rounded, color: Colors.white),
                        title: const Text(
                          'Save to Device (with/without effects)',
                          style: TextStyle(color: Colors.white),
                        ),
                        onTap: () async {
                          Navigator.pop(sheetCtx);
                          await _promptAndSaveToDevice(context, song);
                        },
                      ),
                    ],
                  );
                },
              ),
              ListTile(
                leading: const Icon(Icons.share_rounded, color: Colors.white),
                title: const Text('Share', style: TextStyle(color: Colors.white)),
                onTap: () {
                  Navigator.pop(sheetCtx);
                  final url = song.source == 'youtube'
                      ? 'https://music.youtube.com/watch?v=${song.id}'
                      : 'https://www.jiosaavn.com/search/song/${Uri.encodeComponent('${song.title} ${song.artist}')}';
                  Share.share('Listen to ${song.title} by ${song.artist}\n$url');
                },
              ),
              if (onRemove != null) ...[
                const Divider(color: Colors.white12, height: 1),
                ListTile(
                  leading: const Icon(Icons.delete_outline_rounded, color: Colors.redAccent),
                  title: Text(
                    removeLabel,
                    style: const TextStyle(
                      color: Colors.redAccent,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  onTap: () {
                    Navigator.pop(sheetCtx);
                    onRemove();
                  },
                ),
              ],
              const SizedBox(height: 8),
            ],
          ),
        ),
      );
    },
  );
}

Future<void> _toggleLikeAnySong(BuildContext context, Song song) async {
  final storage = StorageService();
  final player = context.read<PlayerProvider>();
  final account = context.read<AccountProvider>();

  if (player.currentSong?.id == song.id && player.currentSong?.source == song.source) {
    await player.toggleLike(account: account);
    if (context.mounted) {
      _snack(context, player.isLiked ? 'Added to Liked Songs' : 'Removed from Liked Songs');
    }
    return;
  }

  final wasLiked = await storage.isLiked(song.id);
  await storage.toggleLike(song);
  final newState = !wasLiked;
  account.toggleLocalLikedState(song, newState);
  if (account.isSignedIn && account.youtubeAuthorized && song.source == 'youtube') {
    final headers = await account.getAuthHeaders();
    if (headers != null) {
      unawaited(YoutubeAccountService().rateSong(headers, song.id, newState ? 'like' : 'none'));
    }
  }
  if (context.mounted) {
    _snack(context, newState ? 'Added to Liked Songs' : 'Removed from Liked Songs');
  }
}

Future<void> _promptAndSaveToDevice(BuildContext context, Song song) async {
  final player = context.read<PlayerProvider>();
  final choice = await showDialog<String>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: const Color(0xFF141420),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: Colors.white.withValues(alpha: 0.12)),
      ),
      title: const Text(
        'Save to Device Downloads',
        style: TextStyle(color: Colors.white, fontSize: 17, fontWeight: FontWeight.bold),
      ),
      content: Text(
        'Choose how to save "${song.title}":',
        style: const TextStyle(color: Colors.white70, fontSize: 14),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx),
          child: const Text('Cancel', style: TextStyle(color: Colors.white54)),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, 'normal'),
          child: const Text('Normal', style: TextStyle(color: Colors.white)),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, 'effects'),
          child: const Text(
            'With Effects',
            style: TextStyle(color: Color(0xFF6EF3E9), fontWeight: FontWeight.bold),
          ),
        ),
      ],
    ),
  );
  if (choice == null || !context.mounted) return;
  _snack(
    context,
    choice == 'effects' ? 'Exporting with effects...' : 'Saving to Downloads...',
  );
  final saved = await player.downloadToDevice(song, applyEffects: choice == 'effects');
  if (!context.mounted) return;
  _snack(
    context,
    saved != null
        ? 'Saved "${song.title}" to Downloads/Musico'
        : 'Could not save "${song.title}" to device',
  );
}

void _snack(BuildContext context, String msg) {
  if (!context.mounted) return;
  ScaffoldMessenger.of(context).showSnackBar(
    SnackBar(
      content: Text(msg),
      backgroundColor: const Color(0xFF141420),
      duration: const Duration(seconds: 2),
    ),
  );
}

Widget _menuArtFallback() {
  return Container(
    width: 50,
    height: 50,
    color: const Color(0xFF222233),
    child: const Icon(Icons.music_note, color: Color(0xFFB06EF3)),
  );
}
