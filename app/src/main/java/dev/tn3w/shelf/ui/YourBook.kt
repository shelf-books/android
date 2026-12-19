package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import java.time.LocalDate

private const val MAX_STARS = 5
private const val MAX_BORROWER_LENGTH = 40

private enum class Writing(
    @StringRes val title: Int,
    @StringRes val hint: Int,
    @StringRes val empty: Int,
) {
    Review(R.string.review, R.string.review_hint, R.string.write_review),
    Notes(R.string.notes, R.string.book_notes_hint, R.string.add_notes),
    ;

    fun of(saved: Saved) = if (this == Review) saved.review else saved.notes

    fun into(saved: Saved, text: String) =
        if (this == Review) saved.copy(review = text) else saved.copy(notes = text)
}

private enum class ReadingDate(@StringRes val label: Int, @StringRes val empty: Int) {
    Started(R.string.started_on, R.string.add_started),
    Finished(R.string.finished_on, R.string.add_finished),
}

@Composable
fun YourBookCard(
    entry: Saved,
    allLists: List<String>,
    onOpenList: (String) -> Unit,
    onLogPage: (Int) -> Unit,
    onEdit: ((Saved) -> Saved) -> Unit,
) {
    var loggingPage by rememberSaveable { mutableStateOf(false) }
    var writing by rememberSaveable { mutableStateOf<Writing?>(null) }
    var picking by rememberSaveable { mutableStateOf<ReadingDate?>(null) }
    var addingList by rememberSaveable { mutableStateOf(false) }
    var removingRead by rememberSaveable { mutableStateOf<Int?>(null) }
    var lending by rememberSaveable { mutableStateOf(false) }
    val reading = entry.shelf != Shelf.Want

    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = ScreenPadding)
            .surface()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (reading) RatingRow(entry, onEdit)
        Writing.entries.filter { it.of(entry).isNotBlank() }.forEach {
            WrittenText(it, entry) { writing = it }
        }
        YourChips(
            entry,
            onOpenList,
            onWrite = { writing = it },
            onPick = { picking = it },
            onRemoveRead = { removingRead = it },
            onFormat = { format -> onEdit { it.toggledFormat(format) } },
            onLogPage = { loggingPage = true },
            onLend = { lending = true },
        ) { addingList = true }
    }
    if (loggingPage) PageSheet(entry.page, onLogPage) { loggingPage = false }
    writing?.let { open ->
        WritingSheet(
            open,
            open.of(entry),
            onSave = { text -> onEdit { open.into(it, text) } },
            onDismiss = { writing = null },
        )
    }
    picking?.let { DatePicking(it, entry, onEdit) { picking = null } }
    removingRead?.let { RemoveRead(entry, it, onEdit) { removingRead = null } }
    if (lending) LendSheet(entry, onEdit) { lending = false }
    if (addingList) {
        ListSheet(
            entry.lists,
            allLists,
            onToggle = { name ->
                onEdit { it.copy(lists = toggledList(it.lists, name)) }
            },
            onDismiss = { addingList = false },
        )
    }
}

@Composable
private fun RatingRow(entry: Saved, onEdit: ((Saved) -> Saved) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StarRating(entry.rating, Modifier.weight(1f)) { stars ->
            onEdit { it.copy(rating = if (it.rating == stars) 0 else stars) }
        }
        entry.daysToFinish()?.let { Hint(stringResource(R.string.read_in, days(it))) }
    }
}

@Composable
private fun FormatChips(
    entry: Saved,
    onFormat: (BookFormat) -> Unit,
    onLogPage: () -> Unit,
) {
    val owned = entry.owned()
    BookFormat.entries.forEach { format ->
        val selected = format in owned
        val icon = if (selected) Icons.Rounded.Check else Icons.Rounded.Book
        Tag(stringResource(format.label), selected = selected, icon = icon) {
            onFormat(format)
        }
    }
    if (BookFormat.Paper !in owned || entry.shelf != Shelf.Reading) return
    val page = entry.page.takeIf { it > 0 }
        ?.let { stringResource(R.string.page_number, it) }
        ?: stringResource(R.string.log_page)
    Tag(page, icon = Icons.Rounded.Bookmark, onClick = onLogPage)
}

@Composable
private fun LendChip(entry: Saved, onLend: () -> Unit) {
    if (!entry.isLent && BookFormat.Paper !in entry.owned()) return
    val label = entry.lentTo.ifEmpty { null }
        ?.let { stringResource(R.string.lent_to, it) }
        ?: stringResource(R.string.lend)
    Tag(label, selected = entry.isLent, icon = Icons.Rounded.Handshake, onClick = onLend)
}

@Composable
private fun LendSheet(
    entry: Saved,
    onEdit: ((Saved) -> Saved) -> Unit,
    onDismiss: () -> Unit,
) {
    if (entry.isLent) {
        val day = entry.lentDay()?.let { dateLabel(it) }.orEmpty()
        return ConfirmSheet(
            stringResource(R.string.lent_to, entry.lentTo),
            stringResource(R.string.lent_since, day),
            stringResource(R.string.returned),
            onDismiss,
            danger = false,
        ) { onEdit(Saved::returned) }
    }
    PromptSheet(
        stringResource(R.string.lend),
        "",
        onDismiss,
        hint = stringResource(R.string.lend_hint),
        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        clean = { it.take(MAX_BORROWER_LENGTH) },
        valid = { it.isNotBlank() },
    ) { name -> onEdit { it.lent(name, System.currentTimeMillis()) } }
}

@Composable
private fun PageSheet(page: Int, onLog: (Int) -> Unit, onDismiss: () -> Unit) =
    PromptSheet(
        stringResource(R.string.current_page),
        page.takeIf { it > 0 }?.toString().orEmpty(),
        onDismiss,
        text = stringResource(R.string.log_page_hint),
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
        clean = { it.filter(Char::isDigit).take(5) },
        valid = { it.isNotEmpty() },
    ) { onLog(it.toInt()) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun YourChips(
    entry: Saved,
    onOpenList: (String) -> Unit,
    onWrite: (Writing) -> Unit,
    onPick: (ReadingDate) -> Unit,
    onRemoveRead: (Int) -> Unit,
    onFormat: (BookFormat) -> Unit,
    onLogPage: () -> Unit,
    onLend: () -> Unit,
    onAddList: () -> Unit,
) {
    val dates = when (entry.shelf) {
        Shelf.Want -> emptyMap()

        Shelf.Reading, Shelf.Abandoned -> mapOf(ReadingDate.Started to entry.startedOn())

        Shelf.Read -> mapOf(
            ReadingDate.Started to entry.startedOn(),
            ReadingDate.Finished to entry.finishedOn(),
        )
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        dates.forEach { (date, day) ->
            val label = day?.let { "${stringResource(date.label)} · ${dateLabel(it)}" }
                ?: stringResource(date.empty)
            Tag(label, icon = Icons.Rounded.Event) { onPick(date) }
        }
        entry.reads().dropLast(1).forEachIndexed { index, read ->
            val day = read.finishedOn()?.let { dateLabel(it) }
            val label = "${stringResource(R.string.earlier_read)} · $day"
            Tag(label, icon = Icons.Rounded.History) { onRemoveRead(index) }
        }
        FormatChips(entry, onFormat, onLogPage)
        LendChip(entry, onLend)
        entry.lists.forEach { name ->
            Tag(name, icon = Icons.AutoMirrored.Rounded.Label) { onOpenList(name) }
        }
        Writing.entries.filter { it.of(entry).isBlank() }.forEach {
            Tag(stringResource(it.empty), icon = Icons.Rounded.EditNote) { onWrite(it) }
        }
        val list = R.string.edit_lists.takeIf { entry.lists.isNotEmpty() }
            ?: R.string.add_to_list
        val add = Icons.AutoMirrored.Rounded.PlaylistAdd
        Tag(stringResource(list), icon = add, onClick = onAddList)
    }
}

@Composable
private fun StarRating(rating: Int, modifier: Modifier, onRate: (Int) -> Unit) {
    val colors = Look.colors
    Row(modifier.offset(x = (-10).dp)) {
        (1..MAX_STARS).forEach { stars ->
            val filled = stars <= rating
            IconAction(
                if (filled) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                stringResource(R.string.rate_stars, stars),
                tint = if (filled) colors.accent else colors.faint,
            ) { onRate(stars) }
        }
    }
}

@Composable
private fun WrittenText(writing: Writing, saved: Saved, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Eyebrow(stringResource(writing.title))
        val text = writing.of(saved)
        Text(text, style = Look.type.body, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DatePicking(
    date: ReadingDate,
    entry: Saved,
    onEdit: ((Saved) -> Saved) -> Unit,
    onDismiss: () -> Unit,
) {
    val today = LocalDate.now()
    val started = entry.startedOn()
    val finished = entry.finishedOn()
    val title = stringResource(date.label)
    when (date) {
        ReadingDate.Started -> DateSheet(
            title,
            started ?: finished ?: today,
            LocalDate.of(1900, 1, 1)..(finished ?: today),
            onDismiss,
        ) { day -> onEdit { it.copy(started = millisOf(day)) } }

        ReadingDate.Finished -> DateSheet(
            title,
            finished ?: today,
            (started ?: LocalDate.of(1900, 1, 1))..today,
            onDismiss,
        ) { day -> onEdit { it.copy(finished = millisOf(day)) } }
    }
}

@Composable
private fun RemoveRead(
    entry: Saved,
    index: Int,
    onEdit: ((Saved) -> Saved) -> Unit,
    onDismiss: () -> Unit,
) {
    if (index >= entry.pastReads.size) return
    val day = entry.reads()[index].finishedOn()?.let { dateLabel(it) }
    ConfirmSheet(
        stringResource(R.string.remove_read),
        stringResource(R.string.remove_read_confirm, day.orEmpty()),
        stringResource(R.string.remove),
        onDismiss,
    ) {
        onEdit {
            it.copy(pastReads = it.pastReads.filterIndexed { at, _ -> at != index })
        }
    }
}

@Composable
private fun WritingSheet(
    writing: Writing,
    text: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by rememberSaveable(writing) { mutableStateOf(text) }
    val focus = remember { FocusRequester() }
    fun close() {
        if (draft.trim() != text) onSave(draft.trim())
        onDismiss()
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Sheet(::close, stringResource(writing.title)) {
        Field(
            draft,
            { draft = it },
            Modifier.focusRequester(focus),
            hint = stringResource(writing.hint),
            lines = 5..12,
            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp), Look.colors.faint)
            Spacer(Modifier.weight(1f))
            Pill(stringResource(R.string.done), onClick = ::close)
        }
    }
}
