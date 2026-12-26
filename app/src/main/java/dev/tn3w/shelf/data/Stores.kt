// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import androidx.datastore.dataStoreFile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private const val LIBRARY_FILE = "library.json"
private const val READING_FILE = "reading.json"
private const val ACCOUNTS_FILE = "accounts.json"

internal class JsonSerializer<T>(
    override val defaultValue: T,
    private val serializer: KSerializer<T>,
) : Serializer<T> {
    override suspend fun readFrom(input: InputStream): T = try {
        json.decodeFromString(serializer, input.readBytes().decodeToString())
    } catch (error: IllegalArgumentException) {
        throw CorruptionException("unreadable library data", error)
    }

    override suspend fun writeTo(t: T, output: OutputStream) =
        output.write(json.encodeToString(serializer, t).toByteArray())
}

private val Context.libraryStore by dataStore(
    LIBRARY_FILE,
    JsonSerializer(LibraryState(), LibraryState.serializer()),
)

private val Context.readingStore by dataStore(
    READING_FILE,
    JsonSerializer(ReadingState(), ReadingState.serializer()),
)

// Kept apart because cloud backups include the library but must not include keys.
internal val Context.accountsStore by dataStore(
    ACCOUNTS_FILE,
    JsonSerializer(Accounts(), Accounts.serializer()),
    ReplaceFileCorruptionHandler { Accounts() },
    produceMigrations = { listOf(AccountsMigration(it.libraryStore)) },
)

internal fun Context.libraryFile() =
    StoredFile(libraryStore, dataStoreFile(LIBRARY_FILE), LibraryState())

internal fun Context.readingFile() =
    StoredFile(readingStore, dataStoreFile(READING_FILE), ReadingState())

internal class AccountsMigration(private val library: DataStore<LibraryState>) :
    DataMigration<Accounts> {
    private suspend fun stored() =
        library.data.orDefault(LibraryState()).first().settings.accounts

    override suspend fun shouldMigrate(currentData: Accounts) = stored() != Accounts()

    override suspend fun migrate(currentData: Accounts) = stored()

    override suspend fun cleanUp() =
        library.change { it.copy(settings = it.settings.withoutAccounts()) }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class StoredFile<T>(
    private val store: DataStore<T>,
    private val file: File,
    default: T,
) {
    private val restarts = MutableStateFlow(0)

    val data = restarts.flatMapLatest { store.data.orDefault(default) }

    val isUnreadable = restarts.flatMapLatest {
        store.data.map { false }.catch { error ->
            if (error !is IOException) throw error
            emit(error is CorruptionException)
        }
    }.distinctUntilChanged()

    /** Unlike [data], fails instead of pretending that unreadable data is empty. */
    suspend fun read() = store.data.first()

    suspend fun change(transform: suspend (T) -> T) = store.change(transform)

    suspend fun setAsideUnreadable() {
        if (!isUnreadable.first()) return
        val kept = file.resolveSibling("${file.name}.unreadable")
        file.copyTo(kept, overwrite = true)
        file.delete()
        restarts.update { it + 1 }
    }
}

internal fun <T> Flow<T>.orDefault(default: T) = catch {
    if (it !is IOException) throw it
    emit(default)
}

internal suspend fun <T> DataStore<T>.change(transform: suspend (T) -> T) {
    try {
        updateData { transform(it) }
    } catch (error: CorruptionException) {
        Log.w("Library", "kept unreadable data unchanged", error)
    }
}
