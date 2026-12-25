package app.musefit

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.musefit.core.EncodePlan
import app.musefit.core.Planner
import app.musefit.core.Segment
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** 端末のハードウェアエンコーダーで H.264 / AAC の MP4 を作る。 */
@OptIn(UnstableApi::class)
class Encoder(private val context: Context) {

    /** 上限を超えたらビットレートを下げて作り直す。 */
    suspend fun encode(
        uri: Uri,
        plan: EncodePlan,
        segment: Segment,
        limitBytes: Long,
        file: File,
        onProgress: (Float) -> Unit,
    ) {
        var bitrate = plan.videoBitrate
        repeat(MAX_ATTEMPTS) {
            onProgress(0f)
            export(uri, plan, segment, bitrate, file, onProgress)
            if (file.length() <= limitBytes) return
            bitrate = Planner.retryBitrate(bitrate, file.length(), limitBytes) ?: throw tooLarge()
        }
        throw tooLarge()
    }

    private fun tooLarge() =
        IOException("この端末では上限サイズまで小さくできませんでした。最低画質を下げるか「おまかせ」を使ってください。")

    // Transformer は Looper を持つ1つのスレッドから操作する必要がある。
    private suspend fun export(
        uri: Uri,
        plan: EncodePlan,
        segment: Segment,
        bitrate: Int,
        file: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.Main) {
        coroutineScope {
            val encoders = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                .apply {
                    if (plan.audioBitrate > 0) {
                        setRequestedAudioEncoderSettings(
                            AudioEncoderSettings.Builder().setBitrate(plan.audioBitrate).build(),
                        )
                    }
                }
                .build()
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoders)
                .setMaxDelayBetweenMuxerSamplesMs(STALL_TIMEOUT_MS)
                .build()
            val poller = launch {
                val holder = ProgressHolder()
                while (isActive) {
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress / 100f)
                    }
                    delay(300)
                }
            }
            try {
                suspendCancellableCoroutine { continuation ->
                    transformer.addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("変換に失敗しました(${exportException.errorCodeName})", exportException),
                                )
                            }
                        }
                    })
                    transformer.start(composition(uri, plan, segment), file.path)
                }
            } finally {
                poller.cancel()
                transformer.cancel()
            }
        }
    }

    private fun composition(uri: Uri, plan: EncodePlan, segment: Segment): Composition {
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(segment.startMs)
            .setEndPositionMs(segment.endMs)
            .build()
        val resize = Presentation.createForWidthAndHeight(
            plan.outputWidth, plan.outputHeight, Presentation.LAYOUT_SCALE_TO_FIT,
        )
        val item = EditedMediaItem.Builder(MediaItem.Builder().setUri(uri).setClippingConfiguration(clip).build())
            .setEffects(Effects(emptyList(), listOf(FrameDropEffect.createDefaultFrameDropEffect(MAX_FPS), resize)))
            .build()
        // HDR のままだと H.264 にできず色も崩れるため、SDR に変換する。
        return Composition.Builder(EditedMediaItemSequence.Builder(item).build())
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    private companion object {
        const val MAX_ATTEMPTS = 4

        /** 既定の25秒では、遅い端末で正常な変換まで打ち切られることがある。 */
        const val STALL_TIMEOUT_MS = 120_000L

        /** 60fps などは 30fps に落とし、限られた容量を1コマごとの画質に回す。 */
        const val MAX_FPS = 30f
    }
}
