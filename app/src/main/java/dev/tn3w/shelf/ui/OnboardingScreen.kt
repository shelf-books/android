// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.*
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*

@Composable
private fun AppIcon(size: Int) {
    Box(
        Modifier.size(size.dp)
            .background(colorResource(R.color.launcher_background), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val foreground = painterResource(R.drawable.ic_launcher_foreground)
        Image(foreground, null, Modifier.fillMaxSize())
    }
}

@Composable
private fun Welcome() {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AppIcon(72)
        Text(
            stringResource(R.string.welcome),
            Modifier.padding(top = 18.dp, bottom = 6.dp),
            style = Look.type.display,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.welcome_text),
            color = Look.colors.soft,
            style = Look.type.body,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun OnboardingScreen() {
    val viewModel = settingsViewModel()
    val (settings, update) = rememberSettings() ?: return
    val offline = settings.isOffline(LocalContext.current)
    var language by rememberSaveable { mutableStateOf(viewModel.systemLanguage()) }
    var selected by rememberSaveable(language) { mutableStateOf(emptyList<String>()) }
    val packs = packInfos(language)
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val complete by viewModel.completeLanguage.collectAsStateWithLifecycle()
    val core = packs?.firstOrNull { it.pack == "core" }
    val online = settings.onlineCatalogue && !offline
    val missing = core?.let { it.state == PackState.Available }
        ?: !BuildConfig.BUNDLED_CATALOGUE
    val required = missing && !online
    val coreDownload = downloads["$language-core"]
    var started by rememberSaveable(language) { mutableStateOf(false) }
    var voices by rememberSaveable(language) { mutableStateOf(emptyList<String>()) }
    val pickedVoices = usableModels().filter { it.id in voices }
    fun finish(chosen: String = language) {
        if (chosen != language) viewModel.reload(chosen)
        val now = System.currentTimeMillis()
        val stored = storedLanguage(chosen, viewModel.systemLanguage())
        update { it.copy(onboarded = true, language = stored, lastCatalogueCheck = now) }
    }

    LaunchedEffect(started, core?.state) {
        if (!started || required) return@LaunchedEffect
        finish()
    }
    LaunchedEffect(complete) { complete?.let(::finish) }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
        Column(
            Modifier.weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = 32.dp, bottom = 16.dp),
        ) {
            Welcome()
            Spacer(Modifier.height(20.dp))
            SettingsGroup(stringResource(R.string.catalogue_language)) {
                LanguageChips(LANGUAGES, language, installed = installedLanguages()) {
                    language = it
                    viewModel.reload(it)
                }
            }
            SettingsGroup(stringResource(R.string.catalogue)) {
                if (!offline) {
                    OnlineSwitch(OnlineFeature.Catalogue)
                    if (required) CoreRow(core, coreDownload)
                    val skip = if (required) "core" else null
                    if (!online) {
                        ExtraPacks(packs, selected, skip) {
                            selected = selected.toggled(it)
                        }
                    }
                    OnboardingVoices(language, voices) { voices = it }
                }
                OfflineRow(settings, update)
            }
        }
        Rule()
        if (offline) {
            val wide = Modifier.fillMaxWidth().padding(ScreenPadding)
            Pill(stringResource(R.string.start_offline), wide) { finish() }
            return@Column
        }
        OnboardingActions(
            available = packs.orEmpty()
                .filter { !online && it.state == PackState.Available },
            selected = if (required) listOf("core") + selected else selected,
            voiceBytes = pickedVoices.sumOf { it.size },
            canSkip = !required || core?.state == PackState.Installed,
            waiting = started && coreDownload !is Download.Failed,
            onSkip = { finish() },
        ) { chosen ->
            chosen.forEach { viewModel.downloadPack(language, it) }
            pickedVoices.forEach(viewModel::downloadModel)
            started = true
        }
    }
}

@Composable
private fun DoneButton(count: Int, total: Long, onClick: () -> Unit) {
    val selection = pluralStringResource(R.plurals.selected_count, count, count)
    val label = if (count == 0) {
        stringResource(R.string.done)
    } else {
        stringResource(R.string.done_selection, selection, bytes(total))
    }
    val modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenPadding)
    Pill(label, modifier, onClick = onClick)
}

@Composable
private fun ExtraPacks(
    packs: List<PackInfo>?,
    selected: List<String>,
    skip: String?,
    onToggle: (String) -> Unit,
) {
    val extras = packs.orEmpty()
        .filter { it.state == PackState.Available && it.pack != skip }
    val chosen = extras.filter { it.pack in selected }
    val shown = chosen.ifEmpty { extras }
    val names = shown.map { stringResource(PACKS.getValue(it.pack)) }
    val more = if (names.size > 3) "…" else ""
    val summary = listOfNotNull(
        names.take(3).joinToString(", ").ifEmpty { null }?.plus(more),
        shown.sumOf { it.bytes }.takeIf { it > 0 }?.let { bytes(it) },
    )
    val title = stringResource(R.string.choose_packs)
    val total = chosen.sumOf { it.bytes }
    PickSheetRow(title, summary.joinToString(" · "), chosen.size, total) {
        if (packs == null) return@PickSheetRow LoadingBar()
        extras.forEach { info ->
            val name = stringResource(PACKS.getValue(info.pack))
            TickRow(name, packSize(info), info.pack in selected) { onToggle(info.pack) }
        }
    }
}

@Composable
private fun PickSheetRow(
    title: String,
    summary: String,
    count: Int,
    bytes: Long,
    rows: @Composable () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    LinkRow(title, summary) { open = true }
    if (!open) return
    Sheet({ open = false }, title, stringResource(R.string.pick_many), padded = false) {
        rows()
        DoneButton(count, bytes) { open = false }
    }
}

@Composable
private fun OnboardingVoices(
    language: String,
    picked: List<String>,
    onPick: (List<String>) -> Unit,
) {
    val usable = usableModels()
    if (usable.isEmpty()) return
    val models = usable.filter { it.id in picked }
    val labels = models.map { modelLabel(it) }
    val total = models.sumOf { it.size }
    val summary = (labels + bytes(total)).joinToString(" · ")
        .takeIf { models.isNotEmpty() } ?: stringResource(R.string.voice_models_hint)
    val title = stringResource(R.string.voice_models)
    PickSheetRow(title, summary, models.size, total) {
        VoiceModelRows(usable, language, false, showOthers = false, picked, onPick)
    }
}

@Composable
private fun modelLabel(model: Model): String {
    if (model.kind == "speaker") return stringResource(R.string.model_speaker)
    return nativeName(model.language) + " · " + stringResource(qualityLabel(model))
}

@Composable
private fun OnboardingActions(
    available: List<PackInfo>,
    selected: List<String>,
    voiceBytes: Long,
    canSkip: Boolean,
    waiting: Boolean,
    onSkip: () -> Unit,
    onDownload: (List<String>) -> Unit,
) {
    val total = available.sumOf { it.bytes }
    val pending = selected.filter { pack -> available.any { it.pack == pack } }
    Row(
        Modifier.fillMaxWidth().padding(ScreenPadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (total > 0) {
            Pill(
                stringResource(R.string.download_all, bytes(total)),
                Modifier.weight(1f),
                kind = PillKind.Line,
                enabled = !waiting,
            ) { onDownload(available.map { it.pack }) }
        }
        if (pending.isEmpty() && voiceBytes == 0L) {
            val next = stringResource(R.string.next)
            val wide = Modifier.weight(1f)
            return@Row Pill(next, wide, enabled = canSkip, onClick = onSkip)
        }
        val size = available.filter { it.pack in pending }.sumOf { it.bytes } + voiceBytes
        val label = stringResource(R.string.continue_size, bytes(size))
        Pill(label, Modifier.weight(1f), enabled = !waiting) { onDownload(pending) }
    }
}

@Composable
private fun CoreRow(info: PackInfo?, download: Download?) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = ScreenPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val name = stringResource(PACKS.getValue("core"))
            Text(name, Modifier.weight(1f), style = Look.type.subhead)
            Hint(info?.let { packSize(it) } ?: "–")
        }
        if (download is Download.Running) {
            Meter(animateFloatAsState(download.progress).value)
        }
        if (download is Download.Failed) {
            Hint(stringResource(R.string.pack_failed), color = Look.colors.danger)
        }
    }
}
