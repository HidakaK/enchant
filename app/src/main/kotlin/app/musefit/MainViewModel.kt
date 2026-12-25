package app.musefit

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.musefit.core.EncodePlan
import app.musefit.core.Limits
import app.musefit.core.PlanResult
import app.musefit.core.Planner
import app.musefit.core.Quality
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Mode { AUTO, SINGLE, LOSSLESS }

data class Settings(
    val sizeMb: Int = 50,
    /** 0 は制限なし。 */
    val maxSeconds: Int = 0,
    val mode: Mode = Mode.AUTO,
    val quality: Quality = Quality.STANDARD,
) {
    /** アップロード先が 1MB を 1024² と数えていても安全なよう、小さい方の 1000² で計算する。 */
    val limits get() = Limits(sizeMb * 1_000_000L, maxSeconds.takeIf { it > 0 }?.times(1000L))
}

data class OutputFile(val uri: Uri, val name: String, val bytes: Long)

data class UiState(
    val settings: Settings = Settings(),
    val source: SourceVideo? = null,
    val loading: Boolean = false,
    val progress: Float? = null,
    val outputs: List<OutputFile> = emptyList(),
    val finished: Boolean = false,
    val error: String? = null,
) {
    val working get() = progress != null
    val alreadyFits get() = source?.let { settings.limits.accepts(it.info) } == true
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(settings = loadSettings()))
    val state = _state.asStateFlow()

    private var probeJob: Job? = null
    private var workJob: Job? = null

    fun select(uri: Uri) {
        if (_state.value.working) return
        probeJob?.cancel()
        _state.update {
            it.copy(source = null, loading = true, outputs = emptyList(), finished = false, error = null)
        }
        probeJob = viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) { VideoProbe.read(getApplication(), uri) }
                _state.update { it.copy(source = source, loading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = "動画を開けませんでした: ${e.message}") }
            }
        }
    }

    fun change(settings: Settings) {
        _state.update { it.copy(settings = settings, outputs = emptyList(), finished = false, error = null) }
        prefs.edit {
            putInt("sizeMb", settings.sizeMb)
            putInt("maxSeconds", settings.maxSeconds)
            putString("mode", settings.mode.name)
            putString("quality", settings.quality.name)
        }
    }

    fun start() {
        val current = _state.value
        val source = current.source ?: return
        if (current.working) return
        _state.update { it.copy(progress = 0f, outputs = emptyList(), finished = false, error = null) }
        workJob = viewModelScope.launch {
            val workDir = File(getApplication<Application>().cacheDir, "work")
            try {
                withContext(Dispatchers.IO) {
                    workDir.deleteRecursively()
                    workDir.mkdirs()
                }
                run(source, current.settings, workDir)
                _state.update { it.copy(progress = null, finished = true) }
            } catch (e: CancellationException) {
                _state.update { it.copy(progress = null) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(progress = null, error = e.message ?: "変換に失敗しました") }
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    fun cancel() {
        workJob?.cancel()
    }

    private suspend fun run(source: SourceVideo, settings: Settings, workDir: File) {
        val limits = settings.limits
        if (settings.mode == Mode.LOSSLESS) {
            withContext(Dispatchers.IO) {
                LosslessSplitter(getApplication())
                    .split(source.uri, source.info.durationMs, limits, workDir, ::report) { index, count, file ->
                        publish(source, file, index, count)
                    }
            }
            return
        }
        val plan = encodePlan(source, settings)
        val encoder = Encoder(getApplication())
        val count = plan.segments.size
        plan.segments.forEachIndexed { index, segment ->
            val file = File(workDir, "part$index.mp4")
            encoder.encode(source.uri, plan, segment, limits.maxBytes, file) { report((index + it) / count) }
            publish(source, file, index, count)
        }
    }

    private fun report(progress: Float) {
        // 中止後に遅れて届いた進捗で「処理中」に戻さない。
        _state.update { if (it.working) it.copy(progress = progress) else it }
    }

    private suspend fun publish(source: SourceVideo, file: File, index: Int, count: Int) {
        val base = source.name.substringBeforeLast('.').take(80)
        val number = if (count == 1) "" else "_" + "${index + 1}".padStart(2, '0')
        val name = "${base}_muse$number.mp4"
        val output = withContext(Dispatchers.IO) {
            val bytes = file.length()
            OutputFile(Gallery.save(getApplication(), file, name), name, bytes).also { file.delete() }
        }
        _state.update { it.copy(outputs = it.outputs + output) }
    }

    private fun loadSettings(): Settings {
        val default = Settings()
        return Settings(
            sizeMb = prefs.getInt("sizeMb", default.sizeMb).coerceAtLeast(1),
            maxSeconds = prefs.getInt("maxSeconds", default.maxSeconds).coerceAtLeast(0),
            mode = Mode.entries.find { it.name == prefs.getString("mode", null) } ?: default.mode,
            quality = Quality.entries.find { it.name == prefs.getString("quality", null) } ?: default.quality,
        )
    }

    companion object {
        fun encodePlan(source: SourceVideo, settings: Settings): EncodePlan = when (settings.mode) {
            Mode.SINGLE -> when (val result = Planner.planSingle(source.info, settings.limits)) {
                is PlanResult.Ok -> result.plan
                PlanResult.TooLongForSingleFile ->
                    throw IllegalStateException("長さの上限を超えているため、1本にはまとめられません。「おまかせ」を使ってください。")
                PlanResult.QualityTooLow ->
                    throw IllegalStateException("1本に収めると画質が大きく崩れます。「おまかせ」を使ってください。")
            }
            else -> Planner.planAuto(source.info, settings.limits, settings.quality)
        }
    }
}
