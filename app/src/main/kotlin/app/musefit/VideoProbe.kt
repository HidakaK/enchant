package app.musefit

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import app.musefit.core.VideoInfo
import java.io.IOException

data class SourceVideo(val uri: Uri, val name: String, val info: VideoInfo)

object VideoProbe {
    fun read(context: Context, uri: Uri): SourceVideo {
        var name = "video"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                if (nameCol >= 0) c.getString(nameCol)?.let { name = it }
                if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
            }
        }
        if (size <= 0) {
            size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0
        }
        if (size <= 0) throw IOException("動画のサイズを取得できませんでした")

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
            val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            if (duration <= 0 || width <= 0 || height <= 0) throw IOException("動画として読み取れませんでした")
            val sideways = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null
            return SourceVideo(
                uri,
                name,
                VideoInfo(
                    duration, size,
                    if (sideways) height else width,
                    if (sideways) width else height,
                    hasAudio,
                ),
            )
        } finally {
            retriever.release()
        }
    }
}
