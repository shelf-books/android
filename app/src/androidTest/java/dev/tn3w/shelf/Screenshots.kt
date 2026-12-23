package dev.tn3w.shelf

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
import android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.compose
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.rememberNavController
import coil3.imageLoader
import dev.tn3w.shelf.data.Books
import dev.tn3w.shelf.data.COVERS
import dev.tn3w.shelf.data.COVER_PROXY
import dev.tn3w.shelf.data.Catalogue
import dev.tn3w.shelf.data.Gray
import dev.tn3w.shelf.data.LocalBooks
import dev.tn3w.shelf.data.Scanner
import dev.tn3w.shelf.data.http
import dev.tn3w.shelf.data.json
import dev.tn3w.shelf.data.proxyCoverUrl
import dev.tn3w.shelf.ui.BookScreen
import dev.tn3w.shelf.ui.LocalSettings
import dev.tn3w.shelf.ui.Look
import dev.tn3w.shelf.ui.Marks
import dev.tn3w.shelf.ui.ReaderScreen
import dev.tn3w.shelf.ui.ScanScreen
import dev.tn3w.shelf.ui.ScanViewModel
import dev.tn3w.shelf.ui.ShelfTheme
import dev.tn3w.shelf.ui.WrappedScreen
import dev.tn3w.shelf.widget.WIDGETS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.Locale
import kotlin.math.abs

private const val INPUT = "/data/local/tmp/shelf-screenshots"
private const val WAIT_MILLIS = 20_000L
private const val SETTLE_MILLIS = 10_000L
private const val POLL_MILLIS = 40L
private const val SAMPLE_STEP = 8
private const val CALM_FRAMES = 2
private const val SCAN_WIDTH = 960
private const val SCAN_FRAMES = 6
private val COVER_WIDTHS = listOf(160, 320, 640)
private val PHOTO_WIDTHS = listOf(96, 192)
private const val SEAM_GAP = 56
private const val OVERSHOOT = 60
private const val SWIPE_START = 1900f
private const val SWIPE_STEPS = 20
private const val HOLD_MILLIS = 100L
private const val MOST_SWIPES = 5
private const val SLIDES = 10
private const val WIDGET_TOP = 300
private const val WIDGET_HEIGHT = 224
private val WIDGET_WIDTHS = listOf(0 to 172, 0 to 360, 1 to 172, 1 to 360, 2 to 265)
private val VisibleHeight = 780.dp

@Serializable
private data class Scene(val work: Int, val image: String)

@Serializable
private data class Cover(val work: Int, val number: Int, val image: String)

@Serializable
private data class Plan(
    val locale: String,
    val catalogue: String,
    val main: String,
    val reader: Int,
    val covers: List<Cover>,
    val photos: Map<Int, String>,
    val query: String,
    val results: List<String>,
    val book: Int,
    val year: Int,
    val whole: Boolean,
    val scenes: List<Scene>,
)

class Screenshots : Instrumentation() {
    private lateinit var arguments: Bundle
    private lateinit var activity: MainActivity
    private val app get() = targetContext.applicationContext as ShelfApp
    private val input by lazy { File(INPUT, arguments.getString("set")!!) }
    private val output by lazy {
        targetContext.externalCacheDir!!.resolve(input.name).apply {
            deleteRecursively()
            mkdirs()
        }
    }
    private val plan by lazy {
        json.decodeFromString<Plan>(input.resolve("plan.json").readText())
    }
    private val strings by lazy {
        val configuration = Configuration(targetContext.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(plan.locale))
        targetContext.createConfigurationContext(configuration)
    }

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun callApplicationOnCreate(app: Application) {
        val files = app.filesDir
        listOf("datastore", "books", "audio").forEach {
            files.resolve(it).deleteRecursively()
        }
        input.resolve("files").copyRecursively(files, overwrite = true)
        installPacks(files.resolve("catalogue"))
        app.getSystemService(LocaleManager::class.java).applicationLocales =
            LocaleList.forLanguageTags(plan.locale)
        super.callApplicationOnCreate(app)
    }

    private fun installPacks(target: File) {
        val packs = File(INPUT, "catalogue").listFiles().orEmpty()
            .filter { it.name.startsWith("${plan.catalogue}-") }
        val names = packs.map { it.name }.toSet()
        target.listFiles().orEmpty().filter { it.name !in names }
            .forEach { it.deleteRecursively() }
        packs.filter { target.resolve(it.name).length() != it.length() }
            .forEach { it.copyTo(target.resolve(it.name), overwrite = true) }
        val bundled = targetContext.assets.list("").orEmpty()
            .filter { it.endsWith(".bin") }
            .map { it.split("-").take(2).joinToString("-") }
        target.resolve("hidden.txt").writeText(bundled.joinToString("\n"))
    }

    override fun onStart() {
        cacheImages()
        if (arguments.getString("only") == "seed") return finish(Activity.RESULT_OK, null)
        val failure = runCatching(::shootAll).exceptionOrNull()
        val report = Bundle()
        failure?.let { report.putString("failure", "$it, on screen: ${texts()}") }
        finish(if (failure == null) Activity.RESULT_OK else 1, report)
    }

    private fun cacheImages() {
        targetContext.imageLoader.diskCache!!.clear()
        for ((work, number, image) in plan.covers) {
            val proxied = COVER_WIDTHS.map {
                proxyCoverUrl(COVER_PROXY, plan.catalogue, work, it)
            }
            store(File(INPUT, "classics/$image"), proxied + "$COVERS/b/id/$number-L.jpg")
        }
        for ((author, image) in plan.photos) {
            val addresses = PHOTO_WIDTHS.map { "$COVER_PROXY/a/$author/$it.avif" }
            store(File(INPUT, "authors/$image"), addresses)
        }
        val oldest = plan.covers.first().work
        val address = proxyCoverUrl(COVER_PROXY, plan.catalogue, oldest, COVER_WIDTHS[0])
        val kept = targetContext.imageLoader.diskCache!!.openSnapshot(address)
        checkNotNull(kept) { "too little space for all covers" }.close()
    }

    private fun store(file: File, addresses: List<String>) {
        val cache = targetContext.imageLoader.diskCache!!
        for (address in addresses) {
            val editor = cache.openEditor(address) ?: continue
            cache.fileSystem.write(editor.data) { write(file.readBytes()) }
            editor.commit()
        }
    }

    private fun localBooks() =
        runBlocking { app.books.filterIsInstance<LocalBooks>().first() }

    @Suppress("UNCHECKED_CAST")
    private fun showOnlyClassics() {
        val whole = localBooks().catalogue
        val catalogue = Catalogue(whole.language, whole.segments, whole.ranks)
        val visible = hidden(catalogue, "visible") as List<BitSet>
        catalogue.segments.zip(visible).forEach { (segment, works) ->
            val kept = BitSet()
            plan.covers.map {
                segment.localOf(it.work)
            }.filter { it >= 0 }.forEach(kept::set)
            works.and(kept)
        }
        (hidden(app, "_books") as MutableStateFlow<Books?>).value = LocalBooks(catalogue)
    }

    private fun hidden(owner: Any, name: String): Any = owner.javaClass
        .getDeclaredField(name)
        .apply { isAccessible = true }
        .get(owner)!!

    private fun shootAll() {
        showOnlyClassics()
        val intent = Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activity = startActivitySync(intent) as MainActivity
        awaitNode(plan.main)
        shoot("1_home")

        click(strings.getString(R.string.library))
        shoot("6_library")
        click(strings.getString(R.string.explore))
        awaitNode(strings.getString(R.string.genres))
        shoot("7_explore")

        click(strings.getString(R.string.search))
        type(plan.query)
        await("result") { nodes().firstOrNull { "${it.text}" in plan.results } }
        shoot("3_search")

        shootBook()
        val timer = strings.getString(R.string.sleep_timer)
        shootLow("2_reader", timer) { ReaderScreen(plan.reader, listen = true, it) }
        val close = strings.getString(R.string.close)
        shootLow("5_wrapped", close) { WrappedScreen(plan.year, it) }
        shootScan()
        if (plan.whole) {
            shootYear()
            shootWidgets()
        }
    }

    private fun shootYear() {
        show { WrappedScreen(plan.year, it) }
        val next = strings.getString(R.string.next_slide)
        repeat(SLIDES) { index ->
            val story = await(next) {
                nodes().firstOrNull { node -> node.actionList.any { it.label == next } }
            }
            shoot("year_$index")
            story.performAction(ACTION_CLICK)
        }
    }

    private fun shootWidgets() {
        val density = targetContext.resources.displayMetrics.density
        WIDGET_WIDTHS.forEachIndexed { index, (widget, width) ->
            val size = DpSize(width.dp, WIDGET_HEIGHT.dp)
            val views =
                runBlocking { WIDGETS[widget].compose(targetContext, size = size) }
            runOnMainSync {
                val frame = FrameLayout(activity)
                val bounds = FrameLayout.LayoutParams(
                    (width * density).toInt(), (WIDGET_HEIGHT * density).toInt(),
                )
                bounds.topMargin = WIDGET_TOP
                frame.addView(views.apply(activity, frame), bounds)
                activity.setContentView(frame)
            }
            shoot("widget_$index")
        }
    }

    private fun shootBook() {
        show { BookScreen(plan.book, "screenshot", it) }
        val heading = strings.getString(R.string.about_book)
        awaitNode(heading)
        val button = generateSequence(awaitNode(strings.getString(R.string.listen))) {
            it.parent
        }.first { it.isClickable }
        val top = settled()
        val cut = boundsOf(button).bottom
        val seam = cut + SEAM_GAP
        val start = (1..MOST_SWIPES).firstNotNullOfOrNull {
            swipeUp(topOf(heading)!! - seam + OVERSHOOT)
            settled()
            topOf(heading)?.takeIf { it <= seam }
        } ?: error("no description")
        val joined = top.copy(Bitmap.Config.ARGB_8888, true)
        val below = Rect(0, start, top.width, top.height)
        val target = Rect(0, seam, top.width, seam + below.height())
        val background = Paint().apply { color = joined.getPixel(0, cut) }
        Canvas(joined).run {
            drawRect(Rect(0, cut, top.width, seam), background)
            drawBitmap(settled(), below, target, null)
        }
        save("4_book", joined)
    }

    private fun boundsOf(node: AccessibilityNodeInfo) =
        Rect().apply(node::getBoundsInScreen)

    private fun topOf(label: String) = nodes()
        .firstOrNull { it.text?.toString() == label }
        ?.let { boundsOf(it).top }

    private fun swipeUp(distance: Int) {
        val began = SystemClock.uptimeMillis()
        fun touch(action: Int, moved: Int) {
            val y = SWIPE_START - moved
            val now = SystemClock.uptimeMillis()
            sendPointerSync(MotionEvent.obtain(began, now, action, 540f, y, 0))
        }
        touch(MotionEvent.ACTION_DOWN, 0)
        for (step in 1..SWIPE_STEPS) {
            touch(MotionEvent.ACTION_MOVE, distance * step / SWIPE_STEPS)
        }
        SystemClock.sleep(HOLD_MILLIS)
        touch(MotionEvent.ACTION_MOVE, distance)
        touch(MotionEvent.ACTION_UP, distance)
    }

    private fun shootLow(
        name: String,
        label: String,
        page: @Composable (Navigator) -> Unit,
    ) {
        if (plan.whole) {
            show(page = page)
            awaitNode(label)
            shoot("${name}_whole")
        }
        show(VisibleHeight, page = page)
        awaitNode(label)
        shoot(name)
    }

    private fun shootScan() {
        val books = localBooks()
        for (scene in plan.scenes) {
            val photo = BitmapFactory.decodeFile("$INPUT/tables/${scene.image}")
            val frame = grayOf(photo)
            val scanner = Scanner(books.catalogue, books.searcher, app.recognizer)
            if (scanner.look(frame).scores.maxByOrNull { it.value }?.key != scene.work) {
                continue
            }
            val step = (1..SCAN_FRAMES).firstNotNullOfOrNull {
                scanner.next(frame, tapped = true).takeIf { it.work == scene.work }
            } ?: continue
            val marks = Marks(
                step.dots, frame.width.toFloat(), frame.height.toFloat(),
            )
            val factory = viewModelFactory { initializer { ScanViewModel(app) } }
            lateinit var viewModel: ScanViewModel
            runOnMainSync {
                viewModel = ViewModelProvider(activity, factory)[ScanViewModel::class]
            }
            runBlocking { viewModel.scanner.filterNotNull().first() }
            runOnMainSync { viewModel.show(scene.work, photo, marks) }
            show { ScanScreen(it) }
            awaitNode(strings.getString(R.string.scan_again))
            shoot("8_scan")
            return output.resolve("8_scan.txt").writeText("${sheetTop()}")
        }
        error("no cover recognized")
    }

    private fun sheetTop() = nodes()
        .filter { !it.text.isNullOrBlank() }
        .map { boundsOf(it).top }
        .filter { it > activity.window.decorView.height / 2 }
        .min()

    private fun grayOf(photo: Bitmap): Gray {
        val height = SCAN_WIDTH * photo.height / photo.width
        val pixels = IntArray(SCAN_WIDTH * height)
        Bitmap.createScaledBitmap(photo, SCAN_WIDTH, height, true)
            .getPixels(pixels, 0, SCAN_WIDTH, 0, 0, SCAN_WIDTH, height)
        val gray = FloatArray(pixels.size) {
            val pixel = pixels[it]
            0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) +
                0.114f * Color.blue(pixel)
        }
        return Gray(SCAN_WIDTH, height, gray)
    }

    private fun show(height: Dp = Dp.Infinity, page: @Composable (Navigator) -> Unit) {
        val settings = runBlocking { app.library.settings.first() }
        runOnMainSync {
            activity.setContent {
                val controller = rememberNavController()
                val navigator = remember { Navigator(controller) }
                CompositionLocalProvider(LocalSettings provides settings) {
                    ShelfTheme(settings) {
                        Box(Modifier.fillMaxSize().background(Look.colors.paper)) {
                            Box(Modifier.heightIn(max = height).clipToBounds()) {
                                page(navigator)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo) {
            found += node
            for (index in 0 until node.childCount) node.getChild(index)?.let(::collect)
        }
        uiAutomation.clearCache()
        uiAutomation.rootInActiveWindow?.let(::collect)
        return found
    }

    private fun texts() = nodes().mapNotNull { it.text ?: it.contentDescription }

    private fun <T> await(what: String, find: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + WAIT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(POLL_MILLIS)
        }
        error("no $what")
    }

    private fun awaitNode(label: String) = await(label) {
        nodes().firstOrNull {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }
    }

    private fun click(label: String) {
        val target = generateSequence(awaitNode(label)) { it.parent }
            .firstOrNull { it.isClickable }
        checkNotNull(target) { "$label is not clickable" }.performAction(ACTION_CLICK)
    }

    private fun type(text: String) {
        val value = Bundle()
        value.putCharSequence(ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        await("text field") { nodes().firstOrNull { it.isEditable } }
            .performAction(ACTION_SET_TEXT, value)
    }

    private fun shoot(name: String) {
        save(name, settled())
    }

    private fun save(name: String, screen: Bitmap) {
        val pixels = ByteBuffer.allocate(screen.byteCount)
        screen.copyPixelsToBuffer(pixels)
        output.resolve("$name.rgba").writeBytes(pixels.array())
    }

    private fun settled(): Bitmap {
        val deadline = SystemClock.uptimeMillis() + SETTLE_MILLIS
        var previous = screenshot()
        var calm = 0
        while (calm < CALM_FRAMES && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(POLL_MILLIS)
            waitForIdleSync()
            val current = screenshot()
            val isCalm = isOnlineQuiet() &&
                isSame(previous, current)
            calm = if (isCalm) calm + 1 else 0
            previous = current
        }
        return previous
    }

    private fun isOnlineQuiet() =
        http.dispatcher.run { runningCallsCount() + queuedCallsCount() } == 0

    private fun screenshot() = uiAutomation.takeScreenshot()
        .copy(Bitmap.Config.ARGB_8888, false)

    private fun isSame(first: Bitmap, second: Bitmap): Boolean {
        val rows = 0 until first.height step SAMPLE_STEP
        val columns = 0 until first.width step SAMPLE_STEP
        val changed = rows.sumOf { y ->
            columns.count { x ->
                val before = Color.green(first.getPixel(x, y))
                abs(before - Color.green(second.getPixel(x, y))) > 24
            }
        }
        return changed < rows.count() * columns.count() / 500
    }
}
