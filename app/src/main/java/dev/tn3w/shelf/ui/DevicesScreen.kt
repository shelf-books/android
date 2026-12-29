// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.QrCode
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private const val REFRESH_MILLIS = 2_000L

/** Scanners need this much light around a code. */
private const val QUIET_MODULES = 4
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
    var offered by mutableStateOf<String?>(null)
        private set

    /** The name of a device that used the offered code and waits for an answer. */
    var guest by mutableStateOf<String?>(null)
        private set
    private var answer = CompletableDeferred<Boolean>()
    private var offer: Job? = null

    fun offer() {
        error = if (networkAllowed) null else R.string.offline_note
        if (error != null || offer?.isActive == true) return
        offer = viewModelScope.launch {
            try {
                error = failureOf { it.offer({ code -> offered = code }, ::ask) }
                refresh()
            } finally {
                offered = null
                guest = null
            }
        }
    }

    private suspend fun ask(name: String): Boolean {
        answer = CompletableDeferred()
        guest = name
        return answer.await()
    }

    fun allowGuest() {
        answer.complete(true)
        offered = null
        guest = null
    }

    fun stopOffering() {
        offer?.cancel()
    }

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
            } catch (_: IOException) {
                R.string.free_books_unreachable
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
                LargeTitle(stringResource(R.string.connect_device))
                Devices(viewModel)
            }
        }
    }
}

@Composable
private fun Devices(viewModel: DevicesViewModel) {
    val uri = LocalUriHandler.current
    SettingsGroup { PairingRows(viewModel) }
    viewModel.offered?.let { OfferedCode(it, viewModel) }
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
    val connect = nearby(viewModel::connect)
    val onScan = rememberScan(R.string.scan_code, needsModel = false) {
        viewModel.scanning = true
    }
    onScan?.let {
        ActionRow(R.string.scan_code, Icons.Rounded.QrCodeScanner, onClick = it)
    }
    val offer = nearby(viewModel::offer)
    ActionRow(R.string.show_code, Icons.Rounded.QrCode, onClick = offer)
    Field(
        viewModel.code,
        viewModel::enter,
        Modifier.padding(horizontal = ScreenPadding, vertical = 10.dp),
        stringResource(R.string.device_code),
        error = viewModel.error?.let { stringResource(it) },
        keyboard = CODE_KEYBOARD,
        onDone = connect,
    )
    ActionRow(
        R.string.connect_device,
        Icons.Rounded.Add,
        busy = viewModel.busy,
        onClick = connect,
    )
}

/** Runs [work] after asking for the local network. Without it, relays are still there. */
@Composable
private fun nearby(work: () -> Unit): () -> Unit {
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.BAKLAVA) return work
    val asking = rememberLauncherForActivityResult(RequestPermission()) { work() }
    return { asking.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
}

@Composable
private fun OfferedCode(code: String, viewModel: DevicesViewModel) {
    val name = viewModel.guest
    Sheet(viewModel::stopOffering, name ?: stringResource(R.string.connect_device)) {
        if (name != null) {
            val allow = stringResource(R.string.allow)
            ConfirmButtons(allow, viewModel::stopOffering) { viewModel.allowGuest() }
            return@Sheet
        }
        val text = code.chunked(4).joinToString("-")
        QrCode(PAIRING_LINK + code, Modifier.align(Alignment.CenterHorizontally))
        SelectionContainer(Modifier.align(Alignment.CenterHorizontally)) {
            Text(text, Modifier.padding(vertical = 18.dp), style = Look.type.title)
        }
    }
}

@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val modules = remember(text) { Encoder.encode(text, ErrorCorrectionLevel.M).matrix }
    // Also in a dark theme, as many scanners only read dark on light.
    Canvas(modifier.size(260.dp).background(Color.White)) {
        val side = size.width / (modules.width + 2 * QUIET_MODULES)
        for (index in 0 until modules.width * modules.height) {
            val (y, x) = index / modules.width to index % modules.width
            if (modules[x, y].toInt() != 1) continue
            val corner = Offset((x + QUIET_MODULES) * side, (y + QUIET_MODULES) * side)
            // A little larger, so no light line stays between two modules.
            drawRect(Color.Black, corner, Size(side + 0.5f, side + 0.5f))
        }
    }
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
    SettingRow(device.name, state, Icons.Rounded.Devices) {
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
