// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.CAMERA
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CenterFocusWeak
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

private const val ANALYSIS_PIXELS = 1280 * 960
private const val PREVIEW_LIMIT = 1920
private const val TAP_MILLIS = 1000
private const val PATIENCE_MILLIS = 8000L

class Marks(val dots: List<Dot>, val width: Float, val height: Float)

class Found(
    val book: Book,
    val frame: Bitmap?,
    val marks: Marks,
    val savedBefore: Saved? = null,
)

class ScanViewModel(app: ShelfApp) : ShelfViewModel(app) {
    private val attempts = MutableStateFlow(0)
    private val warmRecognizer = flow { emit(recognizer.apply { warmUp() }) }
    val scanner = combine(books.filterNotNull(), warmRecognizer, attempts) {
            current,
            model,
            _,
        ->
        scannerOf(current, model)
    }.asState()

    private fun scannerOf(books: Books, model: Recognizer) = when (books) {
        is LocalBooks -> Scanner(books.catalogue, books.searcher, model) { books.others }

        is OnlineBooks -> {
            val reader = Reader(model, ScanSettings())
            OnlineScanner(books, onAnswer = ::showReachable, read = reader::read)
        }
    }

    private fun showReachable(reachable: Boolean) {
        failure = R.string.unreachable.takeUnless { reachable }
    }

    var found by mutableStateOf<Found?>(null)
        private set
    var frozen by mutableStateOf<Found?>(null)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    var paused by mutableStateOf(false)
        private set
    var changed by mutableStateOf<Found?>(null)
    var shelf by mutableStateOf(Shelf.Want)
        private set
    private val repeats = RepeatFilter()

    fun next(scanner: CoverScanner, frame: Gray, tapped: Boolean): Step<Int> {
        val step = scanner.next(frame, tapped)
        val work = step.found ?: return step
        val isRepeat = repeats.isRepeat(work)
        return if (isRepeat && !tapped) Step(null) else step
    }

    fun show(work: Int, frame: Bitmap?, marks: Marks): Boolean {
        val book = scanner.value?.book(work) ?: return false
        val before = saved.value?.firstOrNull { it.work == work }
        found = Found(book, frame, marks, before).also { frozen = it }
        return true
    }

    fun placeOn(chosen: Shelf) {
        val current = found ?: return
        shelf = chosen
        changed = current
        if (current.savedBefore != null) return place(current.book, chosen)
        detached { library.placeUndated(current.book, chosen) }
    }

    fun addPaper() {
        val current = found ?: return
        val target = shelf
        changed = current
        detached { library.addPaper(current.book, target) }
        scanAgain()
    }

    fun undo() {
        val undone = changed ?: return
        changed = null
        val before = undone.savedBefore ?: return place(undone.book, null)
        detached { library.edit(before.work) { before } }
    }

    fun unfreeze() {
        frozen = null
    }

    fun fail(@StringRes message: Int) {
        failure = message
    }

    fun scanAgain() {
        found = null
        repeats.resume()
        attempts.update { it + 1 }
    }

    fun leave() {
        found = null
        frozen = null
        changed = null
        paused = true
    }

    fun resume() {
        if (!paused) return
        paused = false
        scanAgain()
    }
}

@Composable
fun ScanScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::ScanViewModel)
    val scanner by viewModel.scanner.collectAsStateWithLifecycle()
    val saved by viewModel.saved.collectAsStateWithLifecycle()
    val found = viewModel.found
    val changed = saved?.firstOrNull { it.work == viewModel.changed?.book?.work }
        ?.takeIf { found == null }
    val haptics = LocalHapticFeedback.current
    var taps by remember { mutableIntStateOf(0) }
    var missed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.resume() }
    LaunchedEffect(taps) {
        if (taps == 0) return@LaunchedEffect
        delay(TAP_MILLIS + 500L)
        missed = viewModel.found == null
        delay(3000)
        missed = false
    }
    val hint = if (missed) R.string.scan_nothing else R.string.scan_hint
    val shown = (viewModel.failure ?: hint)
        .takeIf { found == null && changed == null && !viewModel.paused }

    CameraFrame(shown, navigator::back) {
        val current = scanner
        val ready = saved != null && !viewModel.paused
        if (found == null && current != null && ready) {
            CameraPreview(
                analyze = { frame, tapped -> viewModel.next(current, frame, tapped) },
                onFailed = viewModel::fail,
                onShown = viewModel::unfreeze,
                onTap = { taps++ },
            ) { work, frame, marks ->
                if (!viewModel.show(work, frame, marks)) return@CameraPreview
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
        viewModel.frozen?.let { Frozen(it) }
    }
    changed?.let { UndoChange(viewModel, it) }
    if (found == null) return
    ScanSheet(
        viewModel,
        found,
        saved?.firstOrNull { it.work == found.book.work },
        onSearch = {
            viewModel.leave()
            navigator.search()
        },
    ) { book, origin ->
        viewModel.leave()
        navigator.bookPage(book.work, origin)
    }
}

@Composable
private fun UndoChange(viewModel: ScanViewModel, entry: Saved) =
    Box(Modifier.fillMaxSize().navigationBarsPadding(), Alignment.BottomCenter) {
        Notice(
            "${entry.title} · ${placeOf(entry)}",
            stringResource(R.string.undo),
            onAction = viewModel::undo,
        ) { viewModel.changed = null }
    }

@Composable
private fun placeOf(entry: Saved): String {
    val labels = listOf(entry.shelf.label) + entry.formats.map { it.label }
    val lent = entry.lentTo.ifEmpty { null }?.let { stringResource(R.string.lent_to, it) }
    return (labels.map { stringResource(it) } + entry.lists + listOfNotNull(lent))
        .joinToString(" · ")
}

@Composable
internal fun PageScan(viewModel: ReaderViewModel) {
    val haptics = LocalHapticFeedback.current
    val scanner by produceState<PageScanner?>(null) { value = viewModel.pageScanner() }
    var hint by remember { mutableIntStateOf(R.string.find_page_hint) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val close = { viewModel.scanning = false }
    BackHandler(onBack = close)
    LaunchedEffect(scanner) {
        if (scanner == null) return@LaunchedEffect
        delay(PATIENCE_MILLIS)
        hint = R.string.scan_nothing
    }

    CameraFrame(failure ?: hint, close) {
        val current = scanner ?: return@CameraFrame
        CameraPreview(
            analyze = { frame, _ -> current.next(frame) },
            onFailed = { failure = it },
        ) { line, _, _ ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            viewModel.openAt(line)
        }
    }
}

@Composable
internal fun PairingScan(onBack: () -> Unit, onFound: (String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val reader = remember { BarcodeReader() }
    var hint by remember { mutableIntStateOf(R.string.pairing_code) }
    BackHandler(onBack = onBack)
    CameraFrame(hint, onBack) {
        CameraPreview(
            analyze = { frame, _ -> Step(reader.pairingCode(frame)) },
            onFailed = { hint = it },
        ) { code, _, _ ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onFound(code)
        }
    }
}

@Composable
private fun CameraFrame(
    @StringRes hint: Int?,
    onBack: () -> Unit,
    camera: @Composable () -> Unit,
) {
    LightBars()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        camera()
        TopShade()
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.padding(top = statusBarHeight())) { BackBar(onBack) }
        }
        if (hint != null) {
            Text(
                apiText(hint),
                Modifier.align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(32.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                Color.White,
                style = Look.type.label,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun TopShade() {
    val shade = listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent)
    Box(
        Modifier.fillMaxWidth()
            .height(statusBarHeight() + 72.dp)
            .background(Brush.verticalGradient(shade)),
    )
}

@Composable
private fun Frozen(found: Found) {
    found.frame?.let {
        val crop = ContentScale.Crop
        Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = crop)
    }
    val color = Look.colors.accent
    val marks = found.marks
    Canvas(Modifier.fillMaxSize()) {
        val scale = max(size.width / marks.width, size.height / marks.height)
        val left = (size.width - marks.width * scale) / 2
        val top = (size.height - marks.height * scale) / 2
        for (dot in marks.dots) {
            val center = Offset(left + dot.x * scale, top + dot.y * scale)
            drawCircle(Color.White, 4.dp.toPx(), center)
            drawCircle(color, 2.5.dp.toPx(), center)
        }
    }
}

@Composable
private fun <T : Any> CameraPreview(
    analyze: (Gray, Boolean) -> Step<T>,
    onFailed: (Int) -> Unit,
    onShown: () -> Unit = {},
    onTap: () -> Unit = {},
    onFound: (T, Bitmap?, Marks) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val haptics = LocalHapticFeedback.current
    val latest by rememberUpdatedState(onFound)
    val scanner by rememberUpdatedState(analyze)
    val view = remember { TextureView(context) }
    val camera = remember {
        val analyzeLatest = { frame: Gray, tapped: Boolean -> scanner(frame, tapped) }
        Camera(context, view, analyzeLatest, onFailed, onShown) { found, frame, marks ->
            latest(found, frame, marks)
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) camera.open()
            if (event == Lifecycle.Event.ON_PAUSE) camera.close()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            camera.close()
        }
    }
    val tap = Modifier.pointerInput(camera) {
        detectTapGestures {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            camera.capture()
            onTap()
        }
    }
    Box(Modifier.fillMaxSize().then(tap)) {
        AndroidView({ view }, Modifier.fillMaxSize())
    }
}

@Composable
private fun ScanSheet(
    viewModel: ScanViewModel,
    found: Found,
    entry: Saved?,
    onSearch: () -> Unit,
    onOpen: (Book, String) -> Unit,
) {
    val book = found.book
    val onAgain = viewModel::scanAgain
    val side = Modifier.padding(horizontal = ScreenPadding)
    CoverTheme(coverTone(book)) {
        Sheet(onAgain, padded = false) {
            BookListItem(book, "scan", shared = false, onOpen = onOpen)
            if (found.savedBefore != null && entry != null) InLibrary(entry, side)
            ShelfPicker(entry?.shelf, side, viewModel::placeOn)
            if (entry == null || BookFormat.Paper !in entry.formats) {
                val shelf = viewModel.shelf.label.takeIf { entry == null }
                val labels = listOfNotNull(shelf, BookFormat.Paper.label)
                Pill(
                    labels.map { stringResource(it) }.joinToString(" · "),
                    side.fillMaxWidth(),
                    Icons.Rounded.Add,
                    onClick = viewModel::addPaper,
                )
            }
            Row(side, Arrangement.spacedBy(12.dp)) {
                val half = Modifier.weight(1f)
                val line = PillKind.Line
                val search = stringResource(R.string.search)
                Pill(search, half, Icons.Rounded.Search, line, onClick = onSearch)
                val again = stringResource(R.string.scan_again)
                Pill(again, half, Icons.Rounded.CenterFocusWeak, line, onClick = onAgain)
            }
        }
    }
}

@Composable
private fun InLibrary(entry: Saved, modifier: Modifier) = Row(
    modifier.fillMaxWidth()
        .surface(Corners.well, Look.colors.wash)
        .padding(horizontal = 14.dp, vertical = 10.dp)
        .semantics(mergeDescendants = true) {},
    Arrangement.spacedBy(12.dp),
    Alignment.CenterVertically,
) {
    Icon(Icons.Rounded.CollectionsBookmark, null, tint = Look.colors.accent)
    Column {
        Text(stringResource(R.string.in_library), style = Look.type.label)
        Hint(placeOf(entry))
    }
}

private fun fourByThree(size: Size) = size.width * 3 == size.height * 4

private fun grayOf(image: Image): Gray {
    val plane = image.planes[0]
    val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return Gray.of(bytes, image.width, image.height, plane.rowStride)
}

private fun upright(dots: List<Dot>, frame: Gray, degrees: Int): Marks {
    val width = frame.width.toFloat()
    val height = frame.height.toFloat()
    val turned = dots.map {
        when (degrees) {
            90 -> Dot(height - it.y, it.x)
            180 -> Dot(width - it.x, height - it.y)
            270 -> Dot(it.y, width - it.x)
            else -> it
        }
    }
    if (degrees % 180 == 0) return Marks(turned, width, height)
    return Marks(turned, height, width)
}

private val cameraHandler by lazy {
    Handler(HandlerThread("camera").apply { start() }.looper)
}

private class Camera<T : Any>(
    private val context: Context,
    private val view: TextureView,
    private val analyze: (Gray, Boolean) -> Step<T>,
    private val onFailed: (Int) -> Unit,
    private val onShown: () -> Unit,
    private val onFound: (T, Bitmap?, Marks) -> Unit,
) : TextureView.SurfaceTextureListener {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val busy = AtomicBoolean(false)
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var surface: Surface? = null
    private var worker = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false
    private var degrees = 0
    private var generation = 0
    private var retried = false
    private var shown = false

    @Volatile
    private var tappedAt = 0L

    fun capture() {
        tappedAt = SystemClock.uptimeMillis()
    }

    fun open() {
        running = true
        shown = false
        if (!view.isAvailable) {
            view.surfaceTextureListener = this
            return
        }
        if (ContextCompat.checkSelfPermission(context, CAMERA) != PERMISSION_GRANTED) {
            return onFailed(R.string.camera_denied)
        }
        try {
            configure()
        } catch (_: CameraAccessException) {
            onFailed(R.string.camera_failed)
        }
    }

    private fun configure() {
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return
        val characteristics = manager.getCameraCharacteristics(id)
        val map =
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        degrees = (sensor - displayRotation() * 90 + 360) % 360
        val previews = map.getOutputSizes(SurfaceTexture::class.java)
        val preview = previews.filter { fourByThree(it) && it.width <= PREVIEW_LIMIT }
            .maxByOrNull { it.width } ?: previews.first()
        val analysis = map.getOutputSizes(ImageFormat.YUV_420_888).minBy {
            abs(it.width * it.height - ANALYSIS_PIXELS) +
                if (fourByThree(it)) 0 else 1_000_000
        }
        if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
        view.surfaceTexture?.setDefaultBufferSize(preview.width, preview.height)
        transform(preview)
        cameraHandler.post { start(id, analysis) }
    }

    fun close() {
        running = false
        retried = false
        worker.shutdown()
        cameraHandler.post(::stop)
    }

    private fun start(id: String, analysis: Size) {
        reader = ImageReader.newInstance(
            analysis.width, analysis.height, ImageFormat.YUV_420_888, 2,
        ).apply { setOnImageAvailableListener(::onImage, cameraHandler) }
        val callback = DeviceCallback(++generation)
        try {
            manager.openCamera(id, callback, cameraHandler)
        } catch (_: SecurityException) {
            view.post { onFailed(R.string.camera_denied) }
        } catch (_: CameraAccessException) {
            fail(callback.attempt)
        }
    }

    private fun fail(attempt: Int) {
        if (attempt != generation) return
        stop()
        view.post {
            if (!running) return@post
            if (retried) return@post onFailed(R.string.camera_failed)
            retried = true
            open()
        }
    }

    private fun stop() {
        generation++
        device?.close()
        reader?.close()
        surface?.release()
        device = null
        reader = null
        surface = null
    }

    inner class DeviceCallback(val attempt: Int) : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (attempt != generation) return camera.close()
            device = camera
            val preview = Surface(view.surfaceTexture).also { surface = it }
            val surfaces = listOfNotNull(preview, reader?.surface)
            val callback = SessionCallback(camera, surfaces)

            @Suppress("DEPRECATION")
            camera.createCaptureSession(surfaces, callback, cameraHandler)
        }

        override fun onDisconnected(camera: CameraDevice) = lost(camera)

        override fun onError(camera: CameraDevice, error: Int) = lost(camera)

        private fun lost(camera: CameraDevice) {
            camera.close()
            fail(attempt)
        }
    }

    private class SessionCallback(
        private val camera: CameraDevice,
        private val surfaces: List<Surface>,
    ) : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            val template = CameraDevice.TEMPLATE_PREVIEW
            val request = camera.createCaptureRequest(template).apply {
                surfaces.forEach(::addTarget)
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                )
            }
            runCatching { session.setRepeatingRequest(request.build(), null, null) }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) = session.close()
    }

    private fun onImage(source: ImageReader) {
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        if (!busy.compareAndSet(false, true)) return image.close()
        val frame = runCatching { image.use(::grayOf) }.getOrNull()
        if (frame == null) return busy.set(false)
        runCatching {
            worker.execute {
                if (running) analyzeFrame(frame)
                busy.set(false)
            }
        }.onFailure { busy.set(false) }
    }

    private fun analyzeFrame(frame: Gray) {
        val tapped = SystemClock.uptimeMillis() - tappedAt < TAP_MILLIS
        val step = analyze(frame, tapped)
        val found = step.found ?: return
        val marks = upright(step.dots, frame, degrees)
        view.post { finish(found, marks) }
    }

    private fun finish(found: T, marks: Marks) {
        if (!running) return
        val frame = snapshot()
        close()
        onFound(found, frame, marks)
    }

    private fun snapshot(): Bitmap? {
        val raw = view.bitmap ?: return null
        val frame = Bitmap.createBitmap(raw.width, raw.height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(frame).drawBitmap(raw, view.getTransform(null), null)
        raw.recycle()
        return frame
    }

    private fun displayRotation() = view.display?.rotation ?: Surface.ROTATION_0

    private fun transform(preview: Size) {
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        if (width == 0f || height == 0f) return
        val rotation = displayRotation()
        val centerX = width / 2
        val centerY = height / 2
        val matrix = Matrix()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val buffer = RectF(0f, 0f, preview.height.toFloat(), preview.width.toFloat())
            buffer.offset(centerX - buffer.centerX(), centerY - buffer.centerY())
            val screen = RectF(0f, 0f, width, height)
            matrix.setRectToRect(screen, buffer, Matrix.ScaleToFit.FILL)
            val scale = max(height / preview.height, width / preview.width)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate(90f * (rotation - 2), centerX, centerY)
        } else {
            val content = preview.height.toFloat() / preview.width
            val screen = width / height
            val stretch = content / screen
            matrix.setScale(max(stretch, 1f), max(1 / stretch, 1f), centerX, centerY)
            val turn = if (rotation == Surface.ROTATION_180) 180f else 0f
            matrix.postRotate(turn, centerX, centerY)
        }
        view.setTransform(matrix)
    }

    override fun onSurfaceTextureAvailable(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) {
        if (running) open()
    }

    override fun onSurfaceTextureSizeChanged(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (shown) return
        shown = true
        onShown()
    }
}
