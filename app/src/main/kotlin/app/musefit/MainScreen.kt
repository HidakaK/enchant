package app.musefit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.musefit.core.Quality
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: UiState,
    onPick: () -> Unit,
    onChange: (Settings) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onShare: () -> Unit,
) {
    KeepScreenOn(state.working)
    Scaffold(
        topBar = { CenterAlignedTopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SourceCard(state, onPick)
            SettingsSection(state.settings, enabled = !state.working, onChange)
            if (state.source != null) ActionSection(state, onStart, onCancel)
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state.outputs.isNotEmpty()) ResultCard(state, onShare)
        }
    }
}

@Composable
private fun SourceCard(state: UiState, onPick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val source = state.source
            when {
                state.loading -> Text("動画を読み込んでいます…")
                source == null -> Text("動画を選ぶと、アップロードできるサイズに調整します。")
                else -> {
                    Text(source.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${formatSize(source.info.sizeBytes)} ・ ${formatDuration(source.info.durationMs)} ・ " +
                            "${source.info.width}×${source.info.height}",
                    )
                }
            }
            Button(onClick = onPick, enabled = !state.working && !state.loading, modifier = Modifier.fillMaxWidth()) {
                Text(if (source == null) "動画を選ぶ" else "別の動画を選ぶ")
            }
        }
    }
}

@Composable
private fun SettingsSection(settings: Settings, enabled: Boolean, onChange: (Settings) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LimitPicker(
            title = "1ファイルの容量上限",
            presets = listOf(25, 50, 100, 500),
            value = settings.sizeMb,
            label = { "${it}MB" },
            unit = "MB",
            enabled = enabled,
        ) { onChange(settings.copy(sizeMb = it)) }
        LimitPicker(
            title = "1ファイルの長さ上限",
            presets = listOf(0, 30, 60),
            value = settings.maxSeconds,
            label = { if (it == 0) "なし" else "${it}秒" },
            unit = "秒",
            enabled = enabled,
        ) { onChange(settings.copy(maxSeconds = it)) }

        Text("調整方法", style = MaterialTheme.typography.titleSmall)
        Column {
            ModeRow("おまかせ", "圧縮し、収まらなければ分割", Mode.AUTO, settings, enabled, onChange)
            ModeRow("1本に圧縮", "画質を落として分割しない", Mode.SINGLE, settings, enabled, onChange)
            ModeRow("画質そのままで分割", "圧縮せずに切り分ける(高速)", Mode.LOSSLESS, settings, enabled, onChange)
        }
        if (settings.mode == Mode.AUTO) {
            Text("画質", style = MaterialTheme.typography.titleSmall)
            Chips {
                Quality.entries.forEach { quality ->
                    FilterChip(
                        selected = settings.quality == quality,
                        onClick = { onChange(settings.copy(quality = quality)) },
                        enabled = enabled,
                        label = { Text("${quality.shortSide}p") },
                    )
                }
            }
            Text("画質を下げるほど、分割される本数が減ります。", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ModeRow(
    title: String,
    description: String,
    mode: Mode,
    settings: Settings,
    enabled: Boolean,
    onChange: (Settings) -> Unit,
) {
    val selected = settings.mode == mode
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected, enabled, Role.RadioButton) { onChange(settings.copy(mode = mode)) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column {
            Text(title)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LimitPicker(
    title: String,
    presets: List<Int>,
    value: Int,
    label: (Int) -> String,
    unit: String,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    Text(title, style = MaterialTheme.typography.titleSmall)
    Chips {
        presets.forEach { preset ->
            FilterChip(
                selected = value == preset,
                onClick = { onSelect(preset) },
                enabled = enabled,
                label = { Text(label(preset)) },
            )
        }
        val custom = value !in presets
        FilterChip(
            selected = custom,
            onClick = { editing = true },
            enabled = enabled,
            label = { Text(if (custom) label(value) else "自由入力") },
        )
    }
    if (editing) {
        var text by remember { mutableStateOf(value.takeIf { it > 0 }?.toString().orEmpty()) }
        val number = text.toIntOrNull()?.takeIf { it in 1..100_000 }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    suffix = { Text(unit) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = number != null,
                    onClick = {
                        number?.let(onSelect)
                        editing = false
                    },
                ) { Text("決定") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("キャンセル") } },
        )
    }
}

@Composable
private fun ActionSection(state: UiState, onStart: () -> Unit, onCancel: () -> Unit) {
    val source = state.source ?: return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val progress = state.progress
        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Text("処理中 ${(progress * 100).toInt()}%  完了までこの画面を開いたままにしてください。")
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("中止") }
            return@Column
        }
        if (state.alreadyFits) {
            Text("この動画はすでに上限内です。そのままアップロードできます。")
            return@Column
        }
        val preview = remember(source, state.settings) { describePlan(source, state.settings) }
        Text(preview.text)
        Button(onClick = onStart, enabled = preview.possible, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.finished) "もう一度実行" else "調整を開始")
        }
    }
}

private class Preview(val text: String, val possible: Boolean)

private fun describePlan(source: SourceVideo, settings: Settings): Preview {
    if (settings.mode == Mode.LOSSLESS) return Preview("画質を変えずに、上限内のファイルへ分割します。", true)
    return try {
        val plan = MainViewModel.encodePlan(source, settings)
        val count = plan.segments.size
        val bytes = plan.segments.maxOf { it.durationMs } * (plan.videoBitrate.toLong() + plan.audioBitrate) / 8000
        Preview("予定: ${count}本 ・ ${plan.shortSide}p ・ 1本あたり約${formatSize(bytes)}", true)
    } catch (e: IllegalStateException) {
        Preview(e.message.orEmpty(), false)
    }
}

@Composable
private fun ResultCard(state: UiState, onShare: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (state.finished) "完成しました" else "保存済みのファイル",
                style = MaterialTheme.typography.titleMedium,
            )
            state.outputs.forEach { Text("${it.name}(${formatSize(it.bytes)})") }
            Text(
                "ギャラリーの Movies/${Gallery.FOLDER} に保存しています。",
                style = MaterialTheme.typography.bodySmall,
            )
            if (state.finished) {
                Button(onClick = onShare, modifier = Modifier.fillMaxWidth()) { Text("共有する") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

private fun formatSize(bytes: Long): String = String.format(Locale.JAPAN, "%.1fMB", bytes / 1_000_000.0)

private fun formatDuration(ms: Long): String {
    val total = ms / 1000
    return if (total >= 3600) {
        "%d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60)
    } else {
        "%d:%02d".format(total / 60, total % 60)
    }
}
