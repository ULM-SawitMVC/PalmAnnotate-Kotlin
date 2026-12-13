package dev.sawitulm.palmannotate.data.storage

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val SAF_MIME_TYPE_DIR = "vnd.android.document/directory"
internal const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

internal interface SafDocHandle {
    val documentId: String
}

internal data class SafChildEntry(
    val documentId: String,
    val document: SafDocHandle,
    val mimeType: String,
    val sizeBytes: Long? = null,
) {
    val isDirectory: Boolean get() = mimeType == SAF_MIME_TYPE_DIR
}

internal sealed interface SafChildListing {
    data class Success(val children: MutableMap<String, SafChildEntry>) : SafChildListing
    data class Error(val cause: Throwable) : SafChildListing
}

internal sealed interface SafSingleDocResult {
    data class Found(val entry: SafChildEntry, val displayName: String) : SafSingleDocResult
    data object Missing : SafSingleDocResult
    data class Error(val cause: Throwable) : SafSingleDocResult
}

internal interface SafBackend {
    fun isFolderAccessible(treeKey: String): Boolean
    fun isExternalStorageTree(treeKey: String): Boolean = false
    fun rootDirectory(treeKey: String): SafDocHandle?
    fun listChildren(treeKey: String, dir: SafDocHandle): SafChildListing
    fun queryDocument(treeKey: String, documentId: String): SafSingleDocResult =
        SafSingleDocResult.Error(UnsupportedOperationException("Direct document query unsupported"))
    fun treeDirectoryHandle(treeKey: String, child: SafChildEntry): SafDocHandle
    fun createDirectory(parent: SafDocHandle, name: String): SafDocHandle?
    fun createFile(parent: SafDocHandle, mimeType: String, name: String): SafDocHandle?
    fun displayName(doc: SafDocHandle): String?
    fun length(doc: SafDocHandle): Long
    fun delete(doc: SafDocHandle): Boolean
    fun openInputStream(doc: SafDocHandle): InputStream?
    fun openOutputStream(doc: SafDocHandle, mode: String? = null): OutputStream?
}

internal class SafMirrorCore(
    private val backend: SafBackend,
    private val logWarn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    companion object {
        private const val DIRECT_PROBE_MAX_PATHS_PER_DIR = 32
        private const val IO_STRIPE_COUNT = 64
    }

    private enum class DirectProbeCapability { UNKNOWN, SUPPORTED, UNSUPPORTED }

    private class BatchContext(val treeKey: String) {
        var depth: Int = 1
        /** Directories freshly queried via listChildren in this batch (invalidated on delete). */
        val freshDirs = HashSet<String>()
    }

    private sealed interface ProbeDir {
        data class Found(val document: SafDocHandle) : ProbeDir
        data object Missing : ProbeDir
        data class Error(val cause: Throwable) : ProbeDir
    }

    private sealed interface DirectChildLookup {
        data class Found(val entry: SafChildEntry) : DirectChildLookup
        data object Absent : DirectChildLookup
        data object Fallback : DirectChildLookup
    }

    private sealed interface LookupOutcome {
        data class Handle(val doc: SafDocHandle) : LookupOutcome
        data object AbsentCached : LookupOutcome
        data object AbsentFresh : LookupOutcome
        data class Inaccessible(val cause: Throwable) : LookupOutcome
    }

    private sealed interface StreamOutcome<out T> {
        data class Success<T>(val value: T) : StreamOutcome<T>
        data object Absent : StreamOutcome<Nothing>
        data class Inaccessible(val cause: Throwable) : StreamOutcome<Nothing>
    }

    private val dirCache = HashMap<String, SafDocHandle>()
    /** Complete per-directory child map; inserted only from full listings and mutated O(1) under cacheLock. */
    private val childCache = HashMap<String, MutableMap<String, SafChildEntry>>()
    /** Single-file handle cache; never trusted as proof of absence, evicted on stale I/O failure. */
    private val fileHandleCache = HashMap<String, SafChildEntry>()
    private val directProbeState = HashMap<String, DirectProbeCapability>()
    /** Guards cache and provider metadata; never held across file stream I/O. */
    private val cacheLock = Any()
    /** Striped per-path I/O locks (strict lock order: always acquire ioStripe BEFORE cacheLock). */
    private val ioStripes = Array(IO_STRIPE_COUNT) { Any() }
    private val activeBatch = ThreadLocal<BatchContext?>()

    private fun ioStripe(pathKey: String): Any = ioStripes[pathKey.hashCode() and (IO_STRIPE_COUNT - 1)]
    private fun dirKey(treeKey: String, dirSegments: List<String>) = "$treeKey|${dirSegments.joinToString("/")}"
    private fun pathKey(treeKey: String, dirSegments: List<String>, fileName: String): String =
        if (dirSegments.isEmpty()) "$treeKey|$fileName" else "$treeKey|${dirSegments.joinToString("/")}/$fileName"
    private fun expectedChildDocId(parentDocId: String, childName: String): String =
        if (parentDocId.endsWith(':')) "$parentDocId$childName" else "$parentDocId/$childName"
    private fun currentBatchFor(treeKey: String): BatchContext? =
        activeBatch.get()?.takeIf { it.treeKey == treeKey }
    private fun isDirectProbeSupportedLocked(treeKey: String): Boolean =
        directProbeState[treeKey] == DirectProbeCapability.SUPPORTED

    fun <T> withMirrorBatch(treeKey: String, block: () -> T): T {
        val existing = activeBatch.get()
        if (existing != null && existing.treeKey == treeKey) {
            existing.depth++
            return try { block() } finally { existing.depth-- }
        }
        activeBatch.set(BatchContext(treeKey))
        return try { block() } finally { activeBatch.set(existing) }
    }

    /**
     * Self-calibrate direct single-document probing against the live provider once per tree.
     * Fails closed to UNSUPPORTED on any mismatch, exception, or non-ExternalStorage provider.
     */
    private fun tryCalibrateDirectProbeLocked(
        treeKey: String,
        parentDocId: String,
        sampleName: String,
        sampleEntry: SafChildEntry,
    ): Boolean {
        val current = directProbeState[treeKey]
        if (current != null && current != DirectProbeCapability.UNKNOWN) {
            return current == DirectProbeCapability.SUPPORTED
        }
        if (!backend.isExternalStorageTree(treeKey)) {
            directProbeState[treeKey] = DirectProbeCapability.UNSUPPORTED
            return false
        }
        val supported = runCatching {
            val expectedId = expectedChildDocId(parentDocId, sampleName)
            if (sampleEntry.documentId != expectedId) return@runCatching false
            if (!verifyParentDirAliveLocked(treeKey, parentDocId)) return@runCatching false
            val childCheck = backend.queryDocument(treeKey, expectedId)
            if (childCheck !is SafSingleDocResult.Found ||
                childCheck.entry.documentId != sampleEntry.documentId ||
                childCheck.displayName != sampleName ||
                childCheck.entry.mimeType != sampleEntry.mimeType
            ) return@runCatching false
            val sentinelId = expectedChildDocId(parentDocId, ".palmannotate_probe_${UUID.randomUUID()}")
            if (backend.queryDocument(treeKey, sentinelId) !is SafSingleDocResult.Missing) return@runCatching false
            verifyParentDirAliveLocked(treeKey, parentDocId)
        }.getOrDefault(false)
        directProbeState[treeKey] =
            if (supported) DirectProbeCapability.SUPPORTED else DirectProbeCapability.UNSUPPORTED
        return supported
    }

    private fun verifyParentDirAliveLocked(treeKey: String, dirDocId: String): Boolean {
        val result = backend.queryDocument(treeKey, dirDocId)
        return result is SafSingleDocResult.Found &&
            result.entry.documentId == dirDocId &&
            result.entry.isDirectory
    }

    private fun directChildLookupLocked(treeKey: String, parentDocId: String, name: String): DirectChildLookup {
        if (!isDirectProbeSupportedLocked(treeKey)) return DirectChildLookup.Fallback
        return when (val q = backend.queryDocument(treeKey, expectedChildDocId(parentDocId, name))) {
            is SafSingleDocResult.Found ->
                if (q.displayName == name) DirectChildLookup.Found(q.entry) else DirectChildLookup.Fallback
            SafSingleDocResult.Missing ->
                if (verifyParentDirAliveLocked(treeKey, parentDocId)) DirectChildLookup.Absent else DirectChildLookup.Fallback
            is SafSingleDocResult.Error -> DirectChildLookup.Fallback
        }
    }

    private fun calibrateFromListingLocked(treeKey: String, dirDocId: String, listing: Map<String, SafChildEntry>) {
        if (directProbeState[treeKey] == null) {
            listing.entries.firstOrNull()?.let { (name, entry) ->
                tryCalibrateDirectProbeLocked(treeKey, dirDocId, name, entry)
            }
        }
    }

    private fun resolveDir(treeKey: String, dirSegments: List<String>, create: Boolean): SafDocHandle? {
        dirCache[dirKey(treeKey, dirSegments)]?.let { return it }
        var node = backend.rootDirectory(treeKey) ?: return null
        val acc = ArrayList<String>(dirSegments.size)
        for (seg in dirSegments) {
            acc.add(seg)
            val subKey = dirKey(treeKey, acc)
            val cached = dirCache[subKey]
            if (cached != null) {
                node = cached
                continue
            }
            val resolvedChild = when (val direct = directChildLookupLocked(treeKey, node.documentId, seg)) {
                is DirectChildLookup.Found -> direct.entry
                DirectChildLookup.Absent -> null
                DirectChildLookup.Fallback -> {
                    val listing = when (val result = backend.listChildren(treeKey, node)) {
                        is SafChildListing.Success -> result.children
                        is SafChildListing.Error -> throw result.cause
                    }
                    calibrateFromListingLocked(treeKey, node.documentId, listing)
                    listing[seg]
                }
            }
            node = if (resolvedChild != null) {
                if (!resolvedChild.isDirectory) throw IllegalStateException("SAF path segment is not a directory: $seg")
                backend.treeDirectoryHandle(treeKey, resolvedChild)
            } else {
                val created = (if (create) backend.createDirectory(node, seg) else null) ?: return null
                if (directProbeState[treeKey] == null) {
                    tryCalibrateDirectProbeLocked(
                        treeKey, node.documentId, seg, SafChildEntry(created.documentId, created, SAF_MIME_TYPE_DIR),
                    )
                }
                created
            }
            dirCache[subKey] = node
        }
        return node
    }

    private fun childrenOf(
        treeKey: String,
        dirSegments: List<String>,
        dir: SafDocHandle,
        forceRefresh: Boolean = false,
    ): MutableMap<String, SafChildEntry> {
        val key = dirKey(treeKey, dirSegments)
        if (!forceRefresh) childCache[key]?.let { return it }
        val map = when (val result = backend.listChildren(treeKey, dir)) {
            is SafChildListing.Success -> result.children
            is SafChildListing.Error -> throw result.cause
        }
        calibrateFromListingLocked(treeKey, dir.documentId, map)
        childCache[key] = map
        currentBatchFor(treeKey)?.freshDirs?.add(key)
        return map
    }

    private fun recordKnownFileLocked(
        treeKey: String,
        dirSegments: List<String>,
        name: String,
        document: SafDocHandle,
        mimeType: String,
        sizeBytes: Long? = null,
    ) {
        val entry = SafChildEntry(document.documentId, document, mimeType, sizeBytes)
        fileHandleCache[pathKey(treeKey, dirSegments, name)] = entry
        childCache[dirKey(treeKey, dirSegments)]?.put(name, entry)
    }

    private fun evictFileLocked(treeKey: String, dirSegments: List<String>, name: String) {
        fileHandleCache.remove(pathKey(treeKey, dirSegments, name))
        val key = dirKey(treeKey, dirSegments)
        childCache[key]?.remove(name)
        currentBatchFor(treeKey)?.freshDirs?.remove(key)
    }

    private fun resolveDirForProbe(
        treeKey: String,
        dirSegments: List<String>,
        memo: MutableMap<String, ProbeDir>? = null,
        parentListingsMemo: MutableMap<String, MutableMap<String, SafChildEntry>>? = null,
    ): ProbeDir {
        memo?.get(dirKey(treeKey, dirSegments))?.let { return it }
        val rootKey = dirKey(treeKey, emptyList())
        val rootProbe = memo?.get(rootKey) ?: run {
            val resolved = try {
                backend.rootDirectory(treeKey)?.let { ProbeDir.Found(it) }
                    ?: ProbeDir.Error(IllegalStateException("SAF tree is unavailable"))
            } catch (error: Throwable) {
                ProbeDir.Error(error)
            }
            memo?.put(rootKey, resolved)
            resolved
        }
        var node = when (rootProbe) {
            is ProbeDir.Found -> rootProbe.document
            ProbeDir.Missing -> return ProbeDir.Missing
            is ProbeDir.Error -> return rootProbe
        }

        val acc = ArrayList<String>(dirSegments.size)
        for (segment in dirSegments) {
            acc.add(segment)
            val subKey = dirKey(treeKey, acc)
            val cached = memo?.get(subKey)
            if (cached != null) {
                when (cached) {
                    is ProbeDir.Found -> { node = cached.document; continue }
                    ProbeDir.Missing -> return ProbeDir.Missing
                    is ProbeDir.Error -> return cached
                }
            }
            val child = when (val direct = directChildLookupLocked(treeKey, node.documentId, segment)) {
                is DirectChildLookup.Found -> direct.entry
                DirectChildLookup.Absent -> null
                DirectChildLookup.Fallback -> {
                    val cachedParent = parentListingsMemo?.get(node.documentId)
                    if (cachedParent != null) {
                        cachedParent[segment]
                    } else {
                        when (val listing = backend.listChildren(treeKey, node)) {
                            is SafChildListing.Success -> {
                                parentListingsMemo?.put(node.documentId, listing.children)
                                calibrateFromListingLocked(treeKey, node.documentId, listing.children)
                                listing.children[segment]
                            }
                            is SafChildListing.Error -> {
                                val err = ProbeDir.Error(listing.cause)
                                memo?.put(subKey, err)
                                return err
                            }
                        }
                    }
                }
            }
            if (child == null) {
                memo?.put(subKey, ProbeDir.Missing)
                return ProbeDir.Missing
            }
            if (!child.isDirectory) {
                val err = ProbeDir.Error(IllegalStateException("SAF path segment is not a directory: $segment"))
                memo?.put(subKey, err)
                return err
            }
            node = try {
                backend.treeDirectoryHandle(treeKey, child)
            } catch (error: Exception) {
                val err = ProbeDir.Error(error)
                memo?.put(subKey, err)
                return err
            }
            dirCache[subKey] = node
            memo?.put(subKey, ProbeDir.Found(node))
        }
        return ProbeDir.Found(node)
    }

    private fun directProbeNamesInDirLocked(
        treeKey: String,
        dirSegments: List<String>,
        dir: SafDocHandle,
        names: List<String>,
    ): Map<String, SafPathState>? {
        if (!isDirectProbeSupportedLocked(treeKey) || names.size > DIRECT_PROBE_MAX_PATHS_PER_DIR) return null
        if (!verifyParentDirAliveLocked(treeKey, dir.documentId)) return null
        val results = HashMap<String, SafPathState>(names.size)
        var sawMissing = false
        for (name in names) {
            if (results.containsKey(name)) continue
            when (val q = backend.queryDocument(treeKey, expectedChildDocId(dir.documentId, name))) {
                is SafSingleDocResult.Found -> {
                    if (q.displayName != name) return null
                    if (q.entry.isDirectory) {
                        results[name] = SafPathState.Inaccessible(IllegalStateException("SAF path is a directory, not a file"))
                    } else {
                        recordKnownFileLocked(treeKey, dirSegments, name, q.entry.document, q.entry.mimeType, q.entry.sizeBytes)
                        results[name] = SafPathState.Present
                    }
                }
                SafSingleDocResult.Missing -> { sawMissing = true; results[name] = SafPathState.Absent }
                is SafSingleDocResult.Error -> return null
            }
        }
        if (sawMissing && !verifyParentDirAliveLocked(treeKey, dir.documentId)) return null
        return results
    }

    private fun entryToState(target: SafChildEntry?): SafPathState = when {
        target == null -> SafPathState.Absent
        target.isDirectory -> SafPathState.Inaccessible(IllegalStateException("SAF path is a directory, not a file"))
        else -> SafPathState.Present
    }

    private fun pathStateLocked(treeKey: String, relPath: String, forceRefresh: Boolean): SafPathState {
        if (forceRefresh) return existsAllLocked(treeKey, listOf(relPath), allowBatchReuse = false).getValue(relPath)
        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return SafPathState.Inaccessible(IllegalArgumentException("Empty SAF path"))
        val dirSegments = segments.dropLast(1)
        val fileName = segments.last()
        try {
            backend.rootDirectory(treeKey)
                ?: return SafPathState.Inaccessible(IllegalStateException("SAF tree is unavailable"))
        } catch (error: Throwable) {
            return SafPathState.Inaccessible(error)
        }
        fileHandleCache[pathKey(treeKey, dirSegments, fileName)]?.let { return entryToState(it) }
        val dir = try {
            resolveDir(treeKey, dirSegments, create = false) ?: return SafPathState.Absent
        } catch (error: Throwable) {
            return SafPathState.Inaccessible(error)
        }
        directProbeNamesInDirLocked(treeKey, dirSegments, dir, listOf(fileName))?.get(fileName)?.let { return it }
        return try {
            entryToState(childrenOf(treeKey, dirSegments, dir, forceRefresh = false)[fileName])
        } catch (error: Throwable) {
            SafPathState.Inaccessible(error)
        }
    }

    fun isFolderAccessible(treeKey: String): Boolean = synchronized(cacheLock) {
        try { backend.isFolderAccessible(treeKey) } catch (_: Exception) { false }
    }

    fun writeText(treeKey: String, relPath: String, text: String): Boolean {
        val mime = when (relPath.substringAfterLast('.', "").lowercase()) {
            "txt" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            else -> "application/octet-stream"
        }
        return writeBytes(treeKey, relPath, text.toByteArray(Charsets.UTF_8), mime)
    }

    fun createTextExclusively(treeKey: String, relPath: String, text: String): Boolean {
        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return false
        val fileName = segments.last()
        val dirSegments = segments.dropLast(1)
        val pKey = pathKey(treeKey, dirSegments, fileName)
        val payload = text.toByteArray(Charsets.UTF_8)

        return synchronized(ioStripe(pKey)) {
            val created = synchronized(cacheLock) {
                try {
                    val dir = resolveDir(treeKey, dirSegments, create = true) ?: return@synchronized null
                    val alreadyPresent = when (directChildLookupLocked(treeKey, dir.documentId, fileName)) {
                        is DirectChildLookup.Found -> true
                        DirectChildLookup.Absent -> false
                        DirectChildLookup.Fallback -> {
                            val key = dirKey(treeKey, dirSegments)
                            val batch = currentBatchFor(treeKey)
                            val children = if (batch != null && key in batch.freshDirs && childCache.containsKey(key)) {
                                childCache.getValue(key)
                            } else {
                                childrenOf(treeKey, dirSegments, dir, forceRefresh = true)
                            }
                            children.containsKey(fileName)
                        }
                    }
                    if (alreadyPresent) return@synchronized null
                    val doc = backend.createFile(dir, "application/json", fileName) ?: return@synchronized null
                    if (backend.displayName(doc) != fileName) {
                        backend.delete(doc)
                        if (!isDirectProbeSupportedLocked(treeKey)) {
                            childrenOf(treeKey, dirSegments, dir, forceRefresh = true)
                        }
                        return@synchronized null
                    }
                    doc
                } catch (error: Exception) {
                    logWarn("createTextExclusively failed for $relPath", error)
                    null
                }
            } ?: return@synchronized false

            val written = runCatching {
                backend.openOutputStream(created, "wt")?.use { it.write(payload); true } ?: false
            }.getOrDefault(false)

            synchronized(cacheLock) {
                if (!written) {
                    runCatching { backend.delete(created) }
                    evictFileLocked(treeKey, dirSegments, fileName)
                    return@synchronized false
                }
                recordKnownFileLocked(treeKey, dirSegments, fileName, created, "application/json", payload.size.toLong())
                true
            }
        }
    }

    fun writeBytes(
        treeKey: String,
        relPath: String,
        data: ByteArray,
        mimeType: String = "application/octet-stream",
    ): Boolean {
        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return false
        val fileName = segments.last()
        val dirSegments = segments.dropLast(1)
        val pKey = pathKey(treeKey, dirSegments, fileName)
        val dKey = dirKey(treeKey, dirSegments)

        fun writeTo(target: SafDocHandle): Boolean = try {
            backend.openOutputStream(target, "wt")?.use { it.write(data); true } ?: false
        } catch (error: Exception) {
            logWarn("SAF target became stale for $relPath", error)
            false
        }

        fun resolveTargetFreshLocked(dir: SafDocHandle): SafDocHandle? {
            val existing = when (val direct = directChildLookupLocked(treeKey, dir.documentId, fileName)) {
                is DirectChildLookup.Found -> direct.entry
                DirectChildLookup.Absent -> null
                DirectChildLookup.Fallback -> childrenOf(treeKey, dirSegments, dir, forceRefresh = true)[fileName]
            }
            if (existing != null) {
                if (existing.isDirectory) return null
                recordKnownFileLocked(treeKey, dirSegments, fileName, existing.document, existing.mimeType, data.size.toLong())
                return existing.document
            }
            val created = backend.createFile(dir, mimeType, fileName) ?: return null
            recordKnownFileLocked(treeKey, dirSegments, fileName, created, mimeType, data.size.toLong())
            return created
        }

        return synchronized(ioStripe(pKey)) {
            try {
                var targetFromCache = false
                val target = synchronized(cacheLock) {
                    val dir = resolveDir(treeKey, dirSegments, create = true) ?: return@synchronized null
                    val cached = fileHandleCache[pKey] ?: childCache[dKey]?.get(fileName)
                    if (cached != null) {
                        if (cached.isDirectory) return@synchronized null
                        targetFromCache = true
                        return@synchronized cached.document
                    }
                    if (backend.isExternalStorageTree(treeKey)) {
                        val created = backend.createFile(dir, mimeType, fileName)
                        if (created != null) {
                            if (runCatching { backend.displayName(created) }.getOrNull() == fileName) {
                                if (directProbeState[treeKey] == null) {
                                    tryCalibrateDirectProbeLocked(
                                        treeKey, dir.documentId, fileName, SafChildEntry(created.documentId, created, mimeType),
                                    )
                                }
                                recordKnownFileLocked(treeKey, dirSegments, fileName, created, mimeType, data.size.toLong())
                                return@synchronized created
                            }
                            runCatching { backend.delete(created) }
                        }
                    } else {
                        val batch = currentBatchFor(treeKey)
                        if (batch != null && dKey in batch.freshDirs && childCache.containsKey(dKey)) {
                            val created = backend.createFile(dir, mimeType, fileName) ?: return@synchronized null
                            recordKnownFileLocked(treeKey, dirSegments, fileName, created, mimeType, data.size.toLong())
                            return@synchronized created
                        }
                    }
                    resolveTargetFreshLocked(dir)
                } ?: return@synchronized false

                if (writeTo(target)) {
                    synchronized(cacheLock) {
                        fileHandleCache[pKey]?.let { fileHandleCache[pKey] = it.copy(sizeBytes = data.size.toLong()) }
                    }
                    return@synchronized true
                }
                if (!targetFromCache) {
                    synchronized(cacheLock) { evictFileLocked(treeKey, dirSegments, fileName) }
                    return@synchronized false
                }
                val refreshed = synchronized(cacheLock) {
                    evictFileLocked(treeKey, dirSegments, fileName)
                    val dir = resolveDir(treeKey, dirSegments, create = true) ?: return@synchronized null
                    resolveTargetFreshLocked(dir)
                } ?: return@synchronized false
                writeTo(refreshed)
            } catch (e: Exception) {
                logWarn("writeBytes failed for $relPath", e)
                false
            }
        }
    }

    fun createFileForStreaming(treeKey: String, relPath: String, mime: String): SafDocHandle? =
        synchronized(cacheLock) {
            try {
                val segments = relPath.split('/').filter { it.isNotBlank() }
                if (segments.isEmpty()) return@synchronized null
                val fileName = segments.last()
                val dirSegments = segments.dropLast(1)
                val dir = resolveDir(treeKey, dirSegments, create = true) ?: return@synchronized null
                val existing = when (val direct = directChildLookupLocked(treeKey, dir.documentId, fileName)) {
                    is DirectChildLookup.Found -> direct.entry
                    DirectChildLookup.Absent -> null
                    DirectChildLookup.Fallback -> childrenOf(treeKey, dirSegments, dir, forceRefresh = true)[fileName]
                }
                if (existing != null) {
                    if (existing.isDirectory || !backend.delete(existing.document)) return@synchronized null
                    evictFileLocked(treeKey, dirSegments, fileName)
                }
                val created = backend.createFile(dir, mime, fileName) ?: return@synchronized null
                recordKnownFileLocked(treeKey, dirSegments, fileName, created, mime)
                created
            } catch (e: Exception) {
                logWarn("createFileForStreaming failed for $relPath", e)
                null
            }
        }

    fun mirrorLargeFile(treeKey: String, relPath: String, source: File, mime: String): Boolean {
        if (!source.isFile || source.length() <= 0L) return false
        val expectedLength = source.length()
        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return false
        val dirSegments = segments.dropLast(1)
        val fileName = segments.last()

        fun remoteLength(): Long? = synchronized(cacheLock) {
            runCatching {
                val dir = resolveDir(treeKey, dirSegments, create = false) ?: return@runCatching null
                val entry = when (val direct = directChildLookupLocked(treeKey, dir.documentId, fileName)) {
                    is DirectChildLookup.Found -> direct.entry
                    DirectChildLookup.Absent -> null
                    DirectChildLookup.Fallback -> childrenOf(treeKey, dirSegments, dir, forceRefresh = true)[fileName]
                }?.takeIf { !it.isDirectory }
                entry?.let { it.sizeBytes ?: backend.length(it.document) }
            }.getOrNull()
        }

        if (remoteLength() == expectedLength) return true
        val target = createFileForStreaming(treeKey, relPath, mime) ?: return false
        val copied = try {
            backend.openOutputStream(target, null)?.use { out ->
                source.inputStream().use { it.copyTo(out, 64 * 1024) }
                true
            } ?: false
        } catch (e: Exception) {
            logWarn("mirrorLargeFile failed for $relPath", e)
            false
        }
        val verifiedLength = if (copied) runCatching { backend.length(target) }.getOrNull() ?: remoteLength() else null
        if (copied && verifiedLength == expectedLength) {
            synchronized(cacheLock) { recordKnownFileLocked(treeKey, dirSegments, fileName, target, mime, expectedLength) }
            return true
        }
        runCatching { deletePath(treeKey, relPath) }
        return false
    }

    fun readTextResult(treeKey: String, relPath: String): SafReadResult = readBytesResult(treeKey, relPath)

    fun readText(treeKey: String, relPath: String): String? =
        (readTextResult(treeKey, relPath) as? SafReadResult.Success)?.bytes?.toString(Charsets.UTF_8)

    fun listFilesResult(treeKey: String, dirRelPath: String, suffix: String? = null): SafListingResult =
        synchronized(cacheLock) {
            try {
                if (backend.rootDirectory(treeKey) == null) {
                    return@synchronized SafListingResult.Inaccessible(IllegalStateException("SAF tree is unavailable"))
                }
                val dirSegments = dirRelPath.split('/').filter { it.isNotBlank() }
                val dir = resolveDir(treeKey, dirSegments, create = false)
                    ?: return@synchronized SafListingResult.Absent
                val names = childrenOf(treeKey, dirSegments, dir, forceRefresh = true).entries
                    .filter { !it.value.isDirectory }
                    .map { it.key }
                    .filter { suffix == null || it.endsWith(suffix, ignoreCase = true) }
                SafListingResult.Success(names)
            } catch (e: Exception) {
                logWarn("listFiles failed for $dirRelPath", e)
                SafListingResult.Inaccessible(e)
            }
        }

    fun listFiles(treeKey: String, dirRelPath: String, suffix: String? = null): List<String> =
        (listFilesResult(treeKey, dirRelPath, suffix) as? SafListingResult.Success)?.names.orEmpty()

    fun exists(treeKey: String, relPath: String, forceRefresh: Boolean = false): SafPathState =
        synchronized(cacheLock) { pathStateLocked(treeKey, relPath, forceRefresh) }

    fun existsAll(treeKey: String, relPaths: List<String>): Map<String, SafPathState> =
        synchronized(cacheLock) { existsAllLocked(treeKey, relPaths, allowBatchReuse = true) }

    private fun existsAllLocked(
        treeKey: String,
        relPaths: List<String>,
        allowBatchReuse: Boolean,
    ): Map<String, SafPathState> {
        val states = LinkedHashMap<String, SafPathState>(relPaths.size)
        if (relPaths.isEmpty()) return states

        data class ParsedPath(val relPath: String, val dirSegments: List<String>, val fileName: String)

        val byDir = LinkedHashMap<String, MutableList<ParsedPath>>()
        for (relPath in relPaths) {
            if (states.containsKey(relPath)) continue
            val segments = relPath.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) {
                states[relPath] = SafPathState.Inaccessible(IllegalArgumentException("Empty SAF path"))
                continue
            }
            val dirSegments = segments.dropLast(1)
            byDir.getOrPut(dirKey(treeKey, dirSegments)) { ArrayList() }
                .add(ParsedPath(relPath, dirSegments, segments.last()))
            states[relPath] = SafPathState.Absent
        }

        val probeMemo = HashMap<String, ProbeDir>()
        val parentListingsMemo = HashMap<String, MutableMap<String, SafChildEntry>>()
        val batch = if (allowBatchReuse) currentBatchFor(treeKey) else null

        for ((dKey, group) in byDir) {
            val dirSegments = group.first().dirSegments
            if (batch != null && dKey in batch.freshDirs) {
                val cachedMap = childCache[dKey]
                if (cachedMap != null) {
                    for (item in group) states[item.relPath] = entryToState(cachedMap[item.fileName])
                    continue
                }
            }
            when (val resolved = resolveDirForProbe(treeKey, dirSegments, probeMemo, parentListingsMemo)) {
                ProbeDir.Missing -> for (item in group) states[item.relPath] = SafPathState.Absent
                is ProbeDir.Error -> {
                    val err = SafPathState.Inaccessible(resolved.cause)
                    for (item in group) states[item.relPath] = err
                }
                is ProbeDir.Found -> {
                    val direct = directProbeNamesInDirLocked(treeKey, dirSegments, resolved.document, group.map { it.fileName })
                    if (direct != null) {
                        for (item in group) {
                            states[item.relPath] = direct[item.fileName]
                                ?: SafPathState.Inaccessible(IllegalStateException("SAF directory state unresolved: ${item.relPath}"))
                        }
                    } else {
                        val listing = try {
                            childrenOf(treeKey, dirSegments, resolved.document, forceRefresh = true)
                        } catch (error: Throwable) {
                            val err = SafPathState.Inaccessible(error)
                            for (item in group) states[item.relPath] = err
                            continue
                        }
                        for (item in group) states[item.relPath] = entryToState(listing[item.fileName])
                    }
                }
            }
        }
        return states
    }

    private fun lookupFileHandleLocked(
        treeKey: String,
        dirSegments: List<String>,
        fileName: String,
        forceRefresh: Boolean,
    ): LookupOutcome {
        if (backend.rootDirectory(treeKey) == null) {
            return LookupOutcome.Inaccessible(IllegalStateException("SAF tree is unavailable"))
        }
        val pKey = pathKey(treeKey, dirSegments, fileName)
        if (!forceRefresh) {
            fileHandleCache[pKey]?.let { entry ->
                return if (entry.isDirectory) {
                    LookupOutcome.Inaccessible(IllegalStateException("SAF path is a directory, not a file"))
                } else {
                    LookupOutcome.Handle(entry.document)
                }
            }
        }
        val dir = if (forceRefresh) {
            when (val probe = resolveDirForProbe(treeKey, dirSegments)) {
                is ProbeDir.Found -> probe.document
                ProbeDir.Missing -> return LookupOutcome.AbsentFresh
                is ProbeDir.Error -> return LookupOutcome.Inaccessible(probe.cause)
            }
        } else {
            resolveDir(treeKey, dirSegments, create = false) ?: return LookupOutcome.AbsentCached
        }

        val mustForceList = when (val direct = directChildLookupLocked(treeKey, dir.documentId, fileName)) {
            is DirectChildLookup.Found -> {
                if (direct.entry.isDirectory) {
                    return LookupOutcome.Inaccessible(IllegalStateException("SAF path is a directory, not a file"))
                }
                recordKnownFileLocked(treeKey, dirSegments, fileName, direct.entry.document, direct.entry.mimeType, direct.entry.sizeBytes)
                return LookupOutcome.Handle(direct.entry.document)
            }
            DirectChildLookup.Absent -> return LookupOutcome.AbsentFresh
            DirectChildLookup.Fallback -> forceRefresh || isDirectProbeSupportedLocked(treeKey)
        }
        val target = childrenOf(treeKey, dirSegments, dir, forceRefresh = mustForceList)[fileName]
            ?: return if (mustForceList) LookupOutcome.AbsentFresh else LookupOutcome.AbsentCached
        if (target.isDirectory) {
            return LookupOutcome.Inaccessible(IllegalStateException("SAF path is a directory, not a file"))
        }
        fileHandleCache[pKey] = target
        return LookupOutcome.Handle(target.document)
    }

    private fun <T> streamFromRemote(treeKey: String, relPath: String, consume: (InputStream) -> T): StreamOutcome<T> {
        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return StreamOutcome.Inaccessible(IllegalArgumentException("Empty SAF path"))
        val dirSegments = segments.dropLast(1)
        val fileName = segments.last()
        val pKey = pathKey(treeKey, dirSegments, fileName)

        return synchronized(ioStripe(pKey)) {
            try {
                val firstLookup = synchronized(cacheLock) {
                    lookupFileHandleLocked(treeKey, dirSegments, fileName, forceRefresh = false)
                }
                when (firstLookup) {
                    is LookupOutcome.Handle -> {
                        val streamed = runCatching { backend.openInputStream(firstLookup.doc)?.use(consume) }
                        val value = streamed.getOrNull()
                        if (streamed.isSuccess && value != null) return@synchronized StreamOutcome.Success(value)
                        synchronized(cacheLock) { evictFileLocked(treeKey, dirSegments, fileName) }
                    }
                    LookupOutcome.AbsentFresh -> return@synchronized StreamOutcome.Absent
                    LookupOutcome.AbsentCached, is LookupOutcome.Inaccessible -> Unit
                }
                val freshLookup = synchronized(cacheLock) {
                    lookupFileHandleLocked(treeKey, dirSegments, fileName, forceRefresh = true)
                }
                when (freshLookup) {
                    LookupOutcome.AbsentCached, LookupOutcome.AbsentFresh -> StreamOutcome.Absent
                    is LookupOutcome.Inaccessible -> StreamOutcome.Inaccessible(freshLookup.cause)
                    is LookupOutcome.Handle -> {
                        val value = try {
                            backend.openInputStream(freshLookup.doc)?.use(consume)
                        } catch (error: Exception) {
                            return@synchronized StreamOutcome.Inaccessible(error)
                        }
                        if (value != null) StreamOutcome.Success(value)
                        else StreamOutcome.Inaccessible(IllegalStateException("SAF input stream returned null"))
                    }
                }
            } catch (e: Exception) {
                logWarn("readBytes failed for $relPath", e)
                StreamOutcome.Inaccessible(e)
            }
        }
    }

    fun readBytesResult(treeKey: String, relPath: String): SafReadResult =
        when (val out = streamFromRemote(treeKey, relPath) { it.readBytes() }) {
            is StreamOutcome.Success -> SafReadResult.Success(out.value)
            StreamOutcome.Absent -> SafReadResult.Absent
            is StreamOutcome.Inaccessible -> SafReadResult.Inaccessible(out.cause)
        }

    fun readBytes(treeKey: String, relPath: String): ByteArray? =
        (readBytesResult(treeKey, relPath) as? SafReadResult.Success)?.bytes

    fun sha256Hex(treeKey: String, relPath: String): String? =
        (streamFromRemote(treeKey, relPath, DepthArtifactContract::sha256Hex) as? StreamOutcome.Success)?.value

    private fun deletePathLocked(treeKey: String, relPath: String): Boolean {
        return try {
            val segments = relPath.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) return false
            val dirSegments = segments.dropLast(1)
            val name = segments.last()
            val pKey = pathKey(treeKey, dirSegments, name)

            val cached = fileHandleCache[pKey] ?: childCache[dirKey(treeKey, dirSegments)]?.get(name)
            if (cached != null) {
                if (cached.isDirectory) return false
                if (backend.delete(cached.document)) {
                    evictFileLocked(treeKey, dirSegments, name)
                    return true
                }
                evictFileLocked(treeKey, dirSegments, name)
            }
            val dir = resolveDir(treeKey, dirSegments, create = false) ?: return false
            val target = when (val direct = directChildLookupLocked(treeKey, dir.documentId, name)) {
                is DirectChildLookup.Found -> direct.entry
                DirectChildLookup.Absent -> null
                DirectChildLookup.Fallback -> childrenOf(treeKey, dirSegments, dir, forceRefresh = true)[name]
            } ?: return false
            if (target.isDirectory) return false
            val ok = backend.delete(target.document)
            if (ok) evictFileLocked(treeKey, dirSegments, name)
            ok
        } catch (e: Exception) {
            logWarn("deletePath failed for $relPath", e)
            false
        }
    }

    fun deletePath(treeKey: String, relPath: String): Boolean = synchronized(cacheLock) {
        deletePathLocked(treeKey, relPath)
    }

    fun deleteDatasetTree(treeKey: String, treeName: String, sideCount: Int): SafDeleteResult =
        synchronized(cacheLock) {
            val paths = buildList {
                for (i in 0 until sideCount) {
                    add("dataset/images/field/${treeName}_${i + 1}.jpg")
                    add("dataset/depth/field/${treeName}_${i + 1}.raw")
                    add("dataset/depth/field/${treeName}_${i + 1}.json")
                    add("dataset/annotlog/field/${treeName}_${i + 1}.json")
                    add("Output TXT/field/${treeName}_${i + 1}.txt")
                }
                add("dataset/video/${treeName}.mp4")
                add("dataset/metadata/${treeName}.json")
                add("dataset/manifests/${treeName}.json")
                add("dataset/reservations/${treeName}.json")
                add("Output JSON/${treeName}.json")
            }
            SafDeleteVerifier.verifyBatch(
                paths = paths,
                inspectBatch = { batch -> existsAllLocked(treeKey, batch, allowBatchReuse = false) },
                delete = { path -> deletePathLocked(treeKey, path) },
            )
        }
}

private class AndroidDocHandle(
    val document: DocumentFile,
    override val documentId: String,
) : SafDocHandle

private class AndroidSafBackend(private val context: Context) : SafBackend {
    private val uris = ConcurrentHashMap<String, Uri>()
    private val docProjection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
    )

    fun registerTreeUri(treeUri: Uri): String {
        val key = treeUri.toString()
        uris.putIfAbsent(key, treeUri)
        return key
    }

    private fun uriFor(treeKey: String): Uri = uris[treeKey] ?: Uri.parse(treeKey)
    private fun wrap(document: DocumentFile): AndroidDocHandle =
        AndroidDocHandle(document, DocumentsContract.getDocumentId(document.uri))

    private fun parseRow(
        treeUri: Uri,
        cursor: Cursor,
        idCol: Int,
        nameCol: Int,
        mimeCol: Int,
        sizeCol: Int,
    ): Pair<String, SafChildEntry> {
        val childId = cursor.getString(idCol)
        val name = cursor.getString(nameCol)
        val mimeType = cursor.getString(mimeCol)
        val sizeBytes = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else null
        if (childId.isNullOrBlank() || name.isNullOrBlank()) {
            throw IllegalStateException("SAF child row is malformed")
        }
        if (SafDocumentTypePolicy.classifyMimeType(mimeType) == SafDocumentType.UNKNOWN) {
            throw IllegalStateException("SAF child row has unknown document type")
        }
        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
        val child = DocumentFile.fromSingleUri(context, childUri)
            ?: throw IllegalStateException("SAF child document unavailable")
        return name to SafChildEntry(childId, AndroidDocHandle(child, childId), mimeType, sizeBytes)
    }

    override fun isFolderAccessible(treeKey: String): Boolean {
        val treeUri = uriFor(treeKey)
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        return doc != null && doc.canWrite() &&
            context.contentResolver.persistedUriPermissions.any {
                it.uri == treeUri && it.isWritePermission
            }
    }

    override fun isExternalStorageTree(treeKey: String): Boolean =
        uriFor(treeKey).authority == EXTERNAL_STORAGE_AUTHORITY

    override fun rootDirectory(treeKey: String): SafDocHandle? =
        DocumentFile.fromTreeUri(context, uriFor(treeKey))?.let(::wrap)

    override fun listChildren(treeKey: String, dir: SafDocHandle): SafChildListing {
        val treeUri = uriFor(treeKey)
        return try {
            val documentId = DocumentsContract.getDocumentId((dir as AndroidDocHandle).document.uri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val cursor = context.contentResolver.query(childrenUri, docProjection, null, null, null)
                ?: return SafChildListing.Error(IllegalStateException("SAF child query returned null"))
            val children = HashMap<String, SafChildEntry>()
            cursor.use {
                val idCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (it.moveToNext()) {
                    val (name, entry) = parseRow(treeUri, it, idCol, nameCol, mimeCol, sizeCol)
                    if (children.containsKey(name)) {
                        return SafChildListing.Error(IllegalStateException("SAF directory contains duplicate child name: $name"))
                    }
                    children[name] = entry
                }
            }
            SafChildListing.Success(children)
        } catch (error: Throwable) {
            SafChildListing.Error(error)
        }
    }

    override fun queryDocument(treeKey: String, documentId: String): SafSingleDocResult {
        val treeUri = uriFor(treeKey)
        return try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            val cursor = context.contentResolver.query(docUri, docProjection, null, null, null)
                ?: return SafSingleDocResult.Missing
            cursor.use {
                if (!it.moveToFirst()) return SafSingleDocResult.Missing
                val (name, entry) = parseRow(
                    treeUri,
                    it,
                    it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE),
                    it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE),
                )
                SafSingleDocResult.Found(entry, name)
            }
        } catch (_: FileNotFoundException) {
            SafSingleDocResult.Missing
        } catch (error: Throwable) {
            SafSingleDocResult.Error(error)
        }
    }

    override fun treeDirectoryHandle(treeKey: String, child: SafChildEntry): SafDocHandle {
        val treeUri = uriFor(treeKey)
        check(child.isDirectory) { "SAF child is not a directory" }
        val childUri = (child.document as AndroidDocHandle).document.uri
        check(DocumentsContract.isDocumentUri(context, childUri)) { "SAF child directory URI is not a document URI" }
        val expectedTreeId = DocumentsContract.getTreeDocumentId(treeUri)
        check(DocumentsContract.getTreeDocumentId(childUri) == expectedTreeId) { "SAF child directory belongs to a different tree" }
        check(DocumentsContract.getDocumentId(childUri) == child.documentId) { "SAF child directory identity mismatch" }
        val directory = DocumentFile.fromTreeUri(context, childUri)
            ?: throw IllegalStateException("SAF child directory is unavailable")
        check(
            DocumentsContract.getTreeDocumentId(directory.uri) == expectedTreeId &&
                DocumentsContract.getDocumentId(directory.uri) == child.documentId,
        ) { "SAF tree directory identity mismatch" }
        return AndroidDocHandle(directory, child.documentId)
    }

    override fun createDirectory(parent: SafDocHandle, name: String): SafDocHandle? =
        (parent as AndroidDocHandle).document.createDirectory(name)?.let(::wrap)

    override fun createFile(parent: SafDocHandle, mimeType: String, name: String): SafDocHandle? =
        (parent as AndroidDocHandle).document.createFile(mimeType, name)?.let(::wrap)

    override fun displayName(doc: SafDocHandle): String? = (doc as AndroidDocHandle).document.name
    override fun length(doc: SafDocHandle): Long = (doc as AndroidDocHandle).document.length()
    override fun delete(doc: SafDocHandle): Boolean = (doc as AndroidDocHandle).document.delete()
    override fun openInputStream(doc: SafDocHandle): InputStream? =
        context.contentResolver.openInputStream((doc as AndroidDocHandle).document.uri)
    override fun openOutputStream(doc: SafDocHandle, mode: String?): OutputStream? {
        val uri = (doc as AndroidDocHandle).document.uri
        return if (mode == null) context.contentResolver.openOutputStream(uri)
        else context.contentResolver.openOutputStream(uri, mode)
    }
}

/**
 * Best-effort SAF (Storage Access Framework) mirror.
 *
 * When an export folder is configured, files are ALSO written here so they
 * appear in a user-browsable public folder (Documents / SD card / USB-OTG).
 * The app-external store is ALWAYS the source of truth.
 */
class SafMirrorStore(private val context: Context) {

    companion object {
        private const val TAG = "SafMirror"
    }

    private val backend = AndroidSafBackend(context)
    private val core = SafMirrorCore(
        backend = backend,
        logWarn = { message, error ->
            if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        },
    )

    private fun key(treeUri: Uri): String = backend.registerTreeUri(treeUri)

    internal fun <T> withMirrorBatch(treeUri: Uri, block: () -> T): T = core.withMirrorBatch(key(treeUri), block)
    fun isFolderAccessible(treeUri: Uri): Boolean = core.isFolderAccessible(key(treeUri))
    fun writeText(treeUri: Uri, relPath: String, text: String): Boolean = core.writeText(key(treeUri), relPath, text)
    fun createTextExclusively(treeUri: Uri, relPath: String, text: String): Boolean =
        core.createTextExclusively(key(treeUri), relPath, text)
    fun writeBytes(
        treeUri: Uri,
        relPath: String,
        data: ByteArray,
        mimeType: String = "application/octet-stream",
    ): Boolean = core.writeBytes(key(treeUri), relPath, data, mimeType)
    fun createFileForStreaming(treeUri: Uri, relPath: String, mime: String): Uri? =
        (core.createFileForStreaming(key(treeUri), relPath, mime) as? AndroidDocHandle)?.document?.uri
    fun mirrorLargeFile(treeUri: Uri, relPath: String, source: File, mime: String): Boolean =
        core.mirrorLargeFile(key(treeUri), relPath, source, mime)
    fun readTextResult(treeUri: Uri, relPath: String): SafReadResult = core.readTextResult(key(treeUri), relPath)
    fun readText(treeUri: Uri, relPath: String): String? = core.readText(key(treeUri), relPath)
    fun listFilesResult(treeUri: Uri, dirRelPath: String, suffix: String? = null): SafListingResult =
        core.listFilesResult(key(treeUri), dirRelPath, suffix)
    fun listFiles(treeUri: Uri, dirRelPath: String, suffix: String? = null): List<String> =
        core.listFiles(key(treeUri), dirRelPath, suffix)
    fun exists(treeUri: Uri, relPath: String, forceRefresh: Boolean = false): SafPathState =
        core.exists(key(treeUri), relPath, forceRefresh)
    fun existsAll(treeUri: Uri, relPaths: List<String>): Map<String, SafPathState> =
        core.existsAll(key(treeUri), relPaths)
    fun readBytesResult(treeUri: Uri, relPath: String): SafReadResult = core.readBytesResult(key(treeUri), relPath)
    fun readBytes(treeUri: Uri, relPath: String): ByteArray? = core.readBytes(key(treeUri), relPath)
    internal fun sha256Hex(treeUri: Uri, relPath: String): String? = core.sha256Hex(key(treeUri), relPath)
    fun deletePath(treeUri: Uri, relPath: String): Boolean = core.deletePath(key(treeUri), relPath)
    fun deleteDatasetTree(treeUri: Uri, treeName: String, sideCount: Int): SafDeleteResult =
        core.deleteDatasetTree(key(treeUri), treeName, sideCount)
}
