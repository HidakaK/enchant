package app.musefit

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import app.musefit.core.Gop
import app.musefit.core.Limits
import app.musefit.core.Planner
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 再エンコードせず、キーフレーム境界でファイルを切り分ける。 */
class LosslessSplitter(private val context: Context) {

    class NotSplittable(message: String) : IOException(message)

    private class Source(val extractor: MediaExtractor, val video: Int, val audio: Int?)

    /** 完成したパートから順に onPart へ渡す。 */
    suspend fun split(
        uri: Uri,
        durationMs: Long,
        limits: Limits,
        workDir: File,
        onProgress: (Float) -> Unit,
        onPart: suspend (index: Int, count: Int, file: File) -> Unit,
    ) {
        val gops = scan(uri, durationMs * 1000) { onProgress(it * SCAN_SHARE) }
        val parts = Planner.planLossless(gops, limits)
            ?: throw NotSplittable("この動画は区切れる位置が少なく、無劣化では上限に収まりません。「おまかせ」を使ってください。")
        parts.forEachIndexed { index, part ->
            val file = File(workDir, "part$index.mp4")
            val start = part.first().startUs
            val end = if (index == parts.lastIndex) Long.MAX_VALUE else part.last().endUs
            copy(uri, start, end, file) { copiedUs ->
                val done = (start + copiedUs) / (durationMs * 1000f)
                onProgress(SCAN_SHARE + done.coerceIn(0f, 1f) * (1 - SCAN_SHARE))
            }
            if (file.length() > limits.maxBytes) {
                throw NotSplittable("無劣化では上限に収まりませんでした。「おまかせ」を使ってください。")
            }
            onPart(index, parts.size, file)
        }
    }

    private fun open(uri: Uri): Source {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val mimes = (0 until extractor.trackCount).map {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
            val video = mimes.indexOfFirst { it.startsWith("video/") }
            if (video < 0) throw IOException("映像が見つかりませんでした")
            val audio = mimes.indexOfFirst { it.startsWith("audio/") }.takeIf { it >= 0 }
            extractor.selectTrack(video)
            audio?.let(extractor::selectTrack)
            return Source(extractor, video, audio)
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
    }

    private suspend fun scan(uri: Uri, durationUs: Long, onProgress: (Float) -> Unit): List<Gop> {
        val source = open(uri)
        val extractor = source.extractor
        try {
            val starts = mutableListOf<Long>()
            val videoBytes = mutableListOf<Long>()
            val audio = mutableListOf<Pair<Long, Long>>()
            var samples = 0
            while (extractor.sampleTrackIndex >= 0) {
                val time = extractor.sampleTime
                val size = extractor.sampleSize + SAMPLE_OVERHEAD
                if (extractor.sampleTrackIndex == source.video) {
                    if (extractor.isSync || starts.isEmpty()) {
                        starts += time
                        videoBytes += 0L
                    }
                    videoBytes[videoBytes.lastIndex] += size
                } else {
                    audio += time to size
                }
                if (++samples % 500 == 0) {
                    currentCoroutineContext().ensureActive()
                    onProgress((time.toFloat() / durationUs).coerceIn(0f, 1f))
                }
                extractor.advance()
            }
            if (starts.isEmpty()) throw IOException("映像を読み取れませんでした")
            var gop = 0
            for ((time, size) in audio) {
                while (gop < starts.lastIndex && time >= starts[gop + 1]) gop++
                videoBytes[gop] += size
            }
            return starts.indices.map { i ->
                val end = if (i < starts.lastIndex) starts[i + 1] else maxOf(durationUs, starts[i])
                Gop(starts[i], end, videoBytes[i])
            }
        } finally {
            extractor.release()
        }
    }

    private suspend fun copy(uri: Uri, startUs: Long, endUs: Long, file: File, onProgress: (Long) -> Unit) {
        val source = open(uri)
        val extractor = source.extractor
        var muxer: MediaMuxer? = null
        try {
            val out = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            val videoFormat = extractor.getTrackFormat(source.video)
            var bufferSize = MIN_BUFFER
            val tracks = listOfNotNull(source.video, source.audio).associateWith { track ->
                val format = extractor.getTrackFormat(track)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    bufferSize = maxOf(bufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                try {
                    out.addTrack(format)
                } catch (e: RuntimeException) {
                    throw NotSplittable("この形式は無劣化で分割できません。「おまかせ」を使ってください。")
                }
            }
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                out.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }
            out.start()

            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            var buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            var videoDone = false
            var audioDone = source.audio == null
            var videoStarted = false
            var samples = 0
            while (!(videoDone && audioDone)) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                val time = extractor.sampleTime
                val isVideo = track == source.video
                if (isVideo) {
                    if (extractor.isSync) {
                        if (time >= endUs) videoDone = true
                        if (time >= startUs) videoStarted = true
                    }
                } else if (time >= endUs) {
                    audioDone = true
                }
                // time < startUs の映像は前の GOP を参照するフレームなので、単独では再生できない。
                val wanted = time >= startUs && if (isVideo) videoStarted && !videoDone else !audioDone
                if (wanted) {
                    if (extractor.sampleSize > buffer.capacity()) {
                        buffer = ByteBuffer.allocate(extractor.sampleSize.toInt())
                    }
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    val flags = if (extractor.isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, time - startUs, flags)
                    out.writeSampleData(tracks.getValue(track), buffer, info)
                }
                if (++samples % 100 == 0) {
                    currentCoroutineContext().ensureActive()
                    onProgress(time - startUs)
                }
                extractor.advance()
            }
            out.stop()
        } finally {
            muxer?.release()
            extractor.release()
        }
    }

    private val MediaExtractor.isSync get() = sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0

    private companion object {
        const val SCAN_SHARE = 0.1f
        const val SAMPLE_OVERHEAD = 16
        const val MIN_BUFFER = 1 shl 20
    }
}
