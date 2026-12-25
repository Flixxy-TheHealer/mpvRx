/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.ui.player.controls.components.sheets

import android.app.Activity
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.gyrolet.mpvrx.BuildConfig
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.lyrics.Lyrics
import app.gyrolet.mpvrx.ui.player.PlayerViewModel
import app.gyrolet.mpvrx.utils.media.LyricsExporter
import kotlinx.coroutines.launch

private data class PendingLyricsEmbed(
  val mediaPath: String?,
  val lyrics: Lyrics,
  val audioUri: Uri,
)

/**
 * Shared single-file lyrics embed launcher.
 * - On Play Store builds, uses MediaStore write consent + safe cache-file swap via a local
 *   ActivityResultLauncher so it works in both PlayerActivity and MainActivity, then refreshes
 *   the track's lyrics cache after success.
 * - On all other builds, runs the existing direct LyricsExporter.embedInAudioFile() path untouched.
 */
@Composable
internal fun rememberLyricsEmbedAction(
  viewModel: PlayerViewModel,
): (mediaPath: String?, lyrics: Lyrics) -> Unit {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  if (!BuildConfig.IS_PLAY_STORE_BUILD) {
    return remember(context, scope) {
      { mediaPath, lyrics ->
        scope.launch {
          LyricsExporter
            .embedInAudioFile(context, mediaPath, lyrics)
            .onSuccess { summary ->
              Toast
                .makeText(
                  context,
                  context.getString(R.string.lyrics_embed_success, summary),
                  Toast.LENGTH_SHORT,
                ).show()
            }.onFailure { error ->
              Toast
                .makeText(
                  context,
                  context.getString(R.string.lyrics_embed_failed, error.message ?: "error"),
                  Toast.LENGTH_SHORT,
                ).show()
            }
        }
      }
    }
  }

  var pendingEmbed by remember { mutableStateOf<PendingLyricsEmbed?>(null) }

  fun handleEmbedResult(result: LyricsExporter.EmbedResult, mediaPath: String?, lyrics: Lyrics, onConsentNeeded: ((LyricsExporter.EmbedResult.NeedsWriteConsent) -> Unit)? = null) {
    when (result) {
      is LyricsExporter.EmbedResult.Success -> {
        viewModel.loadLyricsForCurrentTrack(forceRefresh = true)
        Toast
          .makeText(
            context,
            context.getString(R.string.lyrics_embed_success, result.summary),
            Toast.LENGTH_SHORT,
          ).show()
      }

      is LyricsExporter.EmbedResult.NeedsWriteConsent -> {
        onConsentNeeded?.invoke(result)
          ?: Toast
            .makeText(
              context,
              context.getString(R.string.lyrics_embed_denied),
              Toast.LENGTH_SHORT,
            ).show()
      }

      is LyricsExporter.EmbedResult.Failure -> {
        Toast
          .makeText(
            context,
            context.getString(R.string.lyrics_embed_failed, result.error.message ?: "error"),
            Toast.LENGTH_SHORT,
          ).show()
      }
    }
  }

  val writeConsentLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { activityResult ->
      val pending = pendingEmbed
      pendingEmbed = null
      if (activityResult.resultCode != Activity.RESULT_OK || pending == null) {
        Toast
          .makeText(
            context,
            context.getString(R.string.lyrics_embed_denied),
            Toast.LENGTH_SHORT,
          ).show()
        return@rememberLauncherForActivityResult
      }
      scope.launch {
        val retryResult =
          LyricsExporter.embedInAudioFileScoped(
            context = context,
            mediaPath = pending.mediaPath,
            lyrics = pending.lyrics,
            preAuthorizedUri = pending.audioUri,
          )
        handleEmbedResult(retryResult, pending.mediaPath, pending.lyrics)
      }
    }

  return remember(context, scope, viewModel) {
    { mediaPath, lyrics ->
      scope.launch {
        val result =
          LyricsExporter.embedInAudioFileScoped(
            context = context,
            mediaPath = mediaPath,
            lyrics = lyrics,
          )
        handleEmbedResult(
          result = result,
          mediaPath = mediaPath,
          lyrics = lyrics,
          onConsentNeeded = { consent ->
            pendingEmbed = PendingLyricsEmbed(mediaPath, lyrics, consent.audioUri)
            runCatching {
              writeConsentLauncher.launch(IntentSenderRequest.Builder(consent.intentSender).build())
            }.onFailure { error ->
              pendingEmbed = null
              Toast
                .makeText(
                  context,
                  context.getString(R.string.lyrics_embed_failed, error.message ?: "error"),
                  Toast.LENGTH_SHORT,
                ).show()
            }
          },
        )
      }
    }
  }
}
