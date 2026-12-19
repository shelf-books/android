package dev.tn3w.shelf.ui

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.Saved
import dev.tn3w.shelf.data.Settings
import dev.tn3w.shelf.data.Shelf

private const val REPOSITORY_URL = "https://github.com/shelf-books/android"
private const val FINISHED_BOOKS = 3
private const val DAYS_IN_USE = 7
private const val DAY_MILLIS = 86_400_000L

fun askForSupport(saved: List<Saved>, now: Long, asked: Boolean): Boolean {
    if (asked) return false
    if (saved.count { it.shelf == Shelf.Read } < FINISHED_BOOKS) return false
    val first = saved.minOfOrNull { it.added.takeIf { added -> added > 0 } ?: it.updated }
        ?: return false
    return now - first >= DAYS_IN_USE * DAY_MILLIS
}

@Composable
fun SupportRow() {
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.support_shelf)
    LinkRow(title, stringResource(R.string.support_shelf_hint)) { open = true }
    if (open) SupportSheet(null) { open = false }
}

@Composable
fun SupportPrompt(saved: List<Saved>?, settings: Settings, onAsked: () -> Unit) {
    var previous by remember { mutableStateOf<Int?>(null) }
    var asking by rememberSaveable { mutableStateOf(false) }
    val finished = saved?.count { it.shelf == Shelf.Read }
    LaunchedEffect(finished) {
        val before = previous
        previous = finished
        if (saved == null || before == null || finished == null || finished <= before) {
            return@LaunchedEffect
        }
        if (!askForSupport(saved, System.currentTimeMillis(), settings.supportAsked)) {
            return@LaunchedEffect
        }
        asking = true
        onAsked()
    }
    if (asking) SupportSheet(stringResource(R.string.support_prompt)) { asking = false }
}

@Composable
private fun SupportSheet(message: String?, onDismiss: () -> Unit) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    Sheet(onDismiss, stringResource(R.string.support_shelf)) {
        message?.let { Text(it, color = Look.colors.soft, style = Look.type.note) }
        SheetChoice(
            R.string.star_github,
            R.string.star_github_hint,
            Icons.Rounded.Star,
            onDismiss,
        ) { uri.openUri(REPOSITORY_URL) }
        SheetChoice(
            R.string.share_shelf,
            R.string.share_shelf_hint,
            Icons.Rounded.Share,
            onDismiss,
        ) { shareShelf(context) }
    }
}

private fun shareShelf(context: Context) {
    val text = context.getString(R.string.share_shelf_text, REPOSITORY_URL)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, null))
}
