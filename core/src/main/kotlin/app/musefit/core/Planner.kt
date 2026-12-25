package app.musefit.core

import kotlin.math.ceil
import kotlin.math.min

/** 元動画の情報。width / height は回転を反映した「見た目」の寸法。 */
data class VideoInfo(
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
) {
    val shortSide: Int get() = min(width, height)
    val totalBitrate: Long get() = if (durationMs > 0) sizeBytes * 8_000 / durationMs else 0
}

/** アップロード先の上限。maxDurationMs が null なら長さの制限なし。 */
data class Limits(val maxBytes: Long, val maxDurationMs: Long?) {
    init {
        require(maxBytes > 0)
        require(maxDurationMs == null || maxDurationMs > 0)
    }

    fun accepts(video: VideoInfo): Boolean =
        video.sizeBytes <= maxBytes && (maxDurationMs == null || video.durationMs <= maxDurationMs)
}

/** 自動モードで守りたい画質。shortSide は「1080p」などの短辺。 */
enum class Quality(val shortSide: Int) { HIGH(1080), STANDARD(720), LOW(480) }

data class Segment(val startMs: Long, val endMs: Long) {
    val durationMs: Long get() = endMs - startMs
}

/** 再エンコードの計画。全セグメントで同じ画質設定を使う。 */
data class EncodePlan(
    val segments: List<Segment>,
    val outputWidth: Int,
    val outputHeight: Int,
    val videoBitrate: Int,
    val audioBitrate: Int,
) {
    val shortSide: Int get() = min(outputWidth, outputHeight)
}

sealed interface PlanResult {
    data class Ok(val plan: EncodePlan) : PlanResult

    /** 1本では長さの上限を超える。 */
    data object TooLongForSingleFile : PlanResult

    /** 1本に収めると画質が崩れすぎる。 */
    data object QualityTooLow : PlanResult
}

/** キーフレームから次のキーフレーム直前までのひとかたまり。bytes は音声込み。 */
data class Gop(val startUs: Long, val endUs: Long, val bytes: Long)

object Planner {
    /** コンテナのオーバーヘッドとエンコーダーのぶれを見込んだ余裕。 */
    private const val SIZE_SAFETY = 0.92
    private const val REMUX_SAFETY = 0.98
    private const val COMFORT_FACTOR = 2.5

    private val LADDER = listOf(1080, 720, 540, 480, 360, 240)

    /** その解像度で見られる画質になる最低限の映像ビットレート(H.264・30fps想定)。 */
    fun minVideoBitrate(shortSide: Int): Int = when {
        shortSide >= 1080 -> 4_000_000
        shortSide >= 720 -> 2_000_000
        shortSide >= 540 -> 1_200_000
        shortSide >= 480 -> 900_000
        shortSide >= 360 -> 500_000
        else -> 250_000
    }

    /** 画質を保ちつつ圧縮し、それでも収まらない分だけ分割する。 */
    fun planAuto(video: VideoInfo, limits: Limits, quality: Quality): EncodePlan {
        val side = min(video.shortSide, quality.shortSide)
        val audio = audioBitrate(video, 128_000)
        val floor = minVideoBitrate(side)
        val maxBySize = budgetBits(limits) * 1000 / (floor + audio)
        val maxSegmentMs = min(maxBySize, limits.maxDurationMs ?: Long.MAX_VALUE).coerceAtLeast(1)
        val count = ceil(video.durationMs.toDouble() / maxSegmentMs).toInt().coerceAtLeast(1)
        return encodePlan(video, limits, splitEvenly(video.durationMs, count), side, audio)
    }

    /** 解像度を段階的に下げて、必ず1本に収める。 */
    fun planSingle(video: VideoInfo, limits: Limits): PlanResult {
        if (limits.maxDurationMs != null && video.durationMs > limits.maxDurationMs) {
            return PlanResult.TooLongForSingleFile
        }
        val total = budgetBits(limits) * 1000 / video.durationMs.coerceAtLeast(1)
        val audio = audioBitrate(video, if (total < 1_000_000) 64_000 else 128_000)
        val candidates = (listOf(min(video.shortSide, 1080)) + LADDER.filter { it < video.shortSide }).distinct()
        val side = candidates.firstOrNull { minVideoBitrate(it) <= total - audio }
            ?: return PlanResult.QualityTooLow
        return PlanResult.Ok(encodePlan(video, limits, splitEvenly(video.durationMs, 1), side, audio))
    }

    /**
     * 無劣化分割: キーフレーム境界でだけ区切り、各パートを上限内に詰める。
     * 1つの GOP だけで上限を超えるなら無劣化では分割できないので null。
     */
    fun planLossless(gops: List<Gop>, limits: Limits): List<List<Gop>>? {
        val maxBytes = (limits.maxBytes * REMUX_SAFETY).toLong()
        val maxUs = limits.maxDurationMs?.times(1000) ?: Long.MAX_VALUE
        val parts = mutableListOf<MutableList<Gop>>()
        var bytes = 0L
        for (gop in gops) {
            if (gop.bytes > maxBytes || gop.endUs - gop.startUs > maxUs) return null
            val current = parts.lastOrNull()
            if (current == null || bytes + gop.bytes > maxBytes || gop.endUs - current.first().startUs > maxUs) {
                parts += mutableListOf(gop)
                bytes = gop.bytes
            } else {
                current += gop
                bytes += gop.bytes
            }
        }
        return parts
    }

    /** 出力が上限を超えたときに使う、次のビットレート。これ以上下げられないなら null。 */
    fun retryBitrate(current: Int, actualBytes: Long, limitBytes: Long): Int? {
        val next = (current * (limitBytes.toDouble() / actualBytes) * 0.9).toInt()
        return next.takeIf { it >= 100_000 && it < current }
    }

    private fun budgetBits(limits: Limits): Long = (limits.maxBytes * 8 * SIZE_SAFETY).toLong()

    private fun audioBitrate(video: VideoInfo, wanted: Int) = if (video.hasAudio) wanted else 0

    private fun splitEvenly(durationMs: Long, count: Int): List<Segment> =
        (0 until count).map { Segment(durationMs * it / count, durationMs * (it + 1) / count) }

    private fun encodePlan(
        video: VideoInfo,
        limits: Limits,
        segments: List<Segment>,
        side: Int,
        audio: Int,
    ): EncodePlan {
        val longest = segments.maxOf { it.durationMs }.coerceAtLeast(1)
        val available = budgetBits(limits) * 1000 / longest - audio
        // 元より大きくしても画質は上がらない。十分きれいな値も超えない。
        val comfortable = (minVideoBitrate(side) * COMFORT_FACTOR).toLong()
        val source = (video.totalBitrate - audio).takeIf { it > 0 } ?: Long.MAX_VALUE
        val bitrate = minOf(available, comfortable, source).coerceAtLeast(100_000).toInt()
        val scale = side.toDouble() / video.shortSide
        return EncodePlan(segments, even(video.width * scale), even(video.height * scale), bitrate, audio)
    }

    /** エンコーダーは偶数の寸法を要求する。 */
    private fun even(value: Double): Int = (Math.round(value / 2) * 2).toInt().coerceAtLeast(2)
}
