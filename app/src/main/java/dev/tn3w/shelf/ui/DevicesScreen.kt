// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val REFRESH_MILLIS = 2_000L
private const val IROH_URL = "https://www.iroh.computer"

// A password keyboard neither learns nor suggests the code.
private val CODE_KEYBOARD = KeyboardOptions(
    KeyboardCapitalization.Characters,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Password,
    imeAction = ImeAction.Done,
)

private val SyncError?.text
    @StringRes get() = when (this) {
        SyncError.WrongCode -> R.string.pairing_code_wrong
        SyncError.ClockOff -> R.string.clock_wrong
        else -> R.string.free_books_unreachable
    }

class DevicesViewModel(app: ShelfApp) : ShelfViewModel(app) {
    private val sync = app.librarySync
    val linkedCode = app.pairingCode
    var devices by mutableStateOf(emptyList<SyncDevice>())
        private set
    var code by mutableStateOf("")
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var scanning by mutableStateOf(false)

    fun enter(text: String) {
        code = text
        error = null
    }

    fun connect() {
        if (busy) return
        val valid = pairingCodeIn(code)
        error = when {
            valid == null -> R.string.pairing_code_wrong
            !networkAllowed -> R.string.offline_note
            else -> null
        }
        if (valid == null || error != null) return
        viewModelScope.launch {
            busy = true
            error = failureOf { it.pair(valid) }
            if (error == null) code = ""
            refresh()
            busy = false
        }
    }

    fun connectScanned(text: String) {
        scanning = false
        enter(text)
        connect()
    }

    /** Leaves connecting to the reader, as any website can open such a link. */
    fun enterLinked(text: String) {
        scanning = false
        enter(text)
        linkedCode.value = null
    }

    fun remove(device: SyncDevice) {
        viewModelScope.launch {
            error = failureOf { it.remove(device) }
            refresh()
        }
    }

    suspend fun keepRefreshing() {
        while (true) {
            refresh()
            delay(REFRESH_MILLIS)
        }
    }

    private suspend fun refresh() {
        failureOf { devices = it.devices() }
    }

    private suspend fun failureOf(work: suspend (LibrarySync) -> Unit) =
        withContext(Dispatchers.IO) {
            try {
                work(sync)
                null
            } catch (failure: SyncException) {
                failure.error.text
            }
        }
}

@Composable
internal fun DevicesScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::DevicesViewModel)
    LifecycleResumeEffect(viewModel) {
        val refreshing = lifecycleScope.launch { viewModel.keepRefreshing() }
        onPauseOrDispose { refreshing.cancel() }
    }
    val linkedCode by viewModel.linkedCode.collectAsStateWithLifecycle()
    LaunchedEffect(linkedCode) { linkedCode?.let(viewModel::enterLinked) }
    if (viewModel.scanning) {
        return PairingScan({ viewModel.scanning = false }, viewModel::connectScanned)
    }
    Readable {
        Column(Modifier.padding(top = statusBarHeight())) {
            BackBar(navigator::back)
            val scroll = Modifier.verticalScroll(rememberScrollState())
            Column(scroll.padding(bottom = bottomSpace())) {
                LargeTitle(stringResource(R.string.connect_computer))
                Devices(viewModel)
            }
        }
    }
}

@Composable
private fun Devices(viewModel: DevicesViewModel) {
    val uri = LocalUriHandler.current
    SettingsGroup { PairingRows(viewModel) }
    if (viewModel.devices.isNotEmpty()) {
        val now = currentMillis()
        SettingsGroup {
            viewModel.devices.forEach { DeviceRow(it, now) { viewModel.remove(it) } }
        }
    }
    SettingsGroup(hint = stringResource(R.string.sync_credit))
    LinkRow("iroh") { uri.openUri(IROH_URL) }
}

@Composable
private fun PairingRows(viewModel: DevicesViewModel) {
    val onScan = rememberScan(R.string.scan_code, needsModel = false) {
        viewModel.scanning = true
    }
    onScan?.let {
        ActionRow(R.string.scan_code, Icons.Rounded.QrCodeScanner, onClick = it)
    }
    Field(
        viewModel.code,
        viewModel::enter,
        Modifier.padding(horizontal = ScreenPadding, vertical = 10.dp),
        stringResource(R.string.pairing_code),
        error = viewModel.error?.let { stringResource(it) },
        keyboard = CODE_KEYBOARD,
        onDone = viewModel::connect,
    )
    ActionRow(
        R.string.connect_computer,
        Icons.Rounded.Add,
        busy = viewModel.busy,
        onClick = viewModel::connect,
    )
}

@Composable
private fun DeviceRow(device: SyncDevice, now: Long, onRemove: () -> Unit) {
    var removing by rememberSaveable(device.id) { mutableStateOf(false) }
    val remove = stringResource(R.string.remove)
    val state = when {
        device.clockOff -> stringResource(R.string.clock_wrong)
        device.connected -> stringResource(R.string.device_connected)
        device.seen > 0 -> relativeTime(device.seen, now)
        else -> null
    }
    SettingRow(device.name, state, Icons.Rounded.Computer) {
        IconAction(Icons.Rounded.Delete, "$remove: ${device.name}", Look.colors.soft) {
            removing = true
        }
    }
    if (!removing) return
    Sheet({ removing = false }, device.name) {
        ConfirmButtons(remove, { removing = false }, danger = true) {
            removing = false
            onRemove()
        }
    }
}
