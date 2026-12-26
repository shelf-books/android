// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*

enum class OnlineFeature(
    @StringRes val title: Int,
    @StringRes val hint: Int,
    @StringRes val consent: Int,
) {
    Details(
        R.string.book_details,
        R.string.book_details_hint,
        R.string.book_details_sent,
    ),
    Catalogue(
        R.string.online_catalogue,
        R.string.online_catalogue_hint,
        R.string.online_catalogue_sent,
    ),
    Recommendations(
        R.string.online_recommendations,
        R.string.online_recommendations_hint,
        R.string.online_recommendations_sent,
    ),
    ;

    fun isOn(settings: Settings) = when (this) {
        Details -> settings.bookDetails
        Catalogue -> settings.onlineCatalogue
        Recommendations -> settings.onlineRecommendations
    }

    fun switch(settings: Settings, on: Boolean) = when (this) {
        Details -> settings.copy(bookDetails = on)
        Catalogue -> settings.copy(onlineCatalogue = on)
        Recommendations -> settings.copy(onlineRecommendations = on)
    }
}

private fun withoutScheme(address: String) = address.removePrefix("https://")

@Composable
fun apiText(@StringRes text: Int): String {
    val address = loadedSettings()?.bookApi() ?: BOOK_API
    return stringResource(text, withoutScheme(address).substringBefore('/'))
}

@Composable
fun ApiRow() {
    val (settings, update) = rememberSettings() ?: return
    var editing by rememberSaveable { mutableStateOf(false) }
    val address = withoutScheme(settings.bookApi())
    LinkRow(stringResource(R.string.book_api), address) { editing = true }
    if (!editing) return
    AddressSheet(
        R.string.book_api,
        R.string.book_api_hint,
        settings.bookApiUrl,
        BOOK_API,
        ::isValidProxy,
        onDismiss = { editing = false },
    ) { url -> update { it.copy(bookApiUrl = url.trimEnd('/')) } }
}

@Composable
fun OnlineSwitch(feature: OnlineFeature) {
    val (settings, update) = rememberSettings() ?: return
    var asking by rememberSaveable { mutableStateOf(false) }
    val offline = settings.isOffline(LocalContext.current)
    val hint = if (offline) R.string.online_needs_network else feature.hint
    val on = feature.isOn(settings)
    val enabled = on || !offline
    SettingRow(
        stringResource(feature.title),
        apiText(hint),
        enabled = enabled,
        onClick = { if (on) update { feature.switch(it, false) } else asking = true },
    ) { Toggle(on, null, enabled, RowToggle) }
    if (asking) ConsentSheet(feature) { asking = false }
}

@Composable
private fun ConsentSheet(feature: OnlineFeature, onDismiss: () -> Unit) {
    val (_, update) = rememberSettings() ?: return
    ConfirmSheet(
        stringResource(feature.title),
        apiText(feature.consent),
        stringResource(R.string.turn_on),
        onDismiss,
        danger = false,
    ) { update { feature.switch(it, true) } }
}

@Composable
fun onlineGenresNotice() = stringResource(R.string.online_genres)
    .takeIf { loadedSettings()?.onlineCatalogue == true }

@Composable
fun RecommendationConsent() {
    var asking by rememberSaveable { mutableStateOf(false) }
    val feature = OnlineFeature.Recommendations
    EmptyAction(
        Icons.Rounded.AutoAwesome,
        stringResource(feature.hint),
        stringResource(R.string.turn_on),
    ) { asking = true }
    if (asking) ConsentSheet(feature) { asking = false }
}
