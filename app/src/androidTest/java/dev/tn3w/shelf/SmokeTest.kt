// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.FrameLayout
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.glance.appwidget.compose
import dev.tn3w.shelf.data.LibraryState
import dev.tn3w.shelf.data.Settings
import dev.tn3w.shelf.data.json
import dev.tn3w.shelf.data.openDocument
import dev.tn3w.shelf.widget.WIDGETS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.time.Duration.Companion.seconds

private const val TITLE = "The Quiet Ferry"
private const val SENTENCE = "Nobody at the landing remembered the first crossing."

/** Run by scripts/smoke_test.py, which installs the app again before "after update". */
class SmokeTest : AppInstrumentation() {
    private val library get() = app.library
    private val isUpdated get() = arguments.getString("after") == "update"
    private val backup get() = targetContext.filesDir.resolve("smoke.zip").toUri()

    override fun callApplicationOnCreate(app: Application) {
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "deletes the library" }
        if (!isUpdated) seedDamagedReading(app.filesDir)
        super.callApplicationOnCreate(app)
    }

    private fun seedDamagedReading(files: File) {
        listOf("books", "datastore").forEach { files.resolve(it).deleteRecursively() }
        val stores = files.resolve("datastore").apply { mkdirs() }
        val settings = Settings(onboarded = true, offline = true)
        val library = json.encodeToString(LibraryState(settings = settings))
        stores.resolve("library.json").writeText(library)
        stores.resolve("reading.json").writeText("""{"progress":{"1":""")
    }

    override fun onStart() {
        val failure = runCatching { if (isUpdated) checkKept() else checkAll() }
            .onFailure { Log.e("SmokeTest", "failed", it) }
            .exceptionOrNull()
        val report = Bundle()
        failure?.let { report.putString("failure", "$it, on screen: ${texts()}") }
        finish(if (failure == null) Activity.RESULT_OK else 1, report)
    }

    private fun launch() = startActivitySync(
        Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    private fun label(id: Int) = targetContext.getString(id)

    private fun checkAll() {
        val activity = launch()
        recoverFromDamage()
        importSeveralBooks()
        val work = importBook()
        app.open(work)
        awaitText(SENTENCE)
        restoreDeletedBook(work)
        readAloud(work)
        drawWidgets(activity)
    }

    private fun recoverFromDamage() {
        awaitNode(label(R.string.library_unreadable))
        check(!runBlocking { library.exportTo(backup) }) { "damaged data was backed up" }
        click(label(R.string.start_empty))
        click(label(R.string.start_empty_sure))
        awaitNode(label(R.string.home))
    }

    private fun importSeveralBooks() = runBlocking {
        val names = listOf("First Harbour", "Second Harbour")
        val files = names.map { targetContext.cacheDir.resolve("$it.md") }
        files.forEach { it.writeText("# ${it.nameWithoutExtension}\n\n$SENTENCE\n") }
        val uris = files.map { it.toUri() }
        check(library.importFiles(uris) { _, _ -> null }) { "books not imported" }
        val books = withTimeout(10.seconds) {
            library.saved.first { saved -> saved.map { it.title }.containsAll(names) }
        }
        val broken = targetContext.cacheDir.resolve("photo.jpg").toUri()
        check(!library.importFiles(uris + broken) { _, _ -> null }) { "failure hidden" }
        books.forEach { library.deleteBook(it.work) }
    }

    private fun importBook(): Int {
        val file = targetContext.cacheDir.resolve("$TITLE.md")
        file.writeText("# Chapter 1\n\n$SENTENCE\n\n# Chapter 2\n\nIt rained.\n")
        val work = runBlocking { library.importFile(file.toUri()) { _, _ -> null } }
        return checkNotNull(work) { "book not imported" }
    }

    private fun restoreDeletedBook(work: Int) = runBlocking {
        check(library.exportTo(backup)) { "backup failed" }
        library.deleteBook(work)
        check(!library.hasText(work)) { "book not deleted" }
        check(library.importFrom(backup)) { "restore failed" }
        check(library.hasText(work)) { "book not restored" }
    }

    private fun readAloud(work: Int) {
        val source = runBlocking {
            val progress = checkNotNull(library.progressOf(work))
            val document = openDocument(
                library.bookFile(progress.file),
            )
            checkNotNull(document.use { sourceOf(it, progress) }) { "nothing to read" }
        }
        runBlocking(Dispatchers.Main) {
            app.narrator.open(work, TITLE, source)
            app.narrator.play()
        }
        await("speech past the first passage") {
            app.narrator.state.value.takeIf { it.index > 0 }
        }
        runBlocking(Dispatchers.Main) { app.narrator.stop() }
    }

    private fun drawWidgets(activity: Activity) = WIDGETS.forEach { widget ->
        val views = runBlocking {
            widget.compose(targetContext, size = DpSize(360.dp, 224.dp))
        }
        runOnMainSync { views.apply(activity, FrameLayout(activity)) }
    }

    private fun checkKept() {
        launch()
        awaitNode(label(R.string.home))
        val saved = runBlocking { library.saved.first() }.single()
        check(saved.title == TITLE) { "lost after the update: $saved" }
        app.open(saved.work)
        awaitText(SENTENCE)
    }

    private fun awaitText(text: String) = await(text) {
        nodes().firstOrNull { it.text?.contains(text) == true }
    }
}
