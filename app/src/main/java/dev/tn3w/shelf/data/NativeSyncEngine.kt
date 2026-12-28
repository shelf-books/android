// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.content.Context
import android.os.Build
import android.util.Log

/** The engine shared with the desktop app. It stays open until the process ends. */
class NativeSyncEngine private constructor(private val handle: Long) : SyncEngine {
    override fun call(request: String) = call(handle, request)

    companion object {
        fun open(context: Context): NativeSyncEngine = try {
            System.loadLibrary("shelfsync")
            val directory = context.filesDir.resolve("sync").path
            NativeSyncEngine(open(context.applicationContext, directory, Build.MODEL))
        } catch (error: UnsatisfiedLinkError) {
            throw unavailable(error)
        } catch (error: RuntimeException) {
            throw unavailable(error)
        }

        private fun unavailable(error: Throwable): SyncException {
            Log.w("NativeSyncEngine", "Sync is not available", error)
            return SyncException(SyncError.Storage.word)
        }

        @JvmStatic
        private external fun open(context: Context, directory: String, name: String): Long

        @JvmStatic private external fun call(engine: Long, request: String): String
    }
}
