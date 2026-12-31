// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.Manifest.permission.INTERNET
import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.buildChildDocumentsUriUsingTree
import android.provider.DocumentsContract.buildDocumentUriUsingTree
import android.provider.DocumentsContract.createDocument
import android.provider.DocumentsContract.deleteDocument
import android.provider.DocumentsContract.getTreeDocumentId
import android.provider.OpenableColumns
import android.provider.Settings.Secure
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.core.net.toUri
import dev.tn3w.shelf.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

val FONT_SCALES = 0.7f..1.8f
val SPACING_RANGE = 1.35f..1.8f
val PARAGRAPH_SPACING_RANGE = 0f..1f
val MARGIN_RANGE = 16..44

fun steppedFontScale(scale: Float, change: Float) =
    (((scale + change) * 10).roundToInt() / 10f).coerceIn(FONT_SCALES)

const val MAX_DAILY_GOAL = 500
const val MAX_YEARLY_GOAL = 999

enum class ThemeMode(@StringRes val label: Int) {
    System(R.string.theme_system),
    Light(R.string.theme_light),
    Dark(R.string.theme_dark),
}

enum class PageColor(@StringRes val label: Int) {
    Theme(R.string.page_app),
    Paper(R.string.page_paper),
    Night(R.string.page_night),
}

@Serializable
data class Settings(
    val onboarded: Boolean = false,
    val language: String = "",
    val suggestions: Boolean = true,
    val theme: ThemeMode = ThemeMode.System,
    val blackTheme: Boolean = false,
    val wallpaperColors: Boolean = true,
    val eInk: Boolean = false,
    val scanButton: Boolean = true,
    val dailyGoal: Int = 10,
    val yearlyGoal: Int = 0,
    val reminder: Boolean = false,
    val reminderTime: Int = 20 * 60,
    val fontScale: Float = 1f,
    val lineSpacing: Float = 1.55f,
    val paragraphSpacing: Float = 0f,
    val margin: Int = 28,
    val font: ReaderFont = ReaderFont.Serif,
    val justify: Boolean = false,
    val hyphenate: Boolean = true,
    val pageColor: PageColor = PageColor.Theme,
    val keepScreenOn: Boolean = true,
    val volumeKeys: Boolean = false,
    val scrollPages: Boolean = false,
    val autoScrollSpeed: Int = 4,
    val autoScrollStops: Boolean = false,
    val twoPages: Boolean = true,
    val rightToLeft: Boolean = false,
    val brightnessSwipe: Boolean = true,
    val speechRate: Float = 1f,
    val speechVoice: String = "",
    val characterVoices: Boolean = true,
    val skipSilence: Boolean = false,
    val volumeBoost: Boolean = false,
    val supportAsked: Boolean = false,
    val readerBrightness: Float? = null,
    val offline: Boolean = false,
    val bookDetails: Boolean = false,
    val onlineCatalogue: Boolean = false,
    val onlineRecommendations: Boolean = false,
    val bookApiUrl: String = "",
    val onlineCovers: Boolean = true,
    val coverProxy: Boolean = true,
    val coverProxyUrl: String = "",
    val coverProxyKey: String = "",
    val catalogueUpdates: Boolean = true,
    val checkUpdates: Boolean = true,
    val lastCatalogueCheck: Long = 0,
    val lastAppCheck: Long = 0,
    val availableUpdate: Release? = null,
    val catalogueSource: String = "",
    val providers: Set<String> = emptySet(),
    val defaultSource: String = "",
    val librarySort: LibrarySort = LibrarySort.Added,
    val libraryList: Boolean = false,
    val backupFolder: String = "",
    val watchFolder: String = "",
    val koreader: KoreaderAccount? = null,
)

@Serializable
data class Accounts(
    val coverProxyKey: String = "",
    val koreader: KoreaderAccount? = null,
)

internal val Settings.accounts get() = Accounts(coverProxyKey, koreader)

internal fun Settings.with(accounts: Accounts) =
    copy(coverProxyKey = accounts.coverProxyKey, koreader = accounts.koreader)

internal fun Settings.withoutAccounts() = with(Accounts())

fun storedLanguage(chosen: String, system: String) = if (chosen == system) "" else chosen

fun networkPermitted(context: Context) =
    context.checkSelfPermission(INTERNET) == PackageManager.PERMISSION_GRANTED

fun Settings.isOffline(context: Context) = offline || !networkPermitted(context)
