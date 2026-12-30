package com.eidric.imagetopdf.scanner.persistence

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Result of one local session write.
 *
 * [Written] is not necessarily a complete success: check both omission lists.
 * The caller must keep the session dirty when either list is non-empty, because
 * the on-disk snapshot then does not describe every page.
 */
internal sealed interface ScanSessionWriteResult {

    data class Written(
        /** The exact container text that was handed to storage. */
        val text: String,
        /** Pages whose identity could not be stored at all. */
        val omittedImageIds: List<Long>,
        /** Pages stored without their specification. */
        val omittedSpecImageIds: List<Long>
    ) : ScanSessionWriteResult

    /**
     * @property text the encoded snapshot that the caller may still hand to the
     *   system state layer. `null` only when encoding itself failed.
     */
    data class Failed(
        val cause: Exception?,
        val text: String? = null
    ) : ScanSessionWriteResult
}

/**
 * The low level, coroutine friendly key/value seam of [ScanSessionStore].
 *
 * It exists so the store's loss handling, its serialization and its concurrency
 * can be tested with a fake that fails on demand, without touching real
 * preferences.
 */
internal interface ScanSessionStorage {

    /** Reads the raw container text, or `null` when nothing was saved. */
    suspend fun read(): String?

    /** Writes the complete container; returns false when the write failed. */
    suspend fun write(text: String): Boolean

    /** Removes the stored container; returns false when the removal failed. */
    suspend fun clear(): Boolean
}

/**
 * Production storage: one entry in a private [SharedPreferences] file.
 *
 * This is deliberately the smallest Android persistence mechanism: no database,
 * no file cache and no image bytes. `commit()` is used instead of `apply()` so a
 * failed write is reported synchronously; the store always calls it on its IO
 * dispatcher.
 */
internal class SharedPreferencesScanSessionStorage(
    context: Context,
    preferencesName: String = PREFERENCES_NAME,
    private val key: String = SESSION_KEY
) : ScanSessionStorage {

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    override suspend fun read(): String? = preferences.getString(key, null)

    override suspend fun write(text: String): Boolean =
        preferences.edit().putString(key, text).commit()

    override suspend fun clear(): Boolean =
        preferences.edit().remove(key).commit()

    companion object {
        const val PREFERENCES_NAME: String = "scan_session"
        const val SESSION_KEY: String = "scan_session_v1"
    }
}

/**
 * Local, lightweight persistence of the scanner session.
 *
 * The store only moves a [PersistedScanSession] to and from storage; it never
 * interprets page state and never touches the image list owned by
 * `SelectedImagesState`. All operations are serialized with a [Mutex], so a
 * concurrent `flushNow()` and a debounced flush cannot interleave a read with a
 * half-written value.
 *
 * @property dispatcher the dispatcher used for the blocking storage call.
 */
internal class ScanSessionStore(
    private val storage: ScanSessionStorage,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    /** Production constructor: one private preferences file for the session. */
    constructor(context: Context) : this(SharedPreferencesScanSessionStorage(context))

    private val mutex = Mutex()

    /**
     * Reads the stored session.
     *
     * @return the session, or `null` when nothing was stored, the stored text is
     *   corrupt, or storage could not be read. A corrupt session is never
     *   allowed to crash the scanner; [PersistedScanSession.decode] is total.
     */
    suspend fun load(): PersistedScanSession? = withContext(dispatcher) {
        mutex.withLock {
            val text = try {
                storage.read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock null
            }
            PersistedScanSession.decode(text)
        }
    }

    /**
     * Encodes and writes [session].
     *
     * Encoding happens inside the store so the total length limit is checked on
     * the IO dispatcher. A single invalid/oversized page record is reported in
     * the result instead of failing the whole session.
     */
    suspend fun save(session: PersistedScanSession): ScanSessionWriteResult =
        withContext(dispatcher) {
            mutex.withLock {
                val encoding = try {
                    session.encode()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock ScanSessionWriteResult.Failed(e)
                }

                val written = try {
                    storage.write(encoding.text)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock ScanSessionWriteResult.Failed(e, encoding.text)
                }

                if (written) {
                    ScanSessionWriteResult.Written(
                        text = encoding.text,
                        omittedImageIds = encoding.omittedImageIds,
                        omittedSpecImageIds = encoding.omittedSpecImageIds
                    )
                } else {
                    ScanSessionWriteResult.Failed(cause = null, text = encoding.text)
                }
            }
        }

    /** Removes the stored session. Best effort by contract, like [save]. */
    suspend fun clear(): Boolean = withContext(dispatcher) {
        mutex.withLock {
            try {
                storage.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
    }
}
