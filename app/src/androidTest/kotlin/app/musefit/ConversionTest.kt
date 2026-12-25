package app.musefit

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.musefit.core.Limits
import app.musefit.core.Planner
import app.musefit.core.Quality
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 実際の端末のコーデックで変換し、出力が上限と向きを守ることを確かめる。 */
@RunWith(AndroidJUnit4::class)
class ConversionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val dir = File(context.cacheDir, "test")
    private lateinit var source: SourceVideo

    @Before fun setUp() {
        dir.mkdirs()
        val file = File(dir, "sample.mp4")
        instrumentation.context.assets.open("sample.mp4").use { input -> file.outputStream().use(input::copyTo) }
        source = VideoProbe.read(context, Uri.fromFile(file))
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    @Test fun probeReportsDisplayedOrientation() {
        assertEquals(180, source.info.width)
        assertEquals(320, source.info.height)
        assertTrue(source.info.hasAudio)
    }

    @Test fun losslessPartsFitAndCoverWholeVideo() = runBlocking {
        val limits = Limits(500_000, null)
        val parts = mutableListOf<SourceVideo>()
        LosslessSplitter(context).split(source.uri, source.info.durationMs, limits, dir, {}) { _, _, file ->
            parts += VideoProbe.read(context, Uri.fromFile(file))
        }
        assertTrue(parts.size > 1)
        check(parts, limits)
    }

    @Test fun encodedPartsFitAndCoverWholeVideo() = runBlocking {
        val limits = Limits(150_000, 4_000)
        val plan = Planner.planAuto(source.info, limits, Quality.LOW)
        assertTrue(plan.segments.size > 1)
        val encoder = Encoder(context)
        val parts = plan.segments.mapIndexed { i, segment ->
            val file = File(dir, "encoded$i.mp4")
            encoder.encode(source.uri, plan, segment, limits.maxBytes, file) {}
            VideoProbe.read(context, Uri.fromFile(file))
        }
        check(parts, limits)
    }

    private fun check(parts: List<SourceVideo>, limits: Limits) {
        for (part in parts) {
            assertTrue("${part.info}", part.info.sizeBytes <= limits.maxBytes)
            assertEquals(180, part.info.width)
            assertEquals(320, part.info.height)
            assertTrue(part.info.hasAudio)
        }
        val total = parts.sumOf { it.info.durationMs }
        assertTrue("$total vs ${source.info.durationMs}", abs(total - source.info.durationMs) < 150 * parts.size)
    }
}
