// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import java.time.LocalDate

private val backupFile get() = "shelf-library-${LocalDate.now()}.zip"
private val BACKUP_TYPES = arrayOf("application/zip", "application/octet-stream")
private val csvFile get() = "shelf-library-${LocalDate.now()}.csv"

@Composable
fun DataSettings() {
    SettingsGroup(stringResource(R.string.backup), stringResource(R.string.backup_hint)) {
        BackupRows()
    }
    val viewModel = settingsViewModel()
    val settings = loadedSettings()
    SettingsGroup(
        stringResource(R.string.auto_backup), stringResource(R.string.auto_backup_hint),
    ) {
        val folder = settings?.backupFolder ?: return@SettingsGroup
        FolderRow(R.string.auto_backup_folder, folder, viewModel::chooseBackupFolder)
    }
    SettingsGroup(
        stringResource(R.string.watch_folder), stringResource(R.string.watch_folder_hint),
    ) {
        val folder = settings?.watchFolder ?: return@SettingsGroup
        FolderRow(R.string.watch_folder_row, folder, viewModel::chooseWatchFolder)
        if (folder.isEmpty()) return@SettingsGroup
        val scan = stringResource(R.string.scan_folder_now)
        SettingRow(scan, onClick = viewModel::scanWatchFolder)
    }
    SettingsGroup(
        stringResource(R.string.koreader_sync),
        stringResource(R.string.koreader_sync_hint),
    ) { KoreaderRow() }
    SettingsGroup(stringResource(R.string.import_export)) {
        CsvImportRow()
        ExportRow()
    }
}

@Composable
private fun KoreaderRow() {
    val viewModel = settingsViewModel()
    val settings = loadedSettings() ?: return
    val account = settings.koreader
    var open by rememberSaveable { mutableStateOf(false) }
    fun toggle(on: Boolean) {
        open = on
        if (!on) viewModel.disconnectKoreader()
    }
    val summary = account?.let { "${it.username} · ${it.server.substringAfter("://")}" }
        ?: stringResource(R.string.off)
    SettingRow("KOReader", summary, onClick = { toggle(account == null) }) {
        Toggle(account != null, ::toggle, modifier = RowToggle)
    }
    if (open && account == null) KoreaderSheet { open = false }
}

@Composable
private fun KoreaderSheet(onDismiss: () -> Unit) {
    val viewModel = settingsViewModel()
    val (busy, error) = actionStatus(SettingsAction.KoreaderSignIn)
    var server by rememberSaveable { mutableStateOf(KOREADER_SERVER) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    val validServer = WEB_ADDRESS.matches(server.trim())
    val invalid = R.string.online_library_url_invalid.takeIf { !validServer }
    Sheet(onDismiss, stringResource(R.string.sign_in_to, "KOReader")) {
        Input(R.string.online_library_server_url, server, KeyboardType.Uri, invalid) {
            server = it
        }
        Input(R.string.online_library_username, username) { username = it }
        Input(R.string.online_library_password, password, KeyboardType.Password) {
            password = it
        }
        if (server.trim().startsWith("http://")) {
            val warning = stringResource(R.string.online_library_cleartext)
            Hint(warning, color = Look.colors.danger)
        }
        error?.let { Hint(it, color = Look.colors.danger) }
        ConfirmButtons(
            stringResource(R.string.sign_in),
            onDismiss,
            enabled =
            !busy && validServer && username.isNotBlank() && password.isNotEmpty(),
        ) { viewModel.connectKoreader(server, username, password) }
    }
}

@Composable
private fun ExportRow() {
    var open by rememberSaveable { mutableStateOf(false) }
    val hint = stringResource(R.string.export_as_hint)
    ActionRow(R.string.export_as, Icons.Rounded.Upload, hint) { open = true }
    if (!open) return
    Sheet({ open = false }, stringResource(R.string.export_as), padded = false) {
        CsvExportRow()
        NotesRows()
        WordsRow()
    }
}

@Composable
private fun NotesRows() {
    NotesRow(R.string.notes_markdown, SettingsAction.NotesExport, NotesFormat.Markdown)
    NotesRow(R.string.notes_readwise, SettingsAction.ReadwiseExport, NotesFormat.Readwise)
}

@Composable
private fun NotesRow(@StringRes title: Int, action: SettingsAction, format: NotesFormat) {
    val viewModel = settingsViewModel()
    FileRow(
        title,
        action,
        Icons.Rounded.Upload,
        CreateDocument(format.mimeType),
        notesFileName("shelf", format),
        R.string.notes_exported,
        R.string.export_failed,
    ) { viewModel.library.exportNotes(it, format) }
}

@Composable
private fun WordsRow() = FileRow(
    R.string.export_words,
    SettingsAction.WordsExport,
    Icons.Rounded.Upload,
    CreateDocument("text/csv"),
    "shelf-words.csv",
    R.string.done,
    R.string.export_failed,
    settingsViewModel().library::exportWords,
)

@Composable
private fun BackupRows() {
    val viewModel = settingsViewModel()
    FileRow(
        R.string.backup_export,
        SettingsAction.BackupExport,
        Icons.Rounded.Upload,
        CreateDocument("application/zip"),
        backupFile,
        R.string.backup_exported,
        R.string.export_failed,
        viewModel.library::exportTo,
    )
    RestoreRow()
}

@Composable
private fun RestoreRow() {
    val viewModel = settingsViewModel()
    FileRow(
        R.string.backup_import,
        SettingsAction.BackupImport,
        Icons.Rounded.Download,
        OpenDocument(),
        BACKUP_TYPES,
        R.string.backup_done,
        work = viewModel::restoreBackup,
    )
}

@Composable
private fun FolderRow(@StringRes title: Int, folder: String, choose: (Uri?) -> Unit) {
    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { it?.let(choose) }
    val off = stringResource(R.string.off)
    val summary = if (folder.isEmpty()) off else folderName(folder)
    SettingRow(stringResource(title), summary, onClick = { picker.launch(null) }) {
        val toggle = { on: Boolean -> if (on) picker.launch(null) else choose(null) }
        Toggle(folder.isNotEmpty(), toggle, modifier = RowToggle)
    }
}

private fun folderName(folder: String): String {
    val id = DocumentsContract.getTreeDocumentId(folder.toUri())
    return id.substringAfter(':').ifEmpty { id }
}

@Composable
private fun <I> FileRow(
    @StringRes title: Int,
    action: SettingsAction,
    icon: ImageVector,
    contract: ActivityResultContract<I, Uri?>,
    input: I,
    @StringRes success: Int,
    @StringRes failure: Int = R.string.backup_failed,
    work: suspend (Uri) -> Boolean,
) {
    val viewModel = settingsViewModel()
    val (_, status) = actionStatus(action)
    val launcher = rememberLauncherForActivityResult(contract) { uri ->
        uri?.let { viewModel.runFileAction(action, success, failure) { work(it) } }
    }
    ActionRow(title, icon, status) { launcher.launch(input) }
}

@Composable
private fun CsvImportRow() {
    val viewModel = settingsViewModel()
    val progress by viewModel.csvProgress.collectAsStateWithLifecycle()
    val report by viewModel.csvReport.collectAsStateWithLifecycle()
    val (_, csvStatus) = actionStatus(SettingsAction.CsvImport)
    val import = rememberLauncherForActivityResult(OpenDocument()) {
        it?.let(viewModel::importCsv)
    }
    val online = loadedSettings()?.onlineCatalogue == true
    val importHint =
        if (online) R.string.import_online_hint else R.string.import_from_hint
    val importStatus =
        progress?.let { stringResource(R.string.csv_progress, (it * 100).toInt()) }
            ?: csvStatus
            ?: apiText(importHint)
    ActionRow(
        R.string.import_from, Icons.Rounded.Download, importStatus, progress != null,
    ) { import.launch(arrayOf("*/*")) }
    report?.let { CsvReportDialog(it, viewModel::dismissCsvReport) }
}

@Composable
private fun CsvExportRow() {
    val viewModel = settingsViewModel()
    FileRow(
        R.string.csv_export,
        SettingsAction.CsvExport,
        Icons.Rounded.Upload,
        CreateDocument("text/csv"),
        csvFile,
        R.string.csv_exported,
        R.string.export_failed,
        viewModel.library::exportCsv,
    )
}

@Composable
private fun CsvReportDialog(report: CsvReport, onDismiss: () -> Unit) {
    val found = report.total - report.missing.size
    Sheet(onDismiss, stringResource(R.string.csv_imported)) {
        val summary = stringResource(R.string.csv_found, found, report.total)
        Text(summary, style = Look.type.body)
        if (report.missing.isNotEmpty()) {
            Eyebrow(stringResource(R.string.csv_missing), Modifier.padding(top = 6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                report.missing.forEach { Hint(it) }
            }
        }
        Pill(stringResource(R.string.done), Modifier.fillMaxWidth(), onClick = onDismiss)
    }
}

@Composable
fun UnreadableLibrary() {
    val viewModel = settingsViewModel()
    var isSure by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .safeDrawingPadding()
            .readable(),
        verticalArrangement = Arrangement.Center,
    ) {
        EmptyState(
            Icons.Rounded.ErrorOutline, stringResource(R.string.library_unreadable),
        )
        RestoreRow()
        val label = if (isSure) R.string.start_empty_sure else R.string.start_empty
        Pill(
            stringResource(label),
            Modifier.fillMaxWidth().padding(horizontal = ScreenPadding, vertical = 16.dp),
            kind = PillKind.Line,
            danger = isSure,
        ) { if (isSure) viewModel.startOver() else isSure = true }
    }
}
