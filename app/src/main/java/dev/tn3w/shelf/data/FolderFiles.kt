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

internal fun rootOf(tree: Uri) = buildDocumentUriUsingTree(tree, getTreeDocumentId(tree))

private fun Context.childrenOf(
    tree: Uri,
    parent: String,
): List<Triple<String, String, String>> {
    val children = buildChildDocumentsUriUsingTree(tree, parent)
    val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
    )
    return contentResolver.query(children, columns, null, null, null)?.use { cursor ->
        generateSequence { cursor.takeIf { it.moveToNext() } }
            .map { Triple(it.getString(0), it.getString(1), it.getString(2)) }
            .toList()
    }.orEmpty()
}

internal fun Context.documentsIn(tree: Uri): Map<String, Uri> =
    childrenOf(tree, getTreeDocumentId(tree)).associate { (id, name) ->
        name to buildDocumentUriUsingTree(tree, id)
    }

data class FolderFile(val uri: String, val name: String, val folder: String) {
    val extension get() = name.substringAfterLast('.', "").lowercase()
}

internal fun Context.filesIn(
    tree: Uri,
    parent: String = getTreeDocumentId(tree),
    folder: String = "",
): List<FolderFile> {
    val visible = childrenOf(tree, parent)
        .filterNot { (_, name) -> name.startsWith('.') }
    return visible.flatMap { (id, name, type) ->
        val isFolder = type == Document.MIME_TYPE_DIR
        if (isFolder) return@flatMap filesIn(tree, id, "$folder/$name")
        listOf(FolderFile(buildDocumentUriUsingTree(tree, id).toString(), name, folder))
    }
}

private fun audiobookKey(file: FolderFile) =
    if (file.folder.isEmpty() || file.extension == "m4b") file.uri else file.folder

internal fun folderImports(
    files: List<FolderFile>,
    known: Set<String>,
): List<List<FolderFile>> {
    val books = files.filter { it.uri !in known && it.extension in READABLE_EXTENSIONS }
    val audiobooks = files
        .filter { it.extension in AUDIO_EXTENSIONS }
        .groupBy(::audiobookKey)
        .values
        .filter { tracks -> tracks.any { it.uri !in known } }
    return books.map(::listOf) + audiobooks
}
