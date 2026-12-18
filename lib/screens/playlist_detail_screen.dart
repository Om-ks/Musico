import 'dart:async';
import 'package:cached_network_image/cached_network_image.dart';
import 'package:flutter/material.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:provider/provider.dart';
import 'package:share_plus/share_plus.dart';
import '../models/music_playlist.dart';
import '../models/song.dart';
import '../providers/player_provider.dart';
import '../providers/account_provider.dart';
import '../services/api_service.dart';
import '../services/storage_service.dart';
import '../services/youtube_account_service.dart';
import '../widgets/mini_player.dart';
import '../widgets/song_context_menu.dart';
import '../widgets/song_tile.dart';
import '../widgets/add_to_playlist_sheet.dart';

// RemotePlaylistScreen displays the songs contained inside a remote playlist (such as YouTube Music).
// Includes inline "Suggested Songs" below the track list AND a dedicated "Suggestions" tab.
class RemotePlaylistScreen extends StatefulWidget {
  final MusicPlaylist playlist;

  const RemotePlaylistScreen({
    super.key,
    required this.playlist,
  });

  @override
  State<RemotePlaylistScreen> createState() => _RemotePlaylistScreenState();
}

// PlaylistDetailScreen is a convenience subclass of RemotePlaylistScreen.
class PlaylistDetailScreen extends RemotePlaylistScreen {
  PlaylistDetailScreen({
    super.key,
    required String playlistId,
    required String playlistTitle,
    required String playlistOwner,
    required String thumbnailUrl,
  }) : super(
          playlist: MusicPlaylist(
            id: playlistId,
            title: playlistTitle,
            owner: playlistOwner,
            thumbnailUrl: thumbnailUrl,
            itemCount: 0,
            source: 'youtube',
          ),
        );
}

class _RemotePlaylistScreenState extends State<RemotePlaylistScreen> {
  List<Song> _songs = [];
  bool _loading = true;

  List<Song> _suggestions = [];
  bool _loadingSuggestions = false;
  int _suggestionSeed = 0;

  bool get _isLikedPlaylist =>
      widget.playlist.id == 'LM' || widget.playlist.id == 'VLLM';

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() => _loading = true);
    final account = context.read<AccountProvider>();
    List<Song> songs = [];

    final headers = await account.getAuthHeaders() ?? <String, String>{};

    if (_isLikedPlaylist) {
      await account.ready;
      final freshHeaders = await account.getAuthHeaders() ?? <String, String>{};
      try {
        songs = await YoutubeAccountService().fetchPlaylistSongs(
          freshHeaders,
          'VLLM',
          album: 'Liked Music',
        );
        if (songs.isNotEmpty && account.youtubeAuthorized) {
          account.updateLikedSongsFromDirectFetch(songs);
        }
      } catch (e) {
        debugPrint('Liked songs direct fetch failed: $e');
      }
      if (songs.isEmpty) {
        songs = account.library.likedSongs;
      }
    } else {
      try {
        songs = await YoutubeAccountService().fetchPlaylistSongs(
          headers,
          widget.playlist.id,
          album: widget.playlist.title,
        );
      } catch (e) {
        debugPrint('InnerTube playlist fetch failed: $e');
      }

      if (songs.isEmpty) {
        try {
          songs = await ApiService.getPlaylistSongs(widget.playlist);
        } catch (e) {
          debugPrint('Public playlist fetch fallback failed: $e');
        }
      }
    }

    // Ensure every song inside Daily Discover / album / playlist views has artwork.
    final fallbackCover = widget.playlist.thumbnailUrl.trim();
    songs = songs.map((s) {
      if (s.thumbnailUrl.trim().isNotEmpty) return s;
      final resolved = fallbackCover.isNotEmpty
          ? (fallbackCover.startsWith('//') ? 'https:$fallbackCover' : fallbackCover)
          : s.bestThumbnailUrl;
      return s.copyWith(thumbnailUrl: resolved);
    }).toList();

    if (!mounted) return;
    setState(() {
      _songs = songs;
      _loading = false;
    });
    unawaited(_loadSuggestions());
  }

  Future<void> _loadSuggestions({bool refresh = false}) async {
    if (_loadingSuggestions) return;
    setState(() {
      _loadingSuggestions = true;
      if (refresh) _suggestionSeed++;
    });
    try {
      final existingIds = _songs.map((s) => s.id).toSet();
      final list = await ApiService.getSuggestedSongs(
        seedSongs: _songs,
        playlistTitle: widget.playlist.title,
        excludeIds: existingIds,
        refreshSeed: _suggestionSeed,
      );
      if (!mounted) return;
      setState(() {
        _suggestions = list;
        _loadingSuggestions = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _loadingSuggestions = false);
    }
  }

  Future<void> _removeSong(Song song) async {
    setState(() {
      _songs.removeWhere((s) => s.id == song.id);
    });

    final account = context.read<AccountProvider>();
    if (account.hasLiveSession && account.youtubeAuthorized) {
      final headers = await account.getAuthHeaders();
      if (headers != null) {
        final ok = await YoutubeAccountService().removeSongFromPlaylist(
          headers,
          widget.playlist.id,
          song.id,
          song.setVideoId,
        );
        if (ok) {
          unawaited(account.refreshLibrary());
        }
      }
    }
  }

  Future<void> _addSuggestionToPlaylist(Song song) async {
    final account = context.read<AccountProvider>();
    // If user owns/signed into a normal YouTube playlist, try adding straight to it.
    if (!_isLikedPlaylist &&
        account.hasLiveSession &&
        account.youtubeAuthorized &&
        song.source == 'youtube' &&
        widget.playlist.id.isNotEmpty) {
      final headers = await account.getAuthHeaders();
      if (headers != null) {
        final ok = await YoutubeAccountService()
            .addSongToPlaylist(headers, widget.playlist.id, song.id);
        if (ok && mounted) {
          account.recordPlaylistSongAddition(widget.playlist.id, song.id);
          setState(() {
            _songs.add(song);
            _suggestions.removeWhere((s) => s.id == song.id);
          });
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text('Added "${song.title}" to ${widget.playlist.title}'),
              backgroundColor: const Color(0xFF141420),
            ),
          );
          unawaited(account.refreshLibrary());
          return;
        }
      }
    }
    if (mounted) {
      showAddToPlaylistSheet(context, song);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: const Color(0xFF0A0A0F),
      appBar: AppBar(
        title: Text(
          widget.playlist.title,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
        ),
        actions: [
          IconButton(
            icon: const Icon(Icons.share),
            tooltip: 'Share Playlist',
            onPressed: () {
              final url =
                  'https://music.youtube.com/playlist?list=${widget.playlist.id}';
              Share.share('Check out this playlist: ${widget.playlist.title}\n$url');
            },
          ),
        ],
      ),
      bottomNavigationBar: const SafeArea(child: MiniPlayer()),
      body: _loading
          ? const Center(
              child: CircularProgressIndicator(color: Color(0xFFB06EF3)),
            )
          : CustomScrollView(
              slivers: [
                SliverToBoxAdapter(child: _remoteHeader()),
                if (_songs.isEmpty)
                  const SliverToBoxAdapter(
                    child: Padding(
                      padding: EdgeInsets.symmetric(vertical: 32),
                      child: _PlaylistEmptyMessage(
                        icon: Icons.queue_music_outlined,
                        title: 'No songs loaded',
                        subtitle: 'This playlist may be unavailable right now.',
                      ),
                    ),
                  )
                else
                  SliverList(
                    delegate: SliverChildBuilderDelegate(
                      (context, index) {
                        final song = _songs[index];
                        return SongTile(
                          song: song,
                          index: index + 1,
                          onTap: () => context
                              .read<PlayerProvider>()
                              .playSong(song, playlist: _songs),
                          removeLabel: 'Remove from this playlist',
                          onRemove: () => _removeSong(song),
                        );
                      },
                      childCount: _songs.length,
                    ),
                  ),
                ..._buildSuggestionsSlivers(
                  suggestions: _suggestions,
                  loading: _loadingSuggestions,
                  onRefresh: () => _loadSuggestions(refresh: true),
                  onAdd: _addSuggestionToPlaylist,
                  emptyHint:
                      'Tap Refresh to discover similar tracks to add or queue.',
                ),
                const SliverToBoxAdapter(child: SizedBox(height: 130)),
              ],
            ),
    );
  }

  Widget _remoteHeader() {
    final cover = widget.playlist.thumbnailUrl.isNotEmpty
        ? widget.playlist.thumbnailUrl
        : (_songs.isNotEmpty ? _songs.first.bestThumbnailUrl : '');
    return Padding(
      padding: const EdgeInsets.fromLTRB(18, 12, 18, 14),
      child: Row(
        children: [
          ClipRRect(
            borderRadius: BorderRadius.circular(8),
            child: cover.isNotEmpty
                ? CachedNetworkImage(
                    imageUrl: cover,
                    width: 92,
                    height: 92,
                    fit: BoxFit.cover,
                    placeholder: (_, __) => _defaultArt(),
                    errorWidget: (_, __, ___) => _defaultArt(),
                  )
                : _defaultArt(),
          ),
          const SizedBox(width: 16),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  widget.playlist.title,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: GoogleFonts.spaceGrotesk(
                    color: Colors.white,
                    fontSize: 21,
                    fontWeight: FontWeight.w900,
                  ),
                ),
                const SizedBox(height: 6),
                Text(
                  '${widget.playlist.owner} • ${_songs.length} songs',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(color: Colors.white54, fontSize: 13),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _defaultArt() {
    return Container(
      width: 92,
      height: 92,
      color: const Color(0xFF1A1A2E),
      child: const Icon(Icons.queue_music, color: Color(0xFFB06EF3), size: 34),
    );
  }
}

// Screen that displays the tracks contained in a user-created local playlist,
// including inline Suggestions below and a separate Suggestions tab.
class LocalPlaylistScreen extends StatefulWidget {
  final String playlistName;

  const LocalPlaylistScreen({
    super.key,
    required this.playlistName,
  });

  @override
  State<LocalPlaylistScreen> createState() => _LocalPlaylistScreenState();
}

class _LocalPlaylistScreenState extends State<LocalPlaylistScreen> {
  final _storage = StorageService();
  List<Song> _songs = [];
  bool _loading = true;

  List<Song> _suggestions = [];
  bool _loadingSuggestions = false;
  int _suggestionSeed = 0;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final playlists = await _storage.getPlaylists();
    if (!mounted) return;
    setState(() {
      _songs = playlists[widget.playlistName] ?? [];
      _loading = false;
    });
    unawaited(_loadSuggestions());
  }

  Future<void> _loadSuggestions({bool refresh = false}) async {
    if (_loadingSuggestions) return;
    setState(() {
      _loadingSuggestions = true;
      if (refresh) _suggestionSeed++;
    });
    try {
      final existingIds = _songs.map((s) => s.id).toSet();
      final list = await ApiService.getSuggestedSongs(
        seedSongs: _songs,
        playlistTitle: widget.playlistName,
        excludeIds: existingIds,
        refreshSeed: _suggestionSeed,
      );
      if (!mounted) return;
      setState(() {
        _suggestions = list;
        _loadingSuggestions = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _loadingSuggestions = false);
    }
  }

  Future<void> _removeSong(Song song) async {
    await _storage.removeSongFromPlaylist(widget.playlistName, song);
    await _load();
    if (mounted) {
      final account = context.read<AccountProvider>();
      if (account.hasLiveSession &&
          account.youtubeAuthorized &&
          song.source == 'youtube') {
        final headers = await account.getAuthHeaders();
        if (headers != null) {
          final playlist = await YoutubeAccountService()
              .findPlaylistByName(headers, widget.playlistName);
          if (playlist != null) {
            await YoutubeAccountService()
                .removeSongFromPlaylist(headers, playlist.id, song.id, song.setVideoId);
            unawaited(account.refreshLibrary());
          }
        }
      }
    }
  }

  Future<void> _addSuggestion(Song song) async {
    await _storage.addSongToPlaylist(widget.playlistName, song);
    if (mounted) {
      setState(() {
        _songs = [..._songs, song];
        _suggestions.removeWhere((s) => s.id == song.id);
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('Added "${song.title}" to ${widget.playlistName}'),
          backgroundColor: const Color(0xFF141420),
          duration: const Duration(seconds: 2),
        ),
      );
      final account = context.read<AccountProvider>();
      if (account.hasLiveSession &&
          account.youtubeAuthorized &&
          song.source == 'youtube') {
        final headers = await account.getAuthHeaders();
        if (headers != null) {
          final playlist = await YoutubeAccountService()
              .ensurePlaylist(headers, widget.playlistName);
          if (playlist != null) {
            final ok = await YoutubeAccountService()
                .addSongToPlaylist(headers, playlist.id, song.id);
            if (ok) account.recordPlaylistSongAddition(playlist.id, song.id);
            unawaited(account.refreshLibrary());
          }
        }
      }
    }
  }

  void _openAddSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: const Color(0xFF111118),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(16)),
      ),
      builder: (_) => _PlaylistSongSearchSheet(
        playlistName: widget.playlistName,
        onAdded: _load,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: const Color(0xFF0A0A0F),
      appBar: AppBar(
        title: Text(
          widget.playlistName,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
        ),
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: _openAddSheet,
        backgroundColor: const Color(0xFFB06EF3),
        icon: const Icon(Icons.playlist_add_rounded, color: Colors.white),
        label: const Text(
          'Add Songs',
          style: TextStyle(color: Colors.white, fontWeight: FontWeight.w800),
        ),
      ),
      bottomNavigationBar: const SafeArea(child: MiniPlayer()),
      body: _loading
          ? const Center(
              child: CircularProgressIndicator(color: Color(0xFFB06EF3)),
            )
          : CustomScrollView(
              slivers: [
                if (_songs.isEmpty)
                  const SliverToBoxAdapter(
                    child: Padding(
                      padding: EdgeInsets.symmetric(vertical: 28),
                      child: _PlaylistEmptyMessage(
                        icon: Icons.playlist_add_rounded,
                        title: 'No songs yet',
                        subtitle:
                            'Use Add Songs or tap + on Suggested songs below.',
                      ),
                    ),
                  )
                else
                  SliverList(
                    delegate: SliverChildBuilderDelegate(
                      (context, index) {
                        final song = _songs[index];
                        return SongTile(
                          song: song,
                          index: index + 1,
                          onTap: () => context
                              .read<PlayerProvider>()
                              .playSong(song, playlist: _songs),
                          removeLabel: 'Remove from this playlist',
                          onRemove: () => _removeSong(song),
                        );
                      },
                      childCount: _songs.length,
                    ),
                  ),
                ..._buildSuggestionsSlivers(
                  suggestions: _suggestions,
                  loading: _loadingSuggestions,
                  onRefresh: () => _loadSuggestions(refresh: true),
                  onAdd: _addSuggestion,
                  emptyHint: 'Tap Refresh to load similar song suggestions.',
                ),
                const SliverToBoxAdapter(child: SizedBox(height: 150)),
              ],
            ),
    );
  }
}

List<Widget> _buildSuggestionsSlivers({
  required List<Song> suggestions,
  required bool loading,
  required VoidCallback onRefresh,
  required ValueChanged<Song> onAdd,
  required String emptyHint,
}) {
  return [
    SliverToBoxAdapter(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 18, 12, 8),
        child: Row(
          children: [
            Container(
              width: 4,
              height: 18,
              decoration: BoxDecoration(
                gradient: const LinearGradient(
                  colors: [Color(0xFFBB77FF), Color(0xFF6EF3E9)],
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                ),
                borderRadius: BorderRadius.circular(2),
              ),
            ),
            const SizedBox(width: 10),
            const Expanded(
              child: Text(
                'Suggested Songs',
                style: TextStyle(
                  color: Colors.white,
                  fontSize: 17,
                  fontWeight: FontWeight.w800,
                ),
              ),
            ),
            TextButton.icon(
              onPressed: loading ? null : onRefresh,
              icon: loading
                  ? const SizedBox(
                      width: 14,
                      height: 14,
                      child: CircularProgressIndicator(
                        strokeWidth: 2,
                        color: Color(0xFF6EF3E9),
                      ),
                    )
                  : const Icon(
                      Icons.refresh_rounded,
                      color: Color(0xFF6EF3E9),
                      size: 18,
                    ),
              label: const Text(
                'Refresh',
                style: TextStyle(
                  color: Color(0xFF6EF3E9),
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                ),
              ),
            ),
          ],
        ),
      ),
    ),
    if (loading && suggestions.isEmpty)
      const SliverToBoxAdapter(
        child: Padding(
          padding: EdgeInsets.symmetric(vertical: 28),
          child: Center(
            child: CircularProgressIndicator(color: Color(0xFFB06EF3)),
          ),
        ),
      )
    else if (suggestions.isEmpty)
      SliverToBoxAdapter(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 20),
          child: Text(
            emptyHint,
            textAlign: TextAlign.center,
            style: const TextStyle(color: Colors.white38, fontSize: 13),
          ),
        ),
      )
    else
      SliverList(
        delegate: SliverChildBuilderDelegate(
          (context, index) {
            final song = suggestions[index];
            return SongTile(
              song: song,
              onTap: () => context
                  .read<PlayerProvider>()
                  .playSong(song, playlist: suggestions),
              trailingAction: IconButton(
                icon: const Icon(
                  Icons.add_circle_outline_rounded,
                  color: Color(0xFF6EF3E9),
                  size: 21,
                ),
                tooltip: 'Add to playlist',
                onPressed: () => onAdd(song),
                padding: const EdgeInsets.all(4),
                constraints: const BoxConstraints(),
              ),
              onMorePressed: () => showSongContextMenu(
                context,
                song,
                onAddToCurrentPlaylist: () => onAdd(song),
              ),
              onLongPress: () => showSongContextMenu(
                context,
                song,
                onAddToCurrentPlaylist: () => onAdd(song),
              ),
            );
          },
          childCount: suggestions.length,
        ),
      ),
  ];
}

// Bottom sheet widget allowing users to search songs online and add them directly to a local playlist
class _PlaylistSongSearchSheet extends StatefulWidget {
  final String playlistName;
  final VoidCallback onAdded;

  const _PlaylistSongSearchSheet({
    required this.playlistName,
    required this.onAdded,
  });

  @override
  State<_PlaylistSongSearchSheet> createState() =>
      _PlaylistSongSearchSheetState();
}

class _PlaylistSongSearchSheetState extends State<_PlaylistSongSearchSheet> {
  final _controller = TextEditingController();
  final _storage = StorageService();
  List<Song> _results = [];
  bool _loading = false;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _search() async {
    final query = _controller.text.trim();
    if (query.isEmpty) return;
    setState(() => _loading = true);
    final songs = await ApiService.search(query, limit: 50);
    if (!mounted) return;
    setState(() {
      _results = songs;
      _loading = false;
    });
  }

  Future<void> _add(Song song) async {
    await _storage.addSongToPlaylist(widget.playlistName, song);
    widget.onAdded();
    if (mounted) {
      final account = context.read<AccountProvider>();
      if (account.hasLiveSession &&
          account.youtubeAuthorized &&
          song.source == 'youtube') {
        final headers = await account.getAuthHeaders();
        if (headers != null) {
          final playlist = await YoutubeAccountService()
              .ensurePlaylist(headers, widget.playlistName);
          if (playlist != null) {
            final ok = await YoutubeAccountService()
                .addSongToPlaylist(headers, playlist.id, song.id);
            if (ok) {
              account.recordPlaylistSongAddition(playlist.id, song.id);
            }
            unawaited(account.refreshLibrary());
          }
        }
      }
    }
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text('Added ${song.title}'),
        backgroundColor: const Color(0xFF141420),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return SafeArea(
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          16,
          12,
          16,
          MediaQuery.of(context).viewInsets.bottom + 16,
        ),
        child: SizedBox(
          height: MediaQuery.of(context).size.height * 0.78,
          child: Column(
            children: [
              Container(
                width: 36,
                height: 4,
                decoration: BoxDecoration(
                  color: Colors.white24,
                  borderRadius: BorderRadius.circular(99),
                ),
              ),
              const SizedBox(height: 16),
              TextField(
                controller: _controller,
                autofocus: true,
                style: const TextStyle(color: Colors.white),
                decoration: InputDecoration(
                  hintText: 'Search songs to add',
                  hintStyle: const TextStyle(color: Colors.white38),
                  prefixIcon:
                      const Icon(Icons.search, color: Color(0xFFB06EF3)),
                  suffixIcon: IconButton(
                    onPressed: _search,
                    icon:
                        const Icon(Icons.arrow_forward, color: Colors.white70),
                  ),
                  filled: true,
                  fillColor: const Color(0xFF141420),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(12),
                    borderSide: BorderSide.none,
                  ),
                ),
                onSubmitted: (_) => _search(),
              ),
              const SizedBox(height: 12),
              Expanded(
                child: _loading
                    ? const Center(
                        child:
                            CircularProgressIndicator(color: Color(0xFFB06EF3)),
                      )
                    : _results.isEmpty
                        ? const _PlaylistEmptyMessage(
                            icon: Icons.search,
                            title: 'Search for songs',
                            subtitle: 'Tap a result to add it to the playlist.',
                          )
                        : ListView.builder(
                            itemCount: _results.length,
                            itemBuilder: (context, index) => SongTile(
                              song: _results[index],
                              index: index + 1,
                              onTap: () => _add(_results[index]),
                            ),
                          ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _PlaylistEmptyMessage extends StatelessWidget {
  final IconData icon;
  final String title;
  final String subtitle;

  const _PlaylistEmptyMessage({
    required this.icon,
    required this.title,
    required this.subtitle,
  });

  @override
  Widget build(BuildContext context) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, color: Colors.white24, size: 56),
            const SizedBox(height: 16),
            Text(
              title,
              textAlign: TextAlign.center,
              style: const TextStyle(
                color: Colors.white70,
                fontSize: 16,
                fontWeight: FontWeight.w800,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              subtitle,
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white38, fontSize: 13),
            ),
          ],
        ),
      ),
    );
  }
}
