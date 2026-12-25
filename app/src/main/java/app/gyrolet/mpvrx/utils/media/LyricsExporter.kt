/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.utils.media

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.lyrics.Lyrics
import app.gyrolet.mpvrx.domain.lyrics.SyncedLine
import app.gyrolet.mpvrx.domain.lyrics.SyncedWord
import com.kyant.taglib.TagLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

object LyricsExporter {
  fun preferredExtension(lyrics: Lyrics): String {
    val hasRealWords =
      lyrics.synced.orEmpty().any { line ->
        line.words.orEmpty().any { !it.estimated && it.word.isNotBlank() } ||
          line.background?.words.orEmpty().any { !it.estimated && it.word.isNotBlank() }
      }
    return if (hasRealWords) "ttml" else "lrc"
  }

  fun serialize(
    lyrics: Lyrics,
    extension: String = preferredExtension(lyrics),
  ): String = if (extension == "ttml") toTtml(lyrics) else toLrc(lyrics)

  fun toTtml(lyrics: Lyrics): String {
    val lines = lyrics.synced.orEmpty().filter { it.line.isNotBlank() }
    val hasDuet = lines.any { it.alignEnd }
    val songwriters = lyrics.songwriters.orEmpty().filter { it.isNotBlank() }

    return buildString {
      appendLine(
        """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word">""",
      )
      appendLine("  <head>")
      appendLine("    <metadata>")
      appendLine("""      <ttm:agent type="person" xml:id="v1"/>""")
      if (hasDuet) appendLine("""      <ttm:agent type="person" xml:id="v2"/>""")
      if (songwriters.isNotEmpty()) {
        appendLine("""      <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">""")
        appendLine("        <songwriters>")
        songwriters.forEach { writer ->
          appendLine("          <songwriter>${escapeXml(writer)}</songwriter>")
        }
        appendLine("        </songwriters>")
        appendLine("      </iTunesMetadata>")
      }
      appendLine("    </metadata>")
      appendLine("  </head>")
      appendLine("  <body>")

      // Group consecutive lines with the same section into one <div>.
      var index = 0
      while (index < lines.size) {
        val section = lines[index].section?.takeIf { it.isNotBlank() }
        val group = mutableListOf<SyncedLine>()
        while (index < lines.size && lines[index].section?.takeIf { it.isNotBlank() } == section) {
          group.add(lines[index])
          index++
        }
        val divStart = formatTtmlTime(group.first().time)
        val divEnd = formatTtmlTime(group.last().endTime ?: (group.last().time + 2_000))
        val partAttr = if (section != null) """ itunes:songPart="${escapeXml(section)}"""" else ""
        appendLine("""    <div begin="$divStart" end="$divEnd"$partAttr>""")
        group.forEachIndexed { lineIdx, line ->
          val agent = if (line.alignEnd) "v2" else "v1"
          val pBegin = formatTtmlTime(line.time)
          val pEnd = formatTtmlTime(line.endTime ?: (line.time + 2_000))
          append("""      <p begin="$pBegin" end="$pEnd" itunes:key="L${lineIdx + 1}" ttm:agent="$agent">""")
          val words = line.words.orEmpty().filter { it.word.isNotBlank() }
          if (words.isNotEmpty()) {
            appendWordsAsSpans(words, line.endTime ?: (words.last().time + 600))
          } else {
            append(escapeXml(line.line))
          }
          line.background?.let { bg ->
            val bgWords = bg.words.orEmpty().filter { it.word.isNotBlank() }
            if (bgWords.isNotEmpty()) {
              append(""" <span ttm:role="x-bg">""")
              appendWordsAsSpans(bgWords, bg.endTime ?: line.endTime ?: (bgWords.last().time + 600), wrapBrackets = true)
              append("</span>")
            } else if (bg.line.isNotBlank()) {
              val bgBegin = formatTtmlTime(bg.time)
              val bgEnd = formatTtmlTime(bg.endTime ?: line.endTime ?: (bg.time + 1_500))
              append(""" <span ttm:role="x-bg"><span begin="$bgBegin" end="$bgEnd">(${escapeXml(bg.line)})</span></span>""")
            }
          }
          line.translation?.takeIf { it.isNotBlank() }?.let { trans ->
            append("""<span ttm:role="x-translation">${escapeXml(trans)}</span>""")
          }
          line.romanization?.takeIf { it.isNotBlank() }?.let { roman ->
            append("""<span ttm:role="x-roman">${escapeXml(roman)}</span>""")
          }
          appendLine("</p>")
        }
        appendLine("    </div>")
      }

      appendLine("  </body>")
      append("</tt>")
    }
  }

  private fun StringBuilder.appendWordsAsSpans(
    words: List<SyncedWord>,
    fallbackEndMs: Int,
    wrapBrackets: Boolean = false,
  ) {
    words.forEachIndexed { idx, word ->
      if (idx > 0 && word.startsNewWord) append(' ')
      val begin = formatTtmlTime(word.time)
      val nextStart = words.getOrNull(idx + 1)?.time
      val endMs =
        word.endTime?.takeIf { it > word.time }
          ?: nextStart?.takeIf { it > word.time }
          ?: fallbackEndMs.takeIf { it > word.time }
          ?: (word.time + 400)
      val end = formatTtmlTime(endMs)
      val text =
        buildString {
          if (wrapBrackets && idx == 0) append('(')
          append(word.word)
          if (wrapBrackets && idx == words.lastIndex) append(')')
        }
      append("""<span begin="$begin" end="$end">${escapeXml(text)}</span>""")
    }
  }

  fun toLrc(lyrics: Lyrics): String {
    val synced = lyrics.synced.orEmpty()
    if (synced.isNotEmpty()) {
      return synced.joinToString("\n") { line ->
        val stamp = formatLrcTime(line.time)
        val text =
          if (line.line.isBlank()) {
            ""
          } else if (line.background != null && line.background.line.isNotBlank()) {
            "${line.line} (${line.background.line})"
          } else {
            line.line
          }
        "[$stamp]$text"
      }
    }
    return lyrics.plain.orEmpty().joinToString("\n")
  }

  suspend fun saveSidecar(
    context: Context,
    mediaPath: String?,
    lyrics: Lyrics,
  ): Result<File> =
    withContext(Dispatchers.IO) {
      runCatching {
        val rawPath = mediaPath?.takeIf { it.isNotBlank() } ?: error("No local audio file path")
        val localPath = resolveLocalPath(context, rawPath)
          ?: error("Only local audio files support saving sidecar lyrics")
        val audioFile = File(localPath)
        val parentDir = audioFile.parentFile ?: error("Song folder not accessible")
        val ext = preferredExtension(lyrics)
        val targetFile = File(parentDir, "${audioFile.nameWithoutExtension}.$ext")
        val tempFile = File(parentDir, ".${audioFile.nameWithoutExtension}.$ext.tmp")
        tempFile.writeText(serialize(lyrics, ext), Charsets.UTF_8)
        if (targetFile.exists()) targetFile.delete()
        check(tempFile.renameTo(targetFile)) { "Could not save ${targetFile.name}" }
        targetFile
      }
    }

  suspend fun embedInAudioFile(
    context: Context,
    mediaPath: String?,
    lyrics: Lyrics,
  ): Result<String> =
    withContext(Dispatchers.IO) {
      runCatching {
        val rawPath = mediaPath?.takeIf { it.isNotBlank() } ?: error("No local audio file path")
        val ext = preferredExtension(lyrics)
        val payload = serialize(lyrics, ext)
        val localPath = resolveLocalPath(context, rawPath)
        val displayName = localPath?.let { File(it).name } ?: "audio file"

        val pfd =
          if (localPath != null) {
            ParcelFileDescriptor.open(File(localPath), ParcelFileDescriptor.MODE_READ_WRITE)
          } else if (rawPath.startsWith("content://", ignoreCase = true)) {
            context.contentResolver.openFileDescriptor(Uri.parse(rawPath), "rw")
              ?: error("Could not open audio file for writing")
          } else {
            error("Only local audio files support embedding lyrics")
          }

        pfd.use { descriptor ->
          // Kyant0/taglib takes ownership of the passed fd via fdopen() and closes it,
          // so Android's fdsan aborts if we pass descriptor.fd directly. Give each native
          // call its own dup'd, detached fd so ownership stays clean with no leaks.
          val existing = TagLib.getMetadata(descriptor.dup().detachFd(), readPictures = false)
          val updated = HashMap<String, Array<String>>()
          existing?.propertyMap?.forEach { (key, values) -> updated[key] = values }
          updated["LYRICS"] = arrayOf(payload)
          check(TagLib.savePropertyMap(descriptor.dup().detachFd(), updated)) {
            "TagLib could not write LYRICS tag to $displayName"
          }
        }
        "$displayName ($ext)"
      }
    }

  sealed interface EmbedResult {
    data class Success(
      val summary: String,
    ) : EmbedResult

    data class NeedsWriteConsent(
      val intentSender: IntentSender,
      val audioUri: Uri,
    ) : EmbedResult

    data class Failure(
      val error: Throwable,
    ) : EmbedResult
  }

  /**
   * Play Store-only Scoped Storage single-file embed using MediaStore write consent
   * and a safe cache-file swap so original audio files are never corrupted mid-write.
   */
  suspend fun embedInAudioFileScoped(
    context: Context,
    mediaPath: String?,
    lyrics: Lyrics,
    preAuthorizedUri: Uri? = null,
  ): EmbedResult =
    withContext(Dispatchers.IO) {
      val rawPath = mediaPath?.takeIf { it.isNotBlank() }
        ?: return@withContext EmbedResult.Failure(IllegalStateException("No local audio file path"))

      val audioUri =
        preAuthorizedUri
          ?: resolveMediaStoreAudioUri(context, rawPath)
          ?: return@withContext EmbedResult.Failure(
            IllegalStateException(context.getString(R.string.lyrics_embed_not_indexed)),
          )

      // Android 11+ (API 30+): ask MediaStore for single-file write consent before opening output stream.
      if (preAuthorizedUri == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return@withContext try {
          val intentSender =
            MediaStore.createWriteRequest(context.contentResolver, listOf(audioUri)).intentSender
          EmbedResult.NeedsWriteConsent(intentSender, audioUri)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          EmbedResult.Failure(e)
        }
      }

      val ext = preferredExtension(lyrics)
      val payload = serialize(lyrics, ext)
      val displayName = resolveDisplayName(context, audioUri, rawPath)
      val fileExtension =
        displayName.substringAfterLast('.', "").takeIf { it.isNotBlank() && it.length <= 8 }
          ?: resolveLocalPath(context, rawPath)?.let { File(it).extension.takeIf { e -> e.isNotBlank() } }
          ?: "tmp"
      val tempFile = File.createTempFile("lyrics_embed_", ".$fileExtension", context.cacheDir)

      try {
        // 1. Copy original audio file into a cache temp file preserving extension.
        val inputStream =
          context.contentResolver.openInputStream(audioUri)
            ?: error("Could not read audio file")
        inputStream.use { source ->
          tempFile.outputStream().use { destination ->
            source.copyTo(destination)
            destination.flush()
          }
        }

        // 2. Run existing TagLib wrapper on the temp file (no C++/JNI changes).
        val tagLibSaved =
          ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
            val existing = TagLib.getMetadata(descriptor.dup().detachFd(), readPictures = false)
            val updated = HashMap<String, Array<String>>()
            existing?.propertyMap?.forEach { (key, values) -> updated[key] = values }
            updated["LYRICS"] = arrayOf(payload)
            TagLib.savePropertyMap(descriptor.dup().detachFd(), updated)
          }

        // 3. Safety guard: never truncate or overwrite the original if TagLib failed or output is empty.
        check(tagLibSaved && tempFile.exists() && tempFile.length() > 0L) {
          "TagLib could not write LYRICS tag to $displayName"
        }

        // 4. Stream modified temp file back into MediaStore URI with write + truncate.
        val outputStream =
          context.contentResolver.openOutputStream(audioUri, "wt")
            ?: error("Could not open audio file for writing")
        outputStream.use { destination ->
          tempFile.inputStream().use { source ->
            source.copyTo(destination)
          }
          destination.flush()
        }

        EmbedResult.Success("$displayName ($ext)")
      } catch (e: CancellationException) {
        throw e
      } catch (e: SecurityException) {
        if (
          Build.VERSION.SDK_INT == Build.VERSION_CODES.Q &&
          e is RecoverableSecurityException &&
          preAuthorizedUri == null
        ) {
          EmbedResult.NeedsWriteConsent(e.userAction.actionIntent.intentSender, audioUri)
        } else {
          EmbedResult.Failure(e)
        }
      } catch (e: Exception) {
        EmbedResult.Failure(e)
      } finally {
        tempFile.delete()
      }
    }

  private fun resolveDisplayName(
    context: Context,
    audioUri: Uri,
    rawPath: String,
  ): String =
    runCatching {
      context.contentResolver
        .query(audioUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
          val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
        }
    }.getOrNull()
      ?.takeIf { it.isNotBlank() }
      ?: resolveLocalPath(context, rawPath)?.let { File(it).name }
      ?: "audio file"

  @Suppress("DEPRECATION")
  private fun resolveMediaStoreAudioUri(
    context: Context,
    rawPath: String,
  ): Uri? {
    if (rawPath.startsWith("content://", ignoreCase = true)) {
      val parsed = Uri.parse(rawPath)
      if (parsed.authority == MediaStore.AUTHORITY) return parsed
    }

    val localPath = resolveLocalPath(context, rawPath) ?: return null
    val collectionUris =
      buildList {
        add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          val externalVolume = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
          if (externalVolume != MediaStore.Audio.Media.EXTERNAL_CONTENT_URI) {
            add(externalVolume)
          }
        }
      }

    for (collection in collectionUris) {
      val found =
        runCatching {
          context.contentResolver
            .query(
              collection,
              arrayOf(MediaStore.Audio.Media._ID),
              "${MediaStore.Audio.Media.DATA} = ?",
              arrayOf(localPath),
              null,
            )?.use { cursor ->
              if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                if (idCol >= 0) {
                  ContentUris.withAppendedId(collection, cursor.getLong(idCol))
                } else {
                  null
                }
              } else {
                null
              }
            }
        }.getOrNull()
      if (found != null) return found
    }
    return null
  }

  private fun resolveLocalPath(
    context: Context,
    rawPath: String,
  ): String? =
    when {
      rawPath.startsWith("/") -> rawPath
      rawPath.startsWith("file://", ignoreCase = true) -> Uri.parse(rawPath).path
      rawPath.startsWith("content://", ignoreCase = true) -> {
        val uri = Uri.parse(rawPath)
        runCatching {
          context.contentResolver
            .query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { cursor ->
              val col = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
              if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
            }
        }.getOrNull()
          ?: app.gyrolet.mpvrx.utils.media.ScopedHiddenFolderScanner
            .localPathOf(uri)
      }
      else -> null
    }

  private fun formatTtmlTime(ms: Int): String {
    val safeMs = ms.coerceAtLeast(0)
    val totalSeconds = safeMs / 1000
    val millis = safeMs % 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes > 0) {
      String.format(Locale.US, "%d:%02d.%03d", minutes, seconds, millis)
    } else {
      String.format(Locale.US, "%d.%03d", seconds, millis)
    }
  }

  private fun formatLrcTime(ms: Int): String {
    val safeMs = ms.coerceAtLeast(0)
    val minutes = safeMs / 60_000
    val seconds = (safeMs % 60_000) / 1000
    val centiseconds = (safeMs % 1000) / 10
    return String.format(Locale.US, "%02d:%02d.%02d", minutes, seconds, centiseconds)
  }

  private fun escapeXml(value: String): String =
    value
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&apos;")
}
