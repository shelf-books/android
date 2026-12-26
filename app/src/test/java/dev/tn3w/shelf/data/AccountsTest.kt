// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import androidx.datastore.core.DataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun keysMoveOutOfTheBackedUpLibrary() = runBlocking {
        val account = koreaderAccount("https://sync.example", "ida", "oars")
        val old = Settings(dailyGoal = 7, coverProxyKey = "secret", koreader = account)
        val libraryFile = folder.root.resolve("library.json")
        libraryFile.writeText(json.encodeToString(LibraryState(settings = old)))
        val library = DataStoreFactory.create(
            JsonSerializer(LibraryState(), LibraryState.serializer()),
        ) { libraryFile }
        val accounts = DataStoreFactory.create(
            JsonSerializer(Accounts(), Accounts.serializer()),
            migrations = listOf(AccountsMigration(library)),
        ) { folder.root.resolve("accounts.json") }

        assertEquals(Accounts("secret", account), accounts.data.first())
        val stripped = library.data.first().settings
        assertEquals(Settings(dailyGoal = 7), stripped)
        assertEquals(old, stripped.with(accounts.data.first()))
        assertFalse("secret" in libraryFile.readText())
        assertFalse(account.key in libraryFile.readText())
        assertTrue("secret" in folder.root.resolve("accounts.json").readText())
    }
}
