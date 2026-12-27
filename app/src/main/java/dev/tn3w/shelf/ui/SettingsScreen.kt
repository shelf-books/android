// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.EXTRA_APP_PACKAGE
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.Keep
import androidx.annotation.StringRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import bid.shlf.bookinfo.BookInfoException
import dev.tn3w.shelf.*
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private const val TTS_SETTINGS = "com.android.settings.TTS_SETTINGS"
private const val SOURCE_URL = "https://github.com/shelf-books/android"
private val GOALS = listOf(0, 5, 10, 20, 30, 50)
private val YEARLY_GOALS = listOf(0, 12, 24, 36, 52)
private val SPACINGS = mapOf(
    1.35f to R.string.spacing_compact,
    1.55f to R.string.normal,
    1.8f to R.string.spacing_relaxed,
)
private val PARAGRAPH_SPACINGS = mapOf(
    0f to R.string.off,
    0.5f to R.string.normal,
    1f to R.string.margin_wide,
)
private val MARGINS =
    mapOf(16 to R.string.margin_narrow, 28 to R.string.normal, 44 to R.string.margin_wide)
private const val DYSLEXIC_FONT = "OpenDyslexic"
private val PAGE_COLORS = PageColor.entries.associateWith { it.label }

@Keep
enum class SettingsPage(
    val icon: ImageVector,
    @StringRes val title: Int,
    @StringRes val summary: Int? = null,
) {
    Main(Icons.Rounded.Settings, R.string.settings),
    General(Icons.Rounded.Palette, R.string.general, R.string.general_hint),
    Catalogue(Icons.Rounded.AutoStories, R.string.catalogue, R.string.catalogue_hint),
    Reading(
        Icons.AutoMirrored.Rounded.MenuBook,
        R.string.reading_settings,
        R.string.reading_hint,
    ),
    Listening(Icons.Rounded.Headphones, R.string.listening, R.string.listening_hint),
    Privacy(Icons.Rounded.Shield, R.string.privacy, R.string.privacy_hint),
    Data(Icons.Rounded.Inventory2, R.string.your_data, R.string.your_data_hint),
    FreeBooks(
        Icons.Rounded.LocalLibrary,
        R.string.online_libraries,
        R.string.online_libraries_summary,
    ),
    Licences(Icons.Rounded.Gavel, R.string.catalogue_licences),
}

fun nativeName(language: String) = Locale.forLanguageTag(language).let {
    it.getDisplayName(it).replaceFirstChar(Char::uppercase)
}

@Composable
fun bytes(value: Long) =
    Formatter.formatShortFileSize(LocalContext.current, value).replace(' ', '\u00A0')

typealias SettingsUpdate = ((Settings) -> Settings) -> Unit

enum class SettingsAction {
    UpdateCheck,
    CatalogueCheck,
    CatalogueImport,
    BackupExport,
    BackupImport,
    CsvImport,
    CsvExport,
    NotesExport,
    ReadwiseExport,
    WordsExport,
    KoreaderSignIn,
}

data class ActionStatus(val busy: Boolean = false, @StringRes val message: Int? = null)

class SettingsViewModel(app: ShelfApp) : ShelfViewModel(app) {
    private val _actions = MutableStateFlow<Map<SettingsAction, ActionStatus>>(emptyMap())
    val actions = _actions.asStateFlow()
    val packRevision = app.packs.revision
    val hidden = library.dismissed.asState()
    val hiddenBooks = bookState(library.dismissed) { books(it) }
    private val _release = MutableStateFlow<Release?>(null)
    val release = _release.asStateFlow()
    private val _completeLanguage = MutableStateFlow<String?>(null)
    val completeLanguage = _completeLanguage.asStateFlow()
    private val _csvProgress = MutableStateFlow<Float?>(null)
    val csvProgress = _csvProgress.asStateFlow()
    private val _csvReport = MutableStateFlow<CsvReport?>(null)
    val csvReport = _csvReport.asStateFlow()

    fun unhide(works: Set<Int>) = detached { library.undismiss(works) }

    private fun runAction(action: SettingsAction, work: suspend () -> Int?) {
        if (_actions.value[action]?.busy == true) return
        _actions.update { it + (action to ActionStatus(busy = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            var message: Int? = null
            try {
                message = work()
            } finally {
                _actions.update { it + (action to ActionStatus(message = message)) }
            }
        }
    }

    fun runFileAction(
        action: SettingsAction,
        @StringRes success: Int,
        @StringRes failure: Int,
        work: suspend () -> Boolean,
    ) = runAction(action) { if (transfer { work() }) success else failure }

    fun systemLanguage() = app.systemLanguage()

    fun reload(language: String) = app.reload(language)

    fun downloadPack(language: String, pack: String) = app.download(language, pack)

    val models = app.models

    fun downloadModel(model: Model) = app.downloadModel(model)

    fun pauseModel(model: Model) = app.pauseModel(model)

    fun removeModel(model: Model) = app.removeModel(model)

    fun importFont(uri: Uri) = viewModelScope.launch {
        val imported = app.readFrom(uri, app.fonts::import) == true
        if (!imported) return@launch app.show(R.string.font_unreadable)
        app.library.updateSettings { it.copy(font = ReaderFont.Own) }
    }

    fun setCharacterVoices(enabled: Boolean) = app.narrator.setCharacterVoices(enabled)

    fun removePacks(language: String, pack: String? = null) =
        app.removePacks(language, pack)

    suspend fun packs(language: String) = withContext(Dispatchers.IO) {
        app.packs.packs(language)
    }

    suspend fun installedLanguages() = withContext(Dispatchers.IO) {
        app.packs.months().filterValues { it != null }.keys
    }

    suspend fun storage(language: String) = withContext(Dispatchers.IO) {
        val month = app.packs.months()[language].orEmpty()
        app.packs.storageBytes(language) to month
    }

    fun showUpdate(available: Release?) {
        if (available == null) checkUpdate() else _release.value = available
    }

    fun dismissUpdate() = _release.update { null }

    private fun checkUpdate() = runAction(SettingsAction.UpdateCheck) {
        runSuspendCatching { Updater.check(app) }.fold(
            onSuccess = { found ->
                _release.value = found
                R.string.up_to_date.takeIf { found == null }
            },
            onFailure = { R.string.update_failed },
        )
    }

    fun checkCatalogue(language: String) = runAction(SettingsAction.CatalogueCheck) {
        runSuspendCatching {
            app.packs.refreshManifest()
            val now = System.currentTimeMillis()
            library.updateSettings { it.copy(lastCatalogueCheck = now) }
            val current = app.packs.pendingUpdates(language).isEmpty()
            if (current) R.string.catalogue_current else R.string.catalogue_found
        }.getOrDefault(R.string.catalogue_check_failed)
    }

    fun changeCatalogueSource(source: String) = detached {
        app.changeSource(source)
        val offline = library.settings.first().isOffline(app)
        if (!offline) runSuspendCatching { app.packs.refreshManifest() }
    }

    fun importCatalogue(language: String, uris: List<Uri>) =
        runAction(SettingsAction.CatalogueImport) {
            val imported = transfer { app.importCatalogue(language, uris) }
            val candidates = listOf(language) + (LANGUAGES - language)
            val complete = candidates.firstOrNull(app.packs::isComplete)
            _completeLanguage.value = complete
            when {
                !imported -> R.string.import_failed
                complete == null -> R.string.catalogue_incomplete
                else -> R.string.catalogue_imported
            }
        }

    suspend fun restoreBackup(uri: Uri): Boolean {
        if (!library.importFrom(uri)) return false
        val settings = library.settings.first()
        if (settings.catalogueSource != app.packs.source) {
            app.changeSource(settings.catalogueSource)
        }
        app.reload(app.bookLanguage(settings))
        return true
    }

    fun startOver() = detached { library.startOver() }

    fun chooseBackupFolder(folder: Uri?) = detached {
        val resolver = app.contentResolver
        val access = FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION
        val previous = library.settings.first()
        if (previous.backupFolder !in setOf("", previous.watchFolder)) {
            val old = previous.backupFolder.toUri()
            runCatching { resolver.releasePersistableUriPermission(old, access) }
        }
        folder?.let { resolver.takePersistableUriPermission(it, access) }
        library.updateSettings { it.copy(backupFolder = folder?.toString().orEmpty()) }
        app.syncFromFolder()
        app.backUp()
    }

    fun chooseWatchFolder(folder: Uri?) = detached {
        val resolver = app.contentResolver
        folder?.let {
            resolver.takePersistableUriPermission(it, FLAG_GRANT_READ_URI_PERMISSION)
        }
        library.updateSettings { it.copy(watchFolder = folder?.toString().orEmpty()) }
        app.importFromFolder()
    }

    fun connectKoreader(server: String, username: String, password: String) =
        runAction(SettingsAction.KoreaderSignIn) {
            val account = koreaderAccount(server, username, password)
            runSuspendCatching { Koreader(account).signIn() }.fold(
                onSuccess = {
                    library.updateSettings { it.copy(koreader = account) }
                    null
                },
                onFailure = { error ->
                    when ((error as? HttpException)?.code) {
                        401, 403 -> R.string.sign_in_failed
                        else -> R.string.free_books_unreachable
                    }
                },
            )
        }

    fun disconnectKoreader() = updateSettings { it.copy(koreader = null) }

    fun scanWatchFolder() = app.importFromFolder()

    fun importCsv(uri: Uri) = runAction(SettingsAction.CsvImport) {
        try {
            val report = transfer({ _csvProgress.value = it }) { progress ->
                library.importCsv(uri, books.value, progress)
            }
            _csvReport.value = report
            R.string.backup_failed.takeIf { report == null }
        } catch (_: BookInfoException) {
            R.string.unreachable
        } finally {
            _csvProgress.value = null
        }
    }

    fun dismissCsvReport() = _csvReport.update { null }
}

@Composable
fun settingsViewModel() = shelfViewModel(create = ::SettingsViewModel)

@Composable
fun actionStatus(action: SettingsAction): Pair<Boolean, String?> {
    val actions by settingsViewModel().actions.collectAsStateWithLifecycle()
    val status = actions[action] ?: ActionStatus()
    return status.busy to status.message?.let { apiText(it) }
}

val LocalSettings = compositionLocalOf<Settings?> { null }

@Composable
fun loadedSettings() = LocalSettings.current

@Composable
fun rememberSettings(): Pair<Settings, SettingsUpdate>? {
    val viewModel = shelfViewModel()
    val settings = loadedSettings() ?: return null
    return settings to viewModel::updateSettings
}

@Composable
fun SettingsScreen(page: SettingsPage, navigator: Navigator) {
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back)
        val scroll = Modifier.verticalScroll(rememberScrollState())
        Column(scroll.padding(bottom = bottomSpace())) { SettingsBody(page, navigator) }
    }
}

@Composable
private fun SettingsBody(page: SettingsPage, navigator: Navigator) {
    LargeTitle(stringResource(page.title))
    when (page) {
        SettingsPage.Main -> SettingsOverview(navigator)
        SettingsPage.Catalogue -> CatalogueSettings()
        SettingsPage.FreeBooks -> FreeBookSettings(navigator)
        SettingsPage.General -> GeneralSettings(navigator)
        SettingsPage.Reading -> ReadingSettings()
        SettingsPage.Listening -> ListeningSettings()
        SettingsPage.Privacy -> PrivacySettings()
        SettingsPage.Data -> DataSettings()
        SettingsPage.Licences -> CatalogueLicences()
    }
}

@Composable
private fun SettingsOverview(navigator: Navigator) {
    SettingsGroup {
        SettingsPage.entries.forEach { page ->
            val summary = page.summary ?: return@forEach
            LinkRow(stringResource(page.title), stringResource(summary), page.icon) {
                navigator.settings(page)
            }
        }
        // Released once the desktop app can show a code to pair with.
        if (BuildConfig.DEBUG) {
            val connect = stringResource(R.string.connect_computer)
            LinkRow(connect, icon = Icons.Rounded.Computer, onClick = navigator::devices)
        }
    }
    SettingsGroup(stringResource(R.string.about)) { AboutRows(navigator) }
}

@Composable
private fun FeedbackRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var writing by rememberSaveable { mutableStateOf(false) }
    LinkRow(stringResource(R.string.send_feedback)) { writing = true }
    if (!writing) return
    FeedbackSheet({ writing = false }) { kind, title, message ->
        scope.launch { Feedback.send(context, kind, title, message.trim()) }
    }
}

@Composable
private fun FeedbackSheet(
    onDismiss: () -> Unit,
    onSend: (FeedbackKind, String, String) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var logs by rememberSaveable { mutableStateOf(false) }
    val kind = if (logs) FeedbackKind.Problem else FeedbackKind.Feature
    val ready = title.isNotBlank() && message.isNotBlank()
    Sheet(onDismiss, stringResource(R.string.send_feedback)) {
        Hint(stringResource(R.string.feedback_any_language))
        val titleHint = stringResource(R.string.feedback_title)
        Field(title, { title = it.take(100) }, hint = titleHint)
        Field(message, { message = it }, hint = stringResource(kind.hint), lines = 4..8)
        SwitchRow(R.string.attach_logs, R.string.attach_logs_hint, logs) { logs = it }
        ConfirmButtons(stringResource(R.string.send), onDismiss, enabled = ready) {
            onDismiss()
            onSend(kind, title, message)
        }
    }
}

@Composable
private fun GeneralSettings(navigator: Navigator) {
    val viewModel = shelfViewModel()
    val (settings, update) = rememberSettings() ?: return
    SettingsGroup(stringResource(R.string.appearance)) {
        SwitchRow(R.string.e_ink, R.string.e_ink_hint, settings.eInk) { on ->
            update { it.copy(eInk = on) }
        }
        if (!settings.eInk) DisplaySettings(settings, update)
        val scan = settings.scanButton
        SwitchRow(R.string.scan_button, R.string.scan_button_hint, scan) { on ->
            update { it.copy(scanButton = on) }
        }
    }
    SettingsGroup(stringResource(R.string.language)) {
        AppLanguageChoice()
        val book = nativeName(viewModel.bookLanguage(settings))
        val auto = stringResource(R.string.language_auto_named, book)
        val summary = if (settings.language.isEmpty()) auto else book
        LinkRow(stringResource(R.string.catalogue_language), summary) {
            navigator.settings(SettingsPage.Catalogue)
        }
    }
}

@Composable
private fun DisplaySettings(settings: Settings, update: SettingsUpdate) {
    val themes = ThemeMode.entries.associateWith { it.label }
    OptionChoice(themes, settings.theme) { mode -> update { it.copy(theme = mode) } }
    SwitchRow(
        R.string.black_theme,
        R.string.black_theme_hint,
        settings.blackTheme,
        enabled = settings.theme != ThemeMode.Light,
    ) { on -> update { it.copy(blackTheme = on) } }
    if (wallpaperColorsSupported) {
        SwitchRow(R.string.wallpaper_colors, null, settings.wallpaperColors) { on ->
            update { it.copy(wallpaperColors = on) }
        }
    }
}

@Composable
private fun ReadingSettings() {
    val (settings, update) = rememberSettings() ?: return
    var scale by rememberSaveable(settings.fontScale) {
        mutableFloatStateOf(settings.fontScale)
    }
    SettingsGroup(
        stringResource(R.string.daily_goal), stringResource(R.string.daily_goal_hint),
    ) {
        DailyGoalChoice(settings.dailyGoal) { goal ->
            update { it.copy(dailyGoal = goal) }
        }
    }
    SettingsGroup { ReminderSettings(settings, update) }
    SettingsGroup(
        stringResource(R.string.yearly_goal), stringResource(R.string.yearly_goal_hint),
    ) {
        YearlyGoalChoice(settings.yearlyGoal) { goal ->
            update { it.copy(yearlyGoal = goal) }
        }
    }
    val textSize = stringResource(R.string.text_size)
    SettingsGroup(stringResource(R.string.reader)) {
        ReaderPreview(settings.copy(fontScale = scale))
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = ScreenPadding)
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                textSize,
                Modifier.weight(1f),
                style = Look.type.subhead,
            )
            Hint("${(scale * 100).roundToInt()} %")
        }
        Scrubber(
            scale,
            { scale = it },
            Modifier.padding(horizontal = ScreenPadding - 9.dp)
                .semantics { contentDescription = textSize },
            range = FONT_SCALES,
            steps = 10,
            onFinished = { update { it.copy(fontScale = scale) } },
        )
        OptionChoice(SPACINGS, settings.lineSpacing, R.string.line_spacing) { value ->
            update { it.copy(lineSpacing = value) }
        }
        OptionChoice(
            PARAGRAPH_SPACINGS,
            settings.paragraphSpacing,
            R.string.paragraph_spacing,
        ) { value ->
            update { it.copy(paragraphSpacing = value) }
        }
        PageLook(settings, update)
        SwitchRow(R.string.justify, null, settings.justify) { on ->
            update { it.copy(justify = on) }
        }
        SwitchRow(R.string.hyphenate, R.string.hyphenate_hint, settings.hyphenate) { on ->
            update { it.copy(hyphenate = on) }
        }
    }
    SettingsGroup {
        SwitchRow(R.string.keep_screen_on, null, settings.keepScreenOn) { on ->
            update { it.copy(keepScreenOn = on) }
        }
        SwitchRow(
            R.string.volume_keys, R.string.volume_keys_hint, settings.volumeKeys,
        ) { on -> update { it.copy(volumeKeys = on) } }
        SwitchRow(
            R.string.scroll_pages, R.string.scroll_pages_hint, settings.scrollPages,
        ) { on -> update { it.copy(scrollPages = on) } }
        SwitchRow(
            R.string.auto_scroll_stops, null, settings.autoScrollStops,
            enabled = settings.scrollPages,
        ) { on -> update { it.copy(autoScrollStops = on) } }
        SwitchRow(
            R.string.two_pages, null, settings.twoPages,
            enabled = !settings.scrollPages,
        ) { on -> update { it.copy(twoPages = on) } }
        SwitchRow(
            R.string.rtl_pages, R.string.rtl_pages_hint, settings.rightToLeft,
        ) { on -> update { it.copy(rightToLeft = on) } }
        SwitchRow(
            R.string.brightness_swipe, R.string.brightness_swipe_hint,
            settings.brightnessSwipe,
        ) { on -> update { it.copy(brightnessSwipe = on, readerBrightness = null) } }
    }
    val offline = settings.isOffline(LocalContext.current)
    Dictionaries(offline)
    Translators(offline)
}

@Composable
private fun ListeningSettings() {
    val viewModel = settingsViewModel()
    val context = LocalContext.current
    val settings = loadedSettings() ?: return
    val installed by viewModel.models.installed.collectAsStateWithLifecycle()
    val detects = remember(installed) { viewModel.models.installed("speaker") != null }
    val downloadable = usableModels().any { it.kind == "speaker" }
    SettingsGroup(stringResource(R.string.narration)) {
        if (detects || downloadable) {
            SwitchRow(
                R.string.character_voices,
                R.string.character_voices_model.takeUnless { detects },
                settings.characterVoices && detects,
                enabled = detects,
                onChange = viewModel::setCharacterVoices,
            )
        }
        LinkRow(stringResource(R.string.system_voices)) {
            runCatching { context.startActivity(Intent(TTS_SETTINGS)) }
        }
    }
    VoiceModels(settings.isOffline(context), viewModel.bookLanguage(settings))
}

@Composable
private fun rememberReminderSwitch(update: SettingsUpdate): (Boolean) -> Unit {
    val request = rememberNotificationPermission { granted ->
        update { it.copy(reminder = granted) }
    }
    return { on ->
        val needed = on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        if (needed) request() else update { it.copy(reminder = on) }
    }
}

@Composable
fun rememberNotificationPermission(onResult: (Boolean) -> Unit = {}): () -> Unit {
    val activity = LocalActivity.current
    val request = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        onResult(granted)
        val asks = activity?.shouldShowRequestPermissionRationale(POST_NOTIFICATIONS)
        if (!granted && asks == false) activity.openNotificationSettings()
    }
    return { request.launch(POST_NOTIFICATIONS) }
}

private fun Context.openNotificationSettings() = startActivity(
    Intent(ACTION_APP_NOTIFICATION_SETTINGS).putExtra(EXTRA_APP_PACKAGE, packageName),
)

@Composable
private fun ReminderSettings(settings: Settings, update: SettingsUpdate) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val time = reminderTime(settings.reminderTime)
    val context = LocalContext.current
    val pattern = if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    val locale = LocalConfiguration.current.locales[0]
    SwitchRow(
        R.string.reminder,
        R.string.reminder_hint,
        settings.reminds,
        enabled = settings.dailyGoal > 0,
        onChange = rememberReminderSwitch(update),
    )
    if (!settings.reminds) return

    SettingRow(stringResource(R.string.reminder_time), onClick = { picking = true }) {
        Text(
            time.format(DateTimeFormatter.ofPattern(pattern, locale)),
            RowToggle,
            Look.colors.accent,
            style = Look.type.subhead,
        )
    }
    if (!picking) return

    TimeSheet(stringResource(R.string.reminder_time), time, {
        picking = false
    }) { picked ->
        update { it.copy(reminderTime = picked.hour * 60 + picked.minute) }
    }
}

@Composable
private fun DailyGoalChoice(goal: Int, onChange: (Int) -> Unit) =
    GoalChoice(GOALS, goal, onChange) { onDismiss ->
        GoalSheet(
            R.string.daily_goal,
            goal,
            MAX_DAILY_GOAL,
            onDismiss,
            hint = stringResource(R.string.pages_suffix),
            onChange = onChange,
        )
    }

@Composable
private fun YearlyGoalChoice(goal: Int, onChange: (Int) -> Unit) =
    GoalChoice(YEARLY_GOALS, goal, onChange) { onDismiss ->
        YearlyGoalSheet(goal, onDismiss, onChange)
    }

@Composable
private fun GoalChoice(
    options: List<Int>,
    goal: Int,
    onChange: (Int) -> Unit,
    sheet: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val custom = goal.takeIf { it !in options }
    fun select(option: Int?) {
        if (option == null || option == custom) editing = true else onChange(option)
    }
    val off = stringResource(R.string.off)
    Choice(options + custom, goal, ::select) { option ->
        if (option == 0) off else option?.toString() ?: "…"
    }
    if (editing) sheet { editing = false }
}

@Composable
private fun GoalSheet(
    @StringRes title: Int,
    goal: Int,
    limit: Int,
    onDismiss: () -> Unit,
    text: String? = null,
    hint: String = "",
    onChange: (Int) -> Unit,
) = PromptSheet(
    stringResource(title),
    goal.toString(),
    onDismiss,
    text,
    hint,
    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
    clean = { it.filter(Char::isDigit).take(3) },
    valid = { it.toIntOrNull() in 0..limit },
) { onChange(it.toInt()) }

@Composable
fun YearlyGoalSheet(goal: Int, onDismiss: () -> Unit, onChange: (Int) -> Unit) =
    GoalSheet(
        R.string.yearly_goal,
        goal,
        MAX_YEARLY_GOAL,
        onDismiss,
        text = stringResource(R.string.yearly_goal_hint),
        onChange = onChange,
    )

@Composable
fun PageLook(settings: Settings, update: SettingsUpdate) {
    OptionChoice(MARGINS, settings.margin, R.string.margins) { value ->
        update { it.copy(margin = value) }
    }
    TypefaceChoice(settings, update)
    OptionChoice(PAGE_COLORS, settings.pageColor, R.string.page_color) { value ->
        update { it.copy(pageColor = value) }
    }
}

@Composable
private fun TypefaceChoice(settings: Settings, update: SettingsUpdate) {
    val viewModel = settingsViewModel()
    val offline = settings.isOffline(LocalContext.current)
    val dyslexic = usableModels().firstOrNull { it.kind == "font" }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        uri?.let(viewModel::importFont)
    }
    val fonts = ReaderFont.entries.filter {
        it != ReaderFont.Dyslexic || dyslexic != null
    }
    fun select(font: ReaderFont) {
        if (font == ReaderFont.Own) return picker.launch(arrayOf("*/*"))
        update { it.copy(font = font) }
        val missing = viewModel.models.installed("font") == null
        if (font == ReaderFont.Dyslexic && missing && !offline) {
            dyslexic?.let(viewModel::downloadModel)
        }
    }
    Choice(fonts, settings.font, ::select, R.string.typeface) {
        stringResource(it.label)
    }
    if (settings.font != ReaderFont.Dyslexic || dyslexic == null) return
    ModelRow(DYSLEXIC_FONT, listOf(dyslexic), offline)
    Credits(listOf(dyslexic))
}

@Composable
private fun ReaderPreview(settings: Settings) {
    val page = Look.colors.page(settings.pageColor)
    Text(
        stringResource(R.string.reader_sample),
        Modifier.fillMaxWidth()
            .padding(horizontal = ScreenPadding, vertical = 10.dp)
            .surface(Corners.well, page.paper)
            .padding(horizontal = (settings.margin * 0.6f).dp, vertical = 16.dp),
        style = readerStyle(settings, page.ink, readerFontFamily(settings.font)),
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun <T> OptionChoice(
    options: Map<T, Int>,
    selected: T,
    @StringRes title: Int? = null,
    onSelect: (T) -> Unit,
) {
    Choice(options.keys.toList(), selected, onSelect, title) {
        stringResource(options.getValue(it))
    }
}

@Composable
private fun PrivacySettings() {
    val context = LocalContext.current
    val (settings, update) = rememberSettings() ?: return
    val offline = settings.isOffline(context)
    SettingsGroup(hint = stringResource(R.string.privacy_note)) {
        OfflineRow(settings, update)
    }
    SettingsGroup(hint = stringResource(R.string.privacy_requests_hint)) {
        CoverChoice(settings, update, enabled = !offline)
        SwitchRow(
            R.string.catalogue_updates,
            R.string.catalogue_updates_hint,
            settings.catalogueUpdates,
            enabled = !offline,
        ) { value -> update { it.copy(catalogueUpdates = value) } }
        if (Updater.supported(context)) {
            SwitchRow(
                R.string.check_updates,
                R.string.check_updates_hint,
                settings.checkUpdates,
                enabled = !offline,
            ) { value -> update { it.copy(checkUpdates = value) } }
        }
    }
}

private const val HIDDEN_KEY = "••••••••"

enum class CoverMode(@StringRes val label: Int, @StringRes val hint: Int) {
    Off(R.string.off, R.string.covers_off_hint),
    Original(R.string.covers_original, R.string.online_covers_hint),
    Fast(R.string.covers_fast, R.string.covers_fast_hint),
}

fun coverMode(settings: Settings, fastSupported: Boolean) = when {
    !settings.onlineCovers -> CoverMode.Off
    settings.coverProxy && fastSupported -> CoverMode.Fast
    else -> CoverMode.Original
}

fun Settings.withCovers(mode: CoverMode) =
    copy(onlineCovers = mode != CoverMode.Off, coverProxy = mode == CoverMode.Fast)

@Composable
private fun CoverChoice(settings: Settings, update: SettingsUpdate, enabled: Boolean) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val modes = CoverMode.entries.filter { avifSupported || it != CoverMode.Fast }
    val mode = coverMode(settings, avifSupported)
    Column(Modifier.alpha(if (enabled) 1f else 0.45f)) {
        Choice(modes, mode, { chosen ->
            if (enabled) update { it.withCovers(chosen) }
        }, R.string.covers) { stringResource(it.label) }
        Hint(stringResource(mode.hint), Modifier.padding(horizontal = ScreenPadding))
    }
    if (mode != CoverMode.Fast) return
    val address = settings.coverProxyUrl.ifEmpty { COVER_PROXY }
    LinkRow(stringResource(R.string.cover_proxy_url), address.removePrefix("https://")) {
        editing = true
    }
    if (settings.coverProxyUrl.isNotEmpty()) ProxyKey(settings.coverProxyKey, update)
    if (!editing) return
    fun save(url: String) = update {
        val address = url.trimEnd('/')
        val key = if (address == it.coverProxyUrl) it.coverProxyKey else ""
        it.copy(coverProxyUrl = address, coverProxyKey = key)
    }
    AddressSheet(
        R.string.cover_proxy_url,
        R.string.cover_proxy_url_hint,
        settings.coverProxyUrl,
        COVER_PROXY,
        ::isValidProxy,
        onDismiss = { editing = false },
        onSave = ::save,
    )
}

@Composable
private fun ProxyKey(current: String, update: SettingsUpdate) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.cover_proxy_key)
    LinkRow(title, HIDDEN_KEY.takeIf { current.isNotEmpty() }) { editing = true }
    if (!editing) return
    fun save(key: String) = update { it.copy(coverProxyKey = key) }
    PromptSheet(
        title,
        current,
        onDismiss = { editing = false },
        text = stringResource(R.string.cover_proxy_key_hint),
        secret = true,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Password),
        clean = ::cleanProxyKey,
        onReset = { save("") },
        onSave = ::save,
    )
}

@Composable
fun AddressSheet(
    @StringRes title: Int,
    @StringRes hint: Int,
    current: String,
    default: String,
    valid: (String) -> Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) = PromptSheet(
    stringResource(title),
    current,
    onDismiss,
    text = stringResource(hint),
    hint = default,
    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri),
    clean = String::trim,
    valid = valid,
    onReset = { onSave("") },
    onSave = onSave,
)

@Composable
fun SettingsGroup(
    title: String? = null,
    hint: String? = null,
    content: @Composable ColumnScope.() -> Unit = {},
) {
    val side = Modifier.padding(horizontal = ScreenPadding)
    Column(Modifier.fillMaxWidth().padding(top = 22.dp)) {
        title?.let { Eyebrow(it, side.padding(bottom = 6.dp), Look.colors.accent) }
        content()
        hint?.let { Hint(it, side.padding(top = 8.dp)) }
    }
}

@Composable
fun SettingRow(
    title: String,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val clickable = onClick?.let { Modifier.clickable(enabled, onClick = it) } ?: Modifier
    val end = if (trailing == null) ScreenPadding else 10.dp
    Row(
        clickable
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .padding(start = ScreenPadding, end = end, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        icon?.let { IconBadge(it) }
        Column(Modifier.weight(1f).alpha(if (enabled) 1f else 0.45f)) {
            Text(title, style = Look.type.subhead)
            summary?.let { Hint(it, Modifier.padding(top = 2.dp)) }
        }
        if (trailing == null) return@Row
        Box(Modifier.widthIn(min = 48.dp), contentAlignment = Alignment.Center) {
            trailing()
        }
    }
}

val RowToggle = Modifier.padding(end = 12.dp)

@Composable
private fun IconBadge(icon: ImageVector) {
    Box(
        Modifier.size(40.dp).surface(CircleShape, Look.colors.wash),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(20.dp), Look.colors.accent) }
}

@Composable
fun LinkRow(
    title: String,
    summary: String? = null,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) = SettingRow(title, summary, icon, onClick = onClick) {
    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Look.colors.faint)
}

@Composable
fun ActionRow(
    @StringRes title: Int,
    icon: ImageVector,
    status: String? = null,
    busy: Boolean = false,
    onClick: () -> Unit,
) = SettingRow(stringResource(title), status, onClick = { if (!busy) onClick() }) {
    if (busy) Ring(null) else Icon(icon, null, Modifier.size(22.dp), Look.colors.soft)
}

@Composable
fun SwitchRow(
    @StringRes title: Int,
    @StringRes hint: Int?,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) = SettingRow(
    stringResource(title),
    hint?.let { stringResource(it) },
    enabled = enabled,
    onClick = { onChange(!checked) },
) { Toggle(checked, null, enabled, RowToggle) }

val TickShape = RoundedCornerShape(6.dp)

@Composable
fun TickRow(title: String, summary: String, checked: Boolean, onToggle: () -> Unit) =
    SettingRow(title, summary, onClick = onToggle) { Check(checked, shape = TickShape) }

@Composable
private fun ChoiceTitle(@StringRes title: Int) = Text(
    stringResource(title),
    Modifier.padding(horizontal = ScreenPadding).padding(top = 12.dp),
    style = Look.type.subhead,
)

@Composable
fun <T> Choice(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    @StringRes title: Int? = null,
    label: @Composable (T) -> String,
) {
    title?.let { ChoiceTitle(it) }
    val space = Modifier.padding(horizontal = ScreenPadding, vertical = 10.dp)
    Segments(options, selected, space, onSelect, label)
}

@Composable
private fun AppLanguageChoice() {
    val activity = LocalActivity.current ?: return
    val chosen = remember { AppLanguage.current(activity) }
    val tags = listOfNotNull(chosen?.toLanguageTag(), chosen?.language)
    var current by rememberSaveable {
        mutableStateOf(tags.firstOrNull { it in APP_LOCALES }.orEmpty())
    }
    val options = listOf("") + APP_LOCALES
    LanguageChips(options, current, R.string.app_language) { language ->
        current = language
        AppLanguage.choose(activity, language)
    }
}

@Composable
fun LanguageChips(
    options: List<String>,
    selected: String,
    @StringRes title: Int? = null,
    installed: Set<String> = emptySet(),
    autoLanguage: String? = null,
    onSelect: (String) -> Unit,
) {
    title?.let { ChoiceTitle(it) }
    val auto = autoLanguage
        ?.let { stringResource(R.string.language_auto_named, nativeName(it)) }
        ?: stringResource(R.string.language_auto)
    val resolved = autoLanguage.takeIf { selected.isEmpty() }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val selectedOnExpand = rememberSaveable(expanded) { selected }
    val pinned = if (expanded) selectedOnExpand else selected
    val collapsed = options.filter {
        it.isEmpty() || it == pinned || it in installed || it in MAIN_LANGUAGES
    }
    val rest = (options - collapsed.toSet()).sortedBy { nativeName(it).lowercase() }
    val shown = if (expanded) collapsed + rest else collapsed
    Chips(Modifier.fillMaxWidth().padding(horizontal = ScreenPadding, vertical = 10.dp)) {
        shown.forEach { option ->
            val icon = when {
                option == selected -> Icons.Rounded.Check
                option in installed && option != resolved -> Icons.Rounded.DownloadDone
                else -> null
            }
            val label = if (option.isEmpty()) auto else nativeName(option)
            Tag(label, selected = option == selected, icon = icon) { onSelect(option) }
        }
        if (collapsed.size == options.size) return@Chips
        val label = if (expanded) R.string.show_less else R.string.show_all
        val icon = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore
        Tag(stringResource(label), icon = icon) { expanded = !expanded }
    }
}

@Composable
fun OfflineNote(modifier: Modifier = Modifier.padding(horizontal = ScreenPadding)) {
    val permitted = networkPermitted(LocalContext.current)
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CloudOff, null, Modifier.size(16.dp), Look.colors.soft)
        val note = if (permitted) R.string.offline_note else R.string.offline_forced
        Hint(stringResource(note))
    }
}

@Composable
fun OfflineRow(settings: Settings, update: SettingsUpdate) {
    val permitted = networkPermitted(LocalContext.current)
    SwitchRow(
        R.string.offline_mode,
        if (permitted) R.string.offline_mode_hint else R.string.offline_forced,
        checked = settings.offline || !permitted,
        enabled = permitted,
    ) { value -> update { it.copy(offline = value) } }
}

@Composable
private fun updateSummary(release: Release): String {
    val now = currentMillis()
    val ready = stringResource(R.string.update_available, release.version)
    if (now >= release.readyAt) return ready
    val wait = relativeTime(release.readyAt, now)
    return stringResource(R.string.update_waiting, ready, wait)
}

@Composable
private fun AboutRows(navigator: Navigator) {
    val viewModel = settingsViewModel()
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val settings = loadedSettings() ?: return
    val (checking, status) = actionStatus(SettingsAction.UpdateCheck)
    val release by viewModel.release.collectAsStateWithLifecycle()
    val available = settings.availableUpdate?.takeIf(Updater::isAvailable)
    val version =
        stringResource(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.FLAVOR)
    val summary = listOfNotNull(version, available?.let { updateSummary(it) } ?: status)

    if (Updater.supported(context) && !settings.isOffline(context)) {
        ActionRow(
            R.string.app_name,
            Icons.Rounded.Refresh,
            summary.joinToString(" · "),
            checking,
        ) { viewModel.showUpdate(available) }
    } else {
        SettingRow(stringResource(R.string.app_name), version)
    }
    CatalogueRelease()
    SupportRow()
    FeedbackRow()
    LinkRow(stringResource(R.string.source_code), stringResource(R.string.license)) {
        uri.openUri(SOURCE_URL)
    }
    LinkRow(stringResource(R.string.catalogue_licences)) {
        navigator.settings(SettingsPage.Licences)
    }
    release?.let { UpdateDialog(it, viewModel::dismissUpdate) }
}
