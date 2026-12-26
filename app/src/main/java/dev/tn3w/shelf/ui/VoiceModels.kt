// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.app.ActivityManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import kotlin.math.roundToInt

private val HELPERS = setOf("speaker", "listener")

@Composable
fun usableModels(): List<Model> {
    val models by settingsViewModel().models.available.collectAsStateWithLifecycle()
    val memory = totalMemory()
    return models.filter { isSupported(it) && fits(it, memory) }
}

@Composable
fun VoiceModels(offline: Boolean, language: String) {
    val usable = usableModels()
    if (usable.isEmpty()) return
    val title = stringResource(R.string.voice_models)
    SettingsGroup(title, stringResource(R.string.voice_models_hint)) {
        if (offline) OfflineNote()
        VoiceModelRows(usable, language, offline)
    }
}

@Composable
fun Dictionaries(offline: Boolean) {
    val dictionaries = usableModels().filter { it.kind == "dictionary" }
    if (dictionaries.isEmpty()) return
    SettingsGroup(
        stringResource(R.string.dictionaries),
        stringResource(R.string.dictionaries_hint),
    ) {
        if (offline) OfflineNote()
        dictionaries.groupBy { it.language }.forEach { (language, choices) ->
            ModelRow(nativeName(language), choices, offline)
        }
        Credits(dictionaries)
    }
}

fun translatorName(model: Model) =
    "${nativeName(model.language)} → ${nativeName(model.target)}"

@Composable
fun Translators(offline: Boolean) {
    val viewModel = settingsViewModel()
    val installed by viewModel.models.installed.collectAsStateWithLifecycle()
    val translators = usableModels().filter {
        it.kind == "translator" && stateOf(it, installed) != PackState.Available
    }
    if (translators.isEmpty()) return
    SettingsGroup(
        stringResource(R.string.translation),
        stringResource(R.string.translation_hint),
    ) {
        translators.forEach { ModelRow(translatorName(it), listOf(it), offline) }
        Credits(translators)
    }
}

internal fun sharedCredits(models: List<Model>) = models
    .map { it.attribution.replace(" (${it.language})", "") }
    .filter(String::isNotEmpty)
    .distinct()

@Composable
fun Credits(models: List<Model>) {
    val credits = sharedCredits(models)
    if (credits.isEmpty()) return
    Hint(
        credits.joinToString("\n"),
        Modifier.padding(horizontal = ScreenPadding, vertical = 8.dp),
        color = Look.colors.faint,
    )
}

@Composable
fun VoiceModelRows(
    usable: List<Model>,
    language: String,
    offline: Boolean,
    showOthers: Boolean = true,
    picked: List<String>? = null,
    onPick: (List<String>) -> Unit = {},
) {
    val voices = voicesByLanguage(usable)
    val others = voices - language
    var expanded by rememberSaveable { mutableStateOf(false) }
    voices[language]?.let { ModelRow(nativeName(language), it, offline, picked, onPick) }
    usable.firstOrNull { it.kind == "speaker" }?.let { speaker ->
        val title = stringResource(R.string.model_speaker)
        ModelRow(title, listOf(speaker), offline, picked, onPick)
    }
    usable.firstOrNull { it.kind == "listener" }?.let { listener ->
        val title = stringResource(R.string.read_along)
        ModelRow(title, listOf(listener), offline, picked, onPick)
    }
    val helpers = usable.filter { it.kind in HELPERS }
    Credits(voices.values.flatten() + helpers)
    if (!showOthers || others.isEmpty()) return
    val icon = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore
    SettingRow(
        stringResource(R.string.other_languages),
        onClick = { expanded = !expanded },
    ) { Icon(icon, null, tint = Look.colors.faint) }
    if (!expanded) return
    others.forEach { (other, choices) -> ModelRow(nativeName(other), choices, offline) }
}

@Composable
fun ModelRow(
    title: String,
    choices: List<Model>,
    offline: Boolean,
    picked: List<String>? = null,
    onPick: (List<String>) -> Unit = {},
) {
    val viewModel = settingsViewModel()
    val installed by viewModel.models.installed.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    var chosen by rememberSaveable(choices.first().id) {
        mutableStateOf(preferredModel(choices, installed).id)
    }
    val model = choices.firstOrNull { it.id == chosen } ?: choices.first()
    val state = stateOf(model, installed)
    val download = remember(downloads, installed, model) {
        downloads[modelKey(model)] ?: viewModel.models.paused(model)
    }
    val others = picked.orEmpty() - choices.map { it.id }.toSet()
    val checked = picked.orEmpty().any { id -> choices.any { it.id == id } }
    val picking = picked != null && state == PackState.Available && download == null
    val paused = (download as? Download.Paused)
        ?.let { "${(it.progress * 100).roundToInt()} %" }
    val summary = listOfNotNull(stringResource(state.label), paused, bytes(model.size))
    Row(
        Modifier.fillMaxWidth()
            .padding(start = ScreenPadding, end = 10.dp)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Look.type.subhead)
            Hint(summary.joinToString(" · "), Modifier.padding(top = 2.dp))
            if (choices.size > 1) {
                QualityChips(choices, model) {
                    chosen = it.id
                    if (checked) onPick(others + it.id)
                }
            }
        }
        if (picking) {
            return@Row Box(
                Modifier.size(LocalTouchTarget.current)
                    .clickable { onPick(if (checked) others else others + model.id) },
                contentAlignment = Alignment.Center,
            ) { Check(checked, shape = TickShape) }
        }
        PackAction(
            title,
            download,
            state,
            offline,
            onDownload = { viewModel.downloadModel(model) },
            onRemove = { viewModel.removeModel(model) },
            onPause = { viewModel.pauseModel(model) },
        )
    }
}

@Composable
private fun QualityChips(
    choices: List<Model>,
    selected: Model,
    onSelect: (Model) -> Unit,
) {
    Row(
        Modifier.padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        choices.forEach { model ->
            Tag(stringResource(qualityLabel(model)), selected = model == selected) {
                onSelect(model)
            }
        }
    }
}

fun qualityLabel(model: Model) =
    if (model.quality == "high") R.string.quality_high else R.string.quality_standard

@Composable
private fun totalMemory(): Long {
    val context = LocalContext.current
    return remember {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        info.totalMem
    }
}
