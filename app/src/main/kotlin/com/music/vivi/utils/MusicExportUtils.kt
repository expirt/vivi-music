/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.utils

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.music.vivi.db.MusicDatabase
import com.music.vivi.db.entities.LyricsEntity
import com.music.vivi.db.entities.Song
import com.music.vivi.di.LyricsHelperEntryPoint
import com.music.vivi.models.toMediaMetadata
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

object MusicExportUtils {

    /**
     * Inspects binary header of cached audio file to determine accurate extension and MIME type.
     */
    fun detectAudioFormat(
        firstFile: File?,
        formatMimeType: String?,
        formatCodecs: String?,
    ): Pair<String, String> {
        if (firstFile != null && firstFile.exists()) {
            try {
                firstFile.inputStream().use { input ->
                    val header = ByteArray(16)
                    val read = input.read(header)
                    if (read >= 4) {
                        // Check ID3 tag for MP3
                        if (header[0] == 'I'.code.toByte() &&
                            header[1] == 'D'.code.toByte() &&
                            header[2] == '3'.code.toByte()
                        ) {
                            return Pair("mp3", "audio/mpeg")
                        }
                        // Check MP3 sync word (0xFF with high bits of byte 1 set)
                        if ((header[0].toInt() and 0xFF) == 0xFF &&
                            (header[1].toInt() and 0xE0) == 0xE0
                        ) {
                            return Pair("mp3", "audio/mpeg")
                        }
                        // Check FLAC ('fLaC')
                        if (header[0] == 'f'.code.toByte() &&
                            header[1] == 'L'.code.toByte() &&
                            header[2] == 'a'.code.toByte() &&
                            header[3] == 'C'.code.toByte()
                        ) {
                            return Pair("flac", "audio/flac")
                        }
                        // Check OGG / OPUS ('OggS')
                        if (header[0] == 'O'.code.toByte() &&
                            header[1] == 'g'.code.toByte() &&
                            header[2] == 'g'.code.toByte() &&
                            header[3] == 'S'.code.toByte()
                        ) {
                            return Pair("opus", "audio/ogg")
                        }
                        // Check WebM / EBML container (0x1A 0x45 0xDF 0xA3)
                        if (header[0] == 0x1A.toByte() &&
                            header[1] == 0x45.toByte() &&
                            header[2] == 0xDF.toByte() &&
                            header[3] == 0xA3.toByte()
                        ) {
                            return Pair("opus", "audio/webm")
                        }
                        // Check MP4 / M4A (contains 'ftyp' at offset 4)
                        if (read >= 8 &&
                            header[4] == 'f'.code.toByte() &&
                            header[5] == 't'.code.toByte() &&
                            header[6] == 'y'.code.toByte() &&
                            header[7] == 'p'.code.toByte()
                        ) {
                            return Pair("m4a", "audio/mp4")
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.tag("MusicExport").e(e, "Error reading file header for format detection")
            }
        }

        val mime = formatMimeType?.lowercase().orEmpty()
        val codecs = formatCodecs?.lowercase().orEmpty()
        return when {
            mime.contains("mpeg") || mime.contains("mp3") -> Pair("mp3", "audio/mpeg")
            mime.contains("webm") || codecs.contains("opus") -> Pair("opus", "audio/ogg")
            mime.contains("flac") -> Pair("flac", "audio/flac")
            mime.contains("ogg") -> Pair("ogg", "audio/ogg")
            mime.contains("mp4") || mime.contains("m4a") -> Pair("m4a", "audio/mp4")
            else -> Pair("mp3", "audio/mpeg")
        }
    }

    /**
     * Downloads/loads thumbnail image bytes from cache or network.
     */
    private suspend fun fetchThumbnailBytes(context: Context, thumbnailUrl: String?): ByteArray? {
        if (thumbnailUrl.isNullOrBlank()) return null
        return withContext(Dispatchers.IO) {
            try {
                val request = ImageRequest.Builder(context)
                    .data(thumbnailUrl)
                    .allowHardware(false)
                    .build()
                val result = SingletonImageLoader.get(context).execute(request)
                if (result is SuccessResult) {
                    val bitmap = result.image.toBitmap()
                    val baos = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                    baos.toByteArray()
                } else {
                    null
                }
            } catch (e: Exception) {
                Timber.tag("MusicExport").w(e, "Failed to load thumbnail bytes from $thumbnailUrl")
                null
            }
        }
    }

    /**
     * Retrieves lyrics from database or attempts to fetch them via LyricsHelper.
     */
    private suspend fun resolveLyrics(
        context: Context,
        songId: String,
        song: Song,
        database: MusicDatabase?,
    ): String? {
        // 1. Check database first
        val dbLyrics = database?.lyrics(songId)?.firstOrNull()?.lyrics
        if (!dbLyrics.isNullOrBlank() && dbLyrics != LyricsEntity.LYRICS_NOT_FOUND) {
            return dbLyrics
        }

        // 2. Try fetching from lyrics providers via LyricsHelperEntryPoint
        return try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context.applicationContext,
                LyricsHelperEntryPoint::class.java,
            )
            val lyricsHelper = entryPoint.lyricsHelper()
            val mediaMetadata = song.toMediaMetadata()
            val fetched = lyricsHelper.getLyrics(mediaMetadata)
            if (fetched.lyrics.isNotBlank() && fetched.lyrics != LyricsEntity.LYRICS_NOT_FOUND) {
                database?.upsert(LyricsEntity(songId, fetched.lyrics, fetched.provider))
                fetched.lyrics
            } else {
                null
            }
        } catch (e: Exception) {
            Timber.tag("MusicExport").w(e, "Failed to resolve lyrics for export of $songId")
            null
        }
    }

    /**
     * Exports a downloaded song from ExoPlayer SimpleCache to /storage/emulated/0/Music/
     * along with companion lyrics (.lrc), cover art (.jpg), and embedded ID3 tags for MP3.
     */
    suspend fun exportDownloadedSong(
        context: Context,
        songId: String,
        song: Song,
        downloadCache: SimpleCache,
        database: MusicDatabase? = null,
    ): Result<Uri> {
        val spans = downloadCache.getCachedSpans(songId)
            .filter { it.isCached && it.file != null && it.file?.exists() == true }
            .sortedBy { it.position }

        if (spans.isEmpty()) {
            return Result.failure(IOException("No cached spans available on disk for song: $songId"))
        }

        val (extension, mimeType) = detectAudioFormat(
            firstFile = spans.firstOrNull()?.file,
            formatMimeType = song.format?.mimeType,
            formatCodecs = song.format?.codecs,
        )

        val title = song.song.title.trim()
        val artist = song.artists.joinToString(", ") { it.name }.trim().takeIf { it.isNotEmpty() }
        val album = song.album?.title?.trim()?.takeIf { it.isNotEmpty() }

        val rawName = if (artist != null) "$artist - $title" else title
        val sanitizedBaseName = rawName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
        val fileName = "$sanitizedBaseName.$extension"

        // Fetch lyrics and thumbnail for embedding & companion files
        val lyricsText = resolveLyrics(context, songId, song, database)
        val thumbnailBytes = fetchThumbnailBytes(context, song.song.thumbnailUrl)

        val id3TagBytes = if (extension == "mp3") {
            Id3TagWriter.createId3v2Tag(
                title = title,
                artist = artist,
                album = album,
                lyrics = lyricsText,
                artworkBytes = thumbnailBytes,
            )
        } else {
            null
        }

        // Export companion files (.lrc and .jpg)
        if (!lyricsText.isNullOrBlank()) {
            exportLyricsFile(context, sanitizedBaseName, lyricsText)
        }
        if (thumbnailBytes != null && thumbnailBytes.isNotEmpty()) {
            exportThumbnailFile(context, sanitizedBaseName, thumbnailBytes)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val projection = arrayOf(MediaStore.Audio.Media._ID)
                val selection = "${MediaStore.Audio.Media.DISPLAY_NAME} = ? AND ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf(fileName, "Music%")

                resolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val existingId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID))
                        val existingUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, existingId)
                        resolver.openOutputStream(existingUri, "wt")?.use { out ->
                            writeAudioSpansWithId3(out, spans, id3TagBytes)
                        }
                        triggerMediaScan(context, fileName, mimeType)
                        return Result.success(existingUri)
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Audio.Media.TITLE, title)
                    artist?.let { put(MediaStore.Audio.Media.ARTIST, it) }
                    album?.let { put(MediaStore.Audio.Media.ALBUM, it) }
                    put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }

                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Failed to insert MediaStore audio record for $fileName")

                resolver.openOutputStream(uri)?.use { out ->
                    writeAudioSpansWithId3(out, spans, id3TagBytes)
                } ?: throw IOException("Failed to open output stream for MediaStore uri: $uri")

                val complete = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                resolver.update(uri, complete, null, null)
                triggerMediaScan(context, fileName, mimeType)
                return Result.success(uri)
            } else {
                return writeDirectFile(context, fileName, mimeType, spans, id3TagBytes)
            }
        } catch (e: Exception) {
            Timber.tag("MusicExport").w(e, "MediaStore export failed for $fileName, attempting direct file write")
            return writeDirectFile(context, fileName, mimeType, spans, id3TagBytes)
        }
    }

    private fun writeAudioSpansWithId3(
        out: OutputStream,
        spans: List<CacheSpan>,
        id3Tag: ByteArray?,
    ) {
        if (id3Tag != null && id3Tag.isNotEmpty()) {
            out.write(id3Tag)
        }

        spans.forEachIndexed { index, span ->
            span.file?.inputStream()?.use { rawInput ->
                if (index == 0 && id3Tag != null && id3Tag.isNotEmpty()) {
                    val bis = BufferedInputStream(rawInput)
                    bis.mark(10)
                    val header = ByteArray(10)
                    val read = bis.read(header)
                    if (read >= 10 &&
                        header[0] == 'I'.code.toByte() &&
                        header[1] == 'D'.code.toByte() &&
                        header[2] == '3'.code.toByte()
                    ) {
                        val oldTagSize = ((header[6].toInt() and 0x7F) shl 21) or
                                ((header[7].toInt() and 0x7F) shl 14) or
                                ((header[8].toInt() and 0x7F) shl 7) or
                                (header[9].toInt() and 0x7F)
                        val toSkip = oldTagSize.toLong()
                        var skipped = 0L
                        while (skipped < toSkip) {
                            val s = bis.skip(toSkip - skipped)
                            if (s <= 0) break
                            skipped += s
                        }
                    } else {
                        bis.reset()
                    }
                    bis.copyTo(out)
                } else {
                    rawInput.copyTo(out)
                }
            }
        }
    }

    private fun writeDirectFile(
        context: Context,
        fileName: String,
        mimeType: String,
        spans: List<CacheSpan>,
        id3Tag: ByteArray?,
    ): Result<Uri> {
        return try {
            val musicDir = File("/storage/emulated/0/Music")
            if (!musicDir.exists()) {
                musicDir.mkdirs()
            }
            val targetFile = File(musicDir, fileName)
            targetFile.outputStream().use { out ->
                writeAudioSpansWithId3(out, spans, id3Tag)
            }
            triggerMediaScan(context, fileName, mimeType)
            Result.success(Uri.fromFile(targetFile))
        } catch (e: Exception) {
            Timber.tag("MusicExport").e(e, "Failed direct file write for $fileName")
            Result.failure(e)
        }
    }

    private fun exportLyricsFile(
        context: Context,
        sanitizedBaseName: String,
        lyricsText: String,
    ) {
        val fileName = "$sanitizedBaseName.lrc"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentUri = MediaStore.Files.getContentUri("external")
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf(fileName, "Music%")

                resolver.query(contentUri, projection, selection, selectionArgs, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                        val uri = ContentUris.withAppendedId(contentUri, id)
                        resolver.openOutputStream(uri, "wt")?.use { it.write(lyricsText.toByteArray(Charsets.UTF_8)) }
                        triggerMediaScan(context, fileName, "text/plain")
                        return
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(contentUri, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(lyricsText.toByteArray(Charsets.UTF_8)) }
                    val complete = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(uri, complete, null, null)
                    triggerMediaScan(context, fileName, "text/plain")
                    return
                }
            }
        } catch (e: Exception) {
            Timber.tag("MusicExport").w(e, "MediaStore lyrics export failed for $fileName, attempting direct file write")
        }

        try {
            val musicDir = File("/storage/emulated/0/Music")
            if (!musicDir.exists()) musicDir.mkdirs()
            val targetFile = File(musicDir, fileName)
            targetFile.writeText(lyricsText, Charsets.UTF_8)
            triggerMediaScan(context, fileName, "text/plain")
        } catch (e: Exception) {
            Timber.tag("MusicExport").e(e, "Failed to write direct lyrics file for $fileName")
        }
    }

    private fun exportThumbnailFile(
        context: Context,
        sanitizedBaseName: String,
        thumbnailBytes: ByteArray,
    ) {
        val fileName = "$sanitizedBaseName.jpg"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val projection = arrayOf(MediaStore.Images.Media._ID)
                val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf(fileName, "Music%")

                resolver.query(contentUri, projection, selection, selectionArgs, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                        val uri = ContentUris.withAppendedId(contentUri, id)
                        resolver.openOutputStream(uri, "wt")?.use { it.write(thumbnailBytes) }
                        triggerMediaScan(context, fileName, "image/jpeg")
                        return
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(contentUri, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(thumbnailBytes) }
                    val complete = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, complete, null, null)
                    triggerMediaScan(context, fileName, "image/jpeg")
                    return
                }
            }
        } catch (e: Exception) {
            Timber.tag("MusicExport").w(e, "MediaStore thumbnail export failed for $fileName, attempting direct file write")
        }

        try {
            val musicDir = File("/storage/emulated/0/Music")
            if (!musicDir.exists()) musicDir.mkdirs()
            val targetFile = File(musicDir, fileName)
            targetFile.writeBytes(thumbnailBytes)
            triggerMediaScan(context, fileName, "image/jpeg")
        } catch (e: Exception) {
            Timber.tag("MusicExport").e(e, "Failed to write direct thumbnail file for $fileName")
        }
    }

    private fun triggerMediaScan(context: Context, fileName: String, mimeType: String) {
        try {
            val filePath = "/storage/emulated/0/Music/$fileName"
            MediaScannerConnection.scanFile(
                context,
                arrayOf(filePath),
                arrayOf(mimeType),
                null,
            )
        } catch (e: Exception) {
            Timber.tag("MusicExport").w(e, "Failed to request media scanner for $fileName")
        }
    }

    /**
     * Exports all downloaded songs in database to /storage/emulated/0/Music/
     * Returns count of successfully exported songs.
     */
    suspend fun exportAllDownloadedSongs(
        context: Context,
        database: MusicDatabase,
        downloadCache: SimpleCache,
    ): Int {
        val downloadedSongs = database.downloadedSongsByNameAsc().firstOrNull() ?: emptyList()
        var successCount = 0
        for (song in downloadedSongs) {
            val fullSong = database.getSongById(song.id)
            if (fullSong != null) {
                val result = exportDownloadedSong(
                    context = context,
                    songId = song.id,
                    song = fullSong,
                    downloadCache = downloadCache,
                    database = database,
                )
                if (result.isSuccess) {
                    successCount++
                }
            }
        }
        return successCount
    }
}

/**
 * Lightweight pure-Kotlin generator for ID3v2.3 tags with UTF-16 text, APIC cover art, and USLT lyrics.
 */
object Id3TagWriter {

    fun createId3v2Tag(
        title: String,
        artist: String?,
        album: String?,
        lyrics: String?,
        artworkBytes: ByteArray?,
    ): ByteArray {
        val framesOut = ByteArrayOutputStream()

        if (title.isNotBlank()) {
            writeTextFrame(framesOut, "TIT2", title)
        }
        if (!artist.isNullOrBlank()) {
            writeTextFrame(framesOut, "TPE1", artist)
        }
        if (!album.isNullOrBlank()) {
            writeTextFrame(framesOut, "TALB", album)
        }
        if (!lyrics.isNullOrBlank()) {
            writeLyricsFrame(framesOut, lyrics)
        }
        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
            writePictureFrame(framesOut, artworkBytes)
        }

        val frameData = framesOut.toByteArray()
        if (frameData.isEmpty()) return ByteArray(0)

        val header = ByteArray(10)
        // 'ID3'
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        // Version 2.3.0
        header[3] = 3
        header[4] = 0
        // Flags
        header[5] = 0
        // Syncsafe integer for size
        val size = frameData.size
        header[6] = ((size shr 21) and 0x7F).toByte()
        header[7] = ((size shr 14) and 0x7F).toByte()
        header[8] = ((size shr 7) and 0x7F).toByte()
        header[9] = (size and 0x7F).toByte()

        val fullTag = ByteArrayOutputStream(10 + frameData.size)
        fullTag.write(header)
        fullTag.write(frameData)
        return fullTag.toByteArray()
    }

    private fun writeTextFrame(out: ByteArrayOutputStream, frameId: String, text: String) {
        val payload = ByteArrayOutputStream()
        payload.write(1) // UTF-16 with BOM
        payload.write(0xFF)
        payload.write(0xFE)
        payload.write(text.toByteArray(Charsets.UTF_16LE))

        val data = payload.toByteArray()
        writeFrameHeader(out, frameId, data.size)
        out.write(data)
    }

    private fun writeLyricsFrame(out: ByteArrayOutputStream, lyrics: String) {
        val payload = ByteArrayOutputStream()
        payload.write(1) // UTF-16 with BOM
        payload.write('e'.code)
        payload.write('n'.code)
        payload.write('g'.code)
        payload.write(0xFF)
        payload.write(0xFE)
        payload.write(0x00)
        payload.write(0x00)
        payload.write(0xFF)
        payload.write(0xFE)
        payload.write(lyrics.toByteArray(Charsets.UTF_16LE))

        val data = payload.toByteArray()
        writeFrameHeader(out, "USLT", data.size)
        out.write(data)
    }

    private fun writePictureFrame(out: ByteArrayOutputStream, imageBytes: ByteArray) {
        val payload = ByteArrayOutputStream()
        payload.write(0) // ISO-8859-1
        payload.write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
        payload.write(0)
        payload.write(3) // Front cover
        payload.write(0) // Empty description
        payload.write(imageBytes)

        val data = payload.toByteArray()
        writeFrameHeader(out, "APIC", data.size)
        out.write(data)
    }

    private fun writeFrameHeader(out: ByteArrayOutputStream, frameId: String, size: Int) {
        out.write(frameId.toByteArray(Charsets.US_ASCII))
        out.write((size shr 24) and 0xFF)
        out.write((size shr 16) and 0xFF)
        out.write((size shr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(0)
        out.write(0)
    }
}
