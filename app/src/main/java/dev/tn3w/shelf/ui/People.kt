// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.Passage
import dev.tn3w.shelf.data.Person

@Composable
fun PeopleList(people: List<Person>?, onOpen: (Passage) -> Unit) {
    if (people == null) return LoadingBar()
    if (people.isEmpty()) {
        val empty = stringResource(R.string.characters_empty)
        return EmptyState(Icons.Rounded.Groups, empty)
    }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    LazyColumn {
        item {
            val side = Modifier.padding(horizontal = ScreenPadding, vertical = 8.dp)
            Hint(stringResource(R.string.characters_hint), side)
        }
        items(people, key = { it.name }) { person ->
            Column(Modifier.animateContentSize()) {
                LinkRow(person.name) {
                    opened = person.name.takeIf { it != opened }
                }
                if (opened == person.name) Appearances(person, onOpen)
            }
        }
    }
}

@Composable
private fun Appearances(person: Person, onOpen: (Passage) -> Unit) {
    val side = Modifier.padding(horizontal = ScreenPadding, vertical = 4.dp)
    Eyebrow(stringResource(R.string.first_appearance), side)
    PassageRow(person.first, onOpen)
    if (person.latest.isEmpty()) return
    Eyebrow(stringResource(R.string.latest_passages), side)
    person.latest.forEach { PassageRow(it, onOpen) }
}

@Composable
private fun PassageRow(passage: Passage, onOpen: (Passage) -> Unit) = Text(
    passage.text,
    Modifier.fillMaxWidth()
        .clickable { onOpen(passage) }
        .padding(horizontal = ScreenPadding, vertical = 10.dp),
    Look.colors.soft,
    style = Look.type.body,
    maxLines = 4,
    overflow = TextOverflow.Ellipsis,
)
