import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:path_provider/path_provider.dart';

import '../models/song.dart';
import 'api_service.dart';

// Service responsible for downloading music tracks to local disk for offline playback.
// Handles stream URL discovery, network streaming, progress reporting, and file integrity checks.
class DownloadService {
  // Shared HTTP client instance used for streaming audio file chunks.
  static final http.Client _http = http.Client();
  static const MethodChannel _webPlayerChannel =
      MethodChannel('musico/web_player');
  static const MethodChannel _filesChannel =
      MethodChannel('musico/device_files');
  static const int _rangeChunkBytes = 512 * 1024;

  // Downloads a song to the device's local documents folder.
  // On Android YouTube tracks, first extracts the Chromium-signed BotGuard audio URL
  // (just like web extractors) and downloads cleanly in chunks, then falls back to ApiService.
  Future<String> downloadSong(
    Song song, {
    ValueChanged<double>? onProgress,
  }) async {
    Object? lastError;

    // Step 1: Android Brave WebView audio stream extraction for YouTube.
    if (!kIsWeb &&
        defaultTargetPlatform == TargetPlatform.android &&
        song.source == 'youtube') {
      for (final forceRefresh in const [false, true]) {
        try {
          final path = await _downloadViaWebViewExtractor(
            song,
            forceRefresh: forceRefresh,
            onProgress: onProgress,
          );
          if (path != null) return path;
        } catch (e) {
          lastError = e;
          debugPrint(
            'WebView download (forceRefresh=$forceRefresh) failed for ${song.title}: $e',
          );
        }
      }
    }

    // Step 2: Obtain candidate stream URLs via ApiService (JioSaavn or classic extractors).
    final urls = await ApiService.getStreamUrls(song.id, song.source);
    if (urls.isEmpty) {
      throw Exception(
        lastError ?? 'No downloadable stream found for ${song.title}',
      );
    }

    // Iterate through stream candidates; the first one that successfully downloads and writes returns.
    for (final url in urls) {
      try {
        return await _downloadUrl(song, url, onProgress: onProgress);
      } catch (e) {
        lastError = e;
        debugPrint('Download candidate failed for ${song.title}: $e');
      }
    }

    // Throw error if all stream candidates failed to download.
    throw Exception(lastError ?? 'Download failed for ${song.title}');
  }

  Future<String?> _downloadViaWebViewExtractor(
    Song song, {
    required bool forceRefresh,
    ValueChanged<double>? onProgress,
  }) async {
    final raw = await _webPlayerChannel
        .invokeMethod<Map<dynamic, dynamic>>('extractAudioStream', {
      'videoId': song.id,
      'forceRefresh': forceRefresh,
    }).timeout(const Duration(seconds: 22), onTimeout: () => null);
    if (raw == null) return null;

    final url = (raw['url'] as String?) ?? '';
    if (url.isEmpty) return null;

    final mimeType = (raw['mimeType'] as String?) ?? '';
    final contentLength = (raw['contentLength'] as num?)?.toInt() ?? 0;
    final userAgent = (raw['userAgent'] as String?) ?? '';
    final cookies = (raw['cookies'] as String?) ?? '';
    final referer =
        (raw['referer'] as String?) ?? 'https://m.youtube.com/';
    final origin = (raw['origin'] as String?) ?? 'https://m.youtube.com';

    final headers = <String, String>{
      if (userAgent.isNotEmpty) 'User-Agent': userAgent,
      'Referer': referer,
      'Origin': origin,
      if (cookies.isNotEmpty) 'Cookie': cookies,
      'Accept': '*/*',
    };

    String? downloadedPath;
    if (contentLength > 0 && url.toLowerCase().contains('googlevideo.com')) {
      try {
        downloadedPath = await _downloadYoutubeRangeChunked(
          song,
          url,
          contentLength: contentLength,
          mimeType: mimeType,
          headers: headers,
          onProgress: onProgress,
        );
      } catch (e) {
        debugPrint('Range-chunked download failed, trying full stream GET: $e');
      }
    }

    downloadedPath ??= await _downloadUrl(
      song,
      url,
      mimeType: mimeType,
      extraHeaders: headers,
      onProgress: onProgress,
    );

    if (downloadedPath.toLowerCase().endsWith('.mp4')) {
      try {
        final remuxed = await _filesChannel.invokeMethod<String>(
          'remuxToM4a',
          {'sourcePath': downloadedPath},
        );
        if (remuxed != null && remuxed.isNotEmpty) {
          downloadedPath = remuxed;
        }
      } catch (e) {
        debugPrint('Remux to M4A skipped: $e');
      }
    }

    return downloadedPath;
  }

  Future<String> _downloadYoutubeRangeChunked(
    Song song,
    String baseUrl, {
    required int contentLength,
    required String mimeType,
    required Map<String, String> headers,
    ValueChanged<double>? onProgress,
  }) async {
    final directory = await _downloadDirectory();
    final extension = _extensionFor(song.source, baseUrl, mimeType: mimeType);
    final file = File(
      '${directory.path}${Platform.pathSeparator}${_safeFileName(song)}$extension',
    );
    final temp = File('${file.path}.part');
    final isProgressive = mimeType.toLowerCase().contains('video/mp4') ||
        baseUrl.toLowerCase().contains('itag=18');

    // If clean final M4A already exists on disk, reuse immediately.
    final m4aExisting = File(
      '${directory.path}${Platform.pathSeparator}${_safeFileName(song)}.m4a',
    );
    if (await m4aExisting.exists() && await m4aExisting.length() > 1024) {
      onProgress?.call(1.0);
      return m4aExisting.path;
    }

    if (await file.exists() && await file.length() > 1024) {
      onProgress?.call(1.0);
      return file.path;
    }
    if (await temp.exists()) await temp.delete();

    final sink = temp.openWrite();
    var receivedBytes = 0;
    final sep = baseUrl.contains('?') ? '&' : '?';

    try {
      while (receivedBytes < contentLength) {
        final end = (receivedBytes + _rangeChunkBytes - 1 < contentLength - 1)
            ? receivedBytes + _rangeChunkBytes - 1
            : contentLength - 1;
        final chunkUrl = isProgressive
            ? baseUrl
            : '$baseUrl${sep}range=$receivedBytes-$end';

        List<int>? chunkBytes;
        Object? chunkErr;
        for (var attempt = 0; attempt < 2; attempt++) {
          try {
            final req = http.Request('GET', Uri.parse(chunkUrl));
            req.headers.addAll(headers);
            if (isProgressive) {
              req.headers['Range'] = 'bytes=$receivedBytes-$end';
            }
            final resp = await _http.send(req).timeout(
                  const Duration(seconds: 20),
                );
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
              throw HttpException(
                'HTTP ${resp.statusCode}',
                uri: Uri.parse(chunkUrl),
              );
            }
            final bytes = await resp.stream.toBytes().timeout(
                  const Duration(seconds: 25),
                );
            if (bytes.isEmpty) {
              throw const HttpException('Empty chunk body');
            }
            // Handle YouTube alr=yes plain-text redirect payloads.
            if (bytes.length < 2048 && receivedBytes == 0) {
              final text = String.fromCharCodes(bytes).trim();
              if (text.startsWith('https://')) {
                throw HttpException('ALR_REDIRECT:$text');
              }
            }
            chunkBytes = bytes;
            break;
          } catch (e) {
            chunkErr = e;
            if (e is HttpException &&
                (e.message.contains('403') ||
                    e.message.startsWith('ALR_REDIRECT:'))) {
              break;
            }
          }
        }

        if (chunkBytes == null) {
          throw Exception(chunkErr ?? 'Chunk download aborted');
        }

        sink.add(chunkBytes);
        receivedBytes += chunkBytes.length;
        onProgress?.call(
          (receivedBytes / contentLength).clamp(0.0, 1.0).toDouble(),
        );
      }
    } catch (e) {
      await sink.close();
      if (await temp.exists()) await temp.delete();
      if (e is HttpException && e.message.startsWith('ALR_REDIRECT:')) {
        final redirectUrl = e.message.substring('ALR_REDIRECT:'.length);
        return _downloadUrl(
          song,
          redirectUrl,
          mimeType: mimeType,
          extraHeaders: headers,
          onProgress: onProgress,
        );
      }
      rethrow;
    }

    await sink.close();
    if (await temp.length() <= 1024) {
      await temp.delete();
      throw const HttpException('Downloaded file is empty');
    }

    if (await file.exists()) await file.delete();
    await temp.rename(file.path);
    onProgress?.call(1.0);
    return file.path;
  }

  // Internal worker that streams audio bytes from a single URL into a temporary file (.part),
  // then renames it upon completion to prevent incomplete/corrupt files.
  Future<String> _downloadUrl(
    Song song,
    String url, {
    String mimeType = '',
    Map<String, String>? extraHeaders,
    ValueChanged<double>? onProgress,
    int redirectsLeft = 2,
  }) async {
    final directory = await _downloadDirectory();
    final extension = _extensionFor(song.source, url, mimeType: mimeType);
    // Destination final audio file.
    final file = File(
      '${directory.path}${Platform.pathSeparator}${_safeFileName(song)}$extension',
    );
    // Temporary file used while download is in progress.
    final temp = File('${file.path}.part');

    // If already downloaded and exists, report 100% and return the existing file path.
    if (await file.exists() && await file.length() > 1024) {
      onProgress?.call(1.0);
      return file.path;
    }

    // Clean up any stale partial downloads.
    if (await temp.exists()) await temp.delete();

    // Prepare HTTP GET request with standard mobile browser headers to avoid blocking.
    final request = http.Request('GET', Uri.parse(url));
    request.headers.addAll({
      'User-Agent':
          'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36',
      'Accept': '*/*',
      ...?ApiService.streamHeaders(song.source, song.id),
      ...?extraHeaders,
    });

    // Dispatch request with a 24-second network timeout.
    final response = await _http.send(request).timeout(
          const Duration(seconds: 24),
        );
    // Ensure HTTP status is in the 2xx success range.
    if (response.statusCode < 200 || response.statusCode >= 300) {
      throw HttpException('HTTP ${response.statusCode}', uri: Uri.parse(url));
    }

    // Read total expected content length for progress calculation.
    final totalBytes = response.contentLength ?? 0;
    var receivedBytes = 0;
    final headerProbe = <int>[];
    final sink = temp.openWrite();

    try {
      // Stream incoming bytes to the temporary file chunk by chunk.
      await for (final chunk in response.stream) {
        receivedBytes += chunk.length;
        if (headerProbe.length < 2048) {
          headerProbe.addAll(chunk.take(2048 - headerProbe.length));
        }
        sink.add(chunk);
        // Calculate and emit fractional progress (0.0 to 1.0).
        if (totalBytes > 0) {
          onProgress?.call(
            (receivedBytes / totalBytes).clamp(0.0, 1.0).toDouble(),
          );
        }
      }
    } finally {
      // Always flush and close the file sink when streaming finishes or throws.
      await sink.close();
    }

    if (receivedBytes <= 2048 && redirectsLeft > 0) {
      final probeText = String.fromCharCodes(headerProbe).trim();
      if (probeText.startsWith('https://')) {
        await temp.delete();
        return _downloadUrl(
          song,
          probeText,
          mimeType: mimeType,
          extraHeaders: extraHeaders,
          onProgress: onProgress,
          redirectsLeft: redirectsLeft - 1,
        );
      }
    }

    if (await temp.length() <= 1024) {
      await temp.delete();
      throw const HttpException('Downloaded stream was empty');
    }

    // Atomically move the completed temp file to the final destination path.
    if (await file.exists()) await file.delete();
    await temp.rename(file.path);
    onProgress?.call(1.0);
    return file.path;
  }

  // Locates or creates the dedicated 'musico_downloads' folder inside the app's documents directory.
  Future<Directory> _downloadDirectory() async {
    final documents = await getApplicationDocumentsDirectory();
    final directory = Directory(
      '${documents.path}${Platform.pathSeparator}musico_downloads',
    );
    if (!await directory.exists()) await directory.create(recursive: true);
    return directory;
  }

  // Determines the appropriate audio file extension (.webm, .mp3, .mp4, or .m4a) based on the MIME, URL, and source.
  String _extensionFor(String source, String url, {String mimeType = ''}) {
    final lowerMime = mimeType.toLowerCase();
    final lowerUrl = url.toLowerCase();
    if (lowerMime.contains('webm') ||
        lowerUrl.contains('.webm') ||
        lowerUrl.contains('mime=audio/webm') ||
        lowerUrl.contains('mime=audio%2fwebm')) {
      return '.webm';
    }
    if (lowerMime.contains('video/mp4') || lowerUrl.contains('itag=18')) {
      return '.mp4';
    }
    if (lowerMime.contains('mpeg') ||
        lowerMime.contains('mp3') ||
        lowerUrl.contains('.mp3') ||
        source == 'saavn') {
      return '.mp3';
    }
    return '.m4a';
  }

  // Sanitizes track metadata into a legal, cross-platform file name by stripping illegal characters
  // (such as slashes, colons, question marks) and truncating length.
  String _safeFileName(Song song) {
    final raw = '${song.source}_${song.id}_${song.title}_${song.artist}';
    final cleaned = raw
        .replaceAll(RegExp(r'[<>:"/\\|?*\x00-\x1F]'), '_')
        .replaceAll(RegExp(r'\s+'), '_')
        .replaceAll(RegExp(r'_+'), '_');
    return cleaned.length > 120 ? cleaned.substring(0, 120) : cleaned;
  }
}
