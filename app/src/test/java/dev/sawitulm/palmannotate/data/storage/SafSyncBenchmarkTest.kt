package dev.sawitulm.palmannotate.data.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Field-calibrated SAF & local-save benchmark harness.
 *
 * Models the exact field tablet export folder reported in commit 78ae44e:
 * - dataset/depth/field: 3,249 files (~7,000 ms per full directory listing -> 2.154 ms/row)
 * - dataset/images/field, dataset/annotlog/field, Output TXT/field: 1,600 files each
 * - Output JSON, dataset/metadata, dataset/manifests, dataset/reservations: 200 files each
 * - dataset/video: 20 files
 *
 * Keeps exact, deterministic operation counters alongside measured JVM wall times so every
 * optimization candidate is evaluated on identical workloads and verified for exact output parity.
 */
class SafSyncBenchmarkTest {

    companion object {
        const val TREE_URI =
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FPalmAnnotate"
        const val ROOT_DOC_ID = "primary:Documents/PalmAnnotate"
        // Calibrated directly from commit 78ae44e field measurement: 7,000 ms / 3,249 entries.
        const val FIELD_MS_PER_LISTED_ROW = 7000.0 / 3249.0
        const val FIELD_MS_PER_SINGLE_DOC_IPC = 1.0
        const val FIELD_MS_PER_CREATE_OR_DELETE = 2.0
    }

    internal data class FakeHandle(override val documentId: String) : SafDocHandle

    internal data class Node(
        val documentId: String,
        val name: String,
        val mimeType: String,
        var bytes: ByteArray = ByteArray(0),
        val children: LinkedHashMap<String, Node> = LinkedHashMap(),
    ) {
        val isDirectory: Boolean get() = mimeType == SAF_MIME_TYPE_DIR
    }

    internal data class OpCounters(
        val dirListings: Long,
        val rowsScanned: Long,
        val singleDocQueries: Long,
        val filesCreated: Long,
        val filesDeleted: Long,
        val bytesWritten: Long,
        val bytesRead: Long,
    ) {
        fun estimatedFieldSafMs(): Double =
            rowsScanned * FIELD_MS_PER_LISTED_ROW +
                singleDocQueries * FIELD_MS_PER_SINGLE_DOC_IPC +
                (filesCreated + filesDeleted) * FIELD_MS_PER_CREATE_OR_DELETE
    }

    /**
     * Faithful simulator of Android's ExternalStorageProvider (unique filenames per directory,
     * `name (N).ext` suffixing on createFile collision, opaque docIds, real byte payloads).
     */
    internal class FakeExternalStorageBackend(
        private val treeKey: String = TREE_URI,
        private val rootDocId: String = ROOT_DOC_ID,
        private val simulateExternalStorage: Boolean = true,
    ) : SafBackend {
        private val root = Node(rootDocId, "", SAF_MIME_TYPE_DIR)
        private val nodesById = HashMap<String, Node>().apply { put(rootDocId, root) }
        private val parentById = HashMap<String, Node>()

        val dirListings = AtomicLong()
        val rowsScanned = AtomicLong()
        val singleDocQueries = AtomicLong()
        val filesCreated = AtomicLong()
        val filesDeleted = AtomicLong()
        val bytesWritten = AtomicLong()
        val bytesRead = AtomicLong()

        var revoked = false
        var failNextWrite = false
        var injectDuplicateNameInDir: String? = null
        var onStreamOpen: (() -> Unit)? = null

        fun resetCounters() {
            dirListings.set(0)
            rowsScanned.set(0)
            singleDocQueries.set(0)
            filesCreated.set(0)
            filesDeleted.set(0)
            bytesWritten.set(0)
            bytesRead.set(0)
        }

        fun snapshotCounters(): OpCounters = OpCounters(
            dirListings = dirListings.get(),
            rowsScanned = rowsScanned.get(),
            singleDocQueries = singleDocQueries.get(),
            filesCreated = filesCreated.get(),
            filesDeleted = filesDeleted.get(),
            bytesWritten = bytesWritten.get(),
            bytesRead = bytesRead.get(),
        )

        private fun childDocId(parentId: String, name: String): String =
            if (parentId.endsWith(':')) "$parentId$name" else "$parentId/$name"

        /** Direct external mutation (bypasses SafMirrorStore cache, simulating another app/PC). */
        fun seedFile(relPath: String, content: ByteArray = ByteArray(0), mimeType: String = "application/octet-stream") {
            val segments = relPath.split('/').filter { it.isNotBlank() }
            var dir = root
            for (seg in segments.dropLast(1)) {
                val existing = dir.children[seg]
                dir = if (existing != null) {
                    check(existing.isDirectory) { "Not a dir: $seg" }
                    existing
                } else {
                    val id = childDocId(dir.documentId, seg)
                    Node(id, seg, SAF_MIME_TYPE_DIR).also {
                        dir.children[seg] = it
                        nodesById[id] = it
                        parentById[id] = dir
                    }
                }
            }
            val name = segments.last()
            val id = childDocId(dir.documentId, name)
            val node = Node(id, name, mimeType, content.copyOf())
            dir.children[name] = node
            nodesById[id] = node
            parentById[id] = dir
        }

        fun seedDirectory(relPath: String) {
            val segments = relPath.split('/').filter { it.isNotBlank() }
            var dir = root
            for (seg in segments) {
                val existing = dir.children[seg]
                dir = if (existing != null) existing else {
                    val id = childDocId(dir.documentId, seg)
                    Node(id, seg, SAF_MIME_TYPE_DIR).also {
                        dir.children[seg] = it
                        nodesById[id] = it
                        parentById[id] = dir
                    }
                }
            }
        }

        fun externalDelete(relPath: String): Boolean {
            val node = findNode(relPath) ?: return false
            val parent = parentById.remove(node.documentId) ?: return false
            parent.children.remove(node.name)
            nodesById.remove(node.documentId)
            return true
        }

        fun readDirect(relPath: String): ByteArray? = findNode(relPath)?.takeIf { !it.isDirectory }?.bytes

        fun listDirectNames(dirRelPath: String): Set<String> {
            val dir = findNode(dirRelPath) ?: return emptySet()
            return dir.children.keys.toSet()
        }

        private fun findNode(relPath: String): Node? {
            val segments = relPath.split('/').filter { it.isNotBlank() }
            var cur = root
            for (seg in segments) {
                cur = cur.children[seg] ?: return null
            }
            return cur
        }

        fun seedFieldTabletDataset() {
            // 3,249 depth files (1,624 pairs + 1 extra) matching commit 78ae44e.
            for (i in 1..1624) {
                val stem = "OLD_ORBBEC_%04d_%d".format((i - 1) / 8 + 1, (i - 1) % 8 + 1)
                seedFile("dataset/depth/field/$stem.raw", ByteArray(4), "application/octet-stream")
                seedFile("dataset/depth/field/$stem.json", "{}".toByteArray(), "application/json")
            }
            seedFile("dataset/depth/field/OLD_ORBBEC_EXTRA.raw", ByteArray(4), "application/octet-stream")

            // 200 prior 8-side trees -> 1,600 images, 1,600 annotlogs, 1,600 labels, 200 tree JSONs.
            for (t in 1..200) {
                val tree = "OLD_TREE_%04d".format(t)
                seedFile("Output JSON/$tree.json", "{}".toByteArray(), "application/json")
                seedFile("dataset/metadata/$tree.json", "{}".toByteArray(), "application/json")
                seedFile("dataset/manifests/$tree.json", "{}".toByteArray(), "application/json")
                seedFile("dataset/reservations/$tree.json", "{}".toByteArray(), "application/json")
                for (s in 1..8) {
                    val stem = "${tree}_$s"
                    seedFile("dataset/images/field/$stem.jpg", ByteArray(8), "image/jpeg")
                    seedFile("dataset/annotlog/field/$stem.json", "{}".toByteArray(), "application/json")
                    seedFile("Output TXT/field/$stem.txt", "".toByteArray(), "text/plain")
                }
            }
            for (v in 1..20) {
                seedFile("dataset/video/OLD_VID_%04d.mp4".format(v), ByteArray(16), "video/mp4")
            }
        }

        override fun isFolderAccessible(treeKey: String): Boolean = !revoked && treeKey == this.treeKey

        override fun isExternalStorageTree(treeKey: String): Boolean =
            simulateExternalStorage && treeKey == this.treeKey

        override fun queryDocument(treeKey: String, documentId: String): SafSingleDocResult {
            if (!simulateExternalStorage) {
                return SafSingleDocResult.Error(UnsupportedOperationException("Not external storage"))
            }
            if (revoked) return SafSingleDocResult.Error(SecurityException("Permission revoked"))
            singleDocQueries.incrementAndGet()
            val node = nodesById[documentId] ?: return SafSingleDocResult.Missing
            return SafSingleDocResult.Found(
                entry = SafChildEntry(
                    node.documentId,
                    FakeHandle(node.documentId),
                    node.mimeType,
                    if (node.isDirectory) null else node.bytes.size.toLong(),
                ),
                displayName = node.name,
            )
        }

        override fun rootDirectory(treeKey: String): SafDocHandle? {
            if (revoked || treeKey != this.treeKey) return null
            return FakeHandle(rootDocId)
        }

        override fun listChildren(treeKey: String, dir: SafDocHandle): SafChildListing {
            if (revoked) return SafChildListing.Error(SecurityException("Permission revoked"))
            val node = nodesById[dir.documentId]
                ?: return SafChildListing.Error(IllegalStateException("Missing dir: ${dir.documentId}"))
            if (!node.isDirectory) {
                return SafChildListing.Error(IllegalStateException("Not a directory: ${dir.documentId}"))
            }
            dirListings.incrementAndGet()
            rowsScanned.addAndGet(node.children.size.toLong())
            if (injectDuplicateNameInDir == dir.documentId) {
                return SafChildListing.Error(IllegalStateException("SAF directory contains duplicate child name: dup"))
            }
            val out = HashMap<String, SafChildEntry>(node.children.size)
            for ((name, child) in node.children) {
                out[name] = SafChildEntry(
                    child.documentId,
                    FakeHandle(child.documentId),
                    child.mimeType,
                    if (child.isDirectory) null else child.bytes.size.toLong(),
                )
            }
            return SafChildListing.Success(out)
        }

        override fun treeDirectoryHandle(treeKey: String, child: SafChildEntry): SafDocHandle {
            check(child.isDirectory) { "SAF child is not a directory" }
            return FakeHandle(child.documentId)
        }

        private fun uniqueName(dir: Node, desired: String): String {
            if (!dir.children.containsKey(desired)) return desired
            val dot = desired.lastIndexOf('.')
            val base = if (dot > 0) desired.substring(0, dot) else desired
            val ext = if (dot > 0) desired.substring(dot) else ""
            var n = 1
            while (true) {
                val candidate = "$base ($n)$ext"
                if (!dir.children.containsKey(candidate)) return candidate
                n++
            }
        }

        override fun createDirectory(parent: SafDocHandle, name: String): SafDocHandle? {
            if (revoked) return null
            val dir = nodesById[parent.documentId]?.takeIf { it.isDirectory } ?: return null
            filesCreated.incrementAndGet()
            val actualName = uniqueName(dir, name)
            val id = childDocId(dir.documentId, actualName)
            val created = Node(id, actualName, SAF_MIME_TYPE_DIR)
            dir.children[actualName] = created
            nodesById[id] = created
            parentById[id] = dir
            return FakeHandle(id)
        }

        override fun createFile(parent: SafDocHandle, mimeType: String, name: String): SafDocHandle? {
            if (revoked) return null
            val dir = nodesById[parent.documentId]?.takeIf { it.isDirectory } ?: return null
            filesCreated.incrementAndGet()
            val actualName = uniqueName(dir, name)
            val id = childDocId(dir.documentId, actualName)
            val created = Node(id, actualName, mimeType)
            dir.children[actualName] = created
            nodesById[id] = created
            parentById[id] = dir
            return FakeHandle(id)
        }

        override fun displayName(doc: SafDocHandle): String? {
            if (revoked) throw SecurityException("Permission revoked")
            singleDocQueries.incrementAndGet()
            return nodesById[doc.documentId]?.name
        }

        override fun length(doc: SafDocHandle): Long {
            if (revoked) throw SecurityException("Permission revoked")
            singleDocQueries.incrementAndGet()
            return nodesById[doc.documentId]?.bytes?.size?.toLong() ?: 0L
        }

        override fun delete(doc: SafDocHandle): Boolean {
            if (revoked) return false
            val node = nodesById.remove(doc.documentId) ?: return false
            val parent = parentById.remove(doc.documentId) ?: return false
            parent.children.remove(node.name)
            filesDeleted.incrementAndGet()
            return true
        }

        override fun openInputStream(doc: SafDocHandle): InputStream? {
            if (revoked) throw SecurityException("Permission revoked")
            onStreamOpen?.invoke()
            val node = nodesById[doc.documentId] ?: throw IOException("Stale handle: ${doc.documentId}")
            val copy = node.bytes.copyOf()
            bytesRead.addAndGet(copy.size.toLong())
            return ByteArrayInputStream(copy)
        }

        override fun openOutputStream(doc: SafDocHandle, mode: String?): OutputStream? {
            if (revoked) throw SecurityException("Permission revoked")
            if (failNextWrite) {
                failNextWrite = false
                throw IOException("Injected write failure")
            }
            onStreamOpen?.invoke()
            val node = nodesById[doc.documentId] ?: throw IOException("Stale handle: ${doc.documentId}")
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    val payload = toByteArray()
                    node.bytes = payload
                    bytesWritten.addAndGet(payload.size.toLong())
                }
            }
        }
    }

    /**
     * Reproduces the exact SessionRepository SAF call sequence at HEAD (5d671c3) for one 8-side
     * multiside-video tree save + mirror + read-back verification.
     */
    private fun runVideoTreeMirrorSequence(
        core: SafMirrorCore,
        treeName: String,
        sideCount: Int,
        imageBytes: List<ByteArray>,
        imageShas: List<String>,
        videoFile: File,
        runR0BeforeR1: Boolean,
        useOptimizedR1: Boolean,
    ) {
        val sideIndices = (0 until sideCount).toList()
        val probePaths = ArtifactIdentityPolicy.collisionProbePaths(treeName, sideIndices)

        // 1. commitTreePackage blocking collision probe (always outside mirror batch)
        val probe = core.existsAll(TREE_URI, probePaths)
        assertTrue(probe.values.all { it == SafPathState.Absent })

        val reservationPath = "dataset/reservations/$treeName.json"
        val reservationJson = """{"treeName":"$treeName","treeKey":"key-$treeName"}"""
        val metaJson = """{"name":"$treeName","artifacts":{"sides":[]}}"""
        val outputJson = """{"tree":"$treeName"}"""
        val manifestJson = """{"schemaVersion":1,"treeName":"$treeName"}"""

        fun ensureReservation() {
            val existing = core.readBytesResult(TREE_URI, reservationPath)
            if (existing is SafReadResult.Success) return
            val states = core.existsAll(TREE_URI, probePaths)
            assertTrue(states.values.all { it == SafPathState.Absent })
            assertTrue(core.createTextExclusively(TREE_URI, reservationPath, reservationJson))
        }

        fun mirrorArtifacts(forceMediaOverwrite: Boolean) {
            for (i in 0 until sideCount) {
                assertTrue(core.writeText(TREE_URI, "Output TXT/field/${treeName}_${i + 1}.txt", ""))
                assertTrue(core.writeText(TREE_URI, "dataset/annotlog/field/${treeName}_${i + 1}.json", "{}"))
                val mirrorPath = "dataset/images/field/${treeName}_${i + 1}.jpg"
                val shouldWriteImage = if (forceMediaOverwrite) {
                    true
                } else {
                    when (core.exists(TREE_URI, mirrorPath)) {
                        SafPathState.Absent -> true
                        SafPathState.Present -> core.sha256Hex(TREE_URI, mirrorPath) != imageShas[i]
                        is SafPathState.Inaccessible -> error("inaccessible")
                    }
                }
                if (shouldWriteImage) {
                    assertTrue(core.writeBytes(TREE_URI, mirrorPath, imageBytes[i], "image/jpeg"))
                }
            }
            val staleDepth = core.existsAll(TREE_URI, ArtifactIdentityPolicy.remoteDepthPaths(treeName, sideIndices))
            assertTrue(staleDepth.values.all { it == SafPathState.Absent })
            assertTrue(core.mirrorLargeFile(TREE_URI, "dataset/video/$treeName.mp4", videoFile, "video/mp4"))
        }

        // 2. Optional r0 initial mirror (skipped for MULTISIDE_VIDEO after our optimization)
        if (runR0BeforeR1) {
            core.withMirrorBatch(TREE_URI) {
                ensureReservation()
                mirrorArtifacts(forceMediaOverwrite = true)
                assertTrue(core.writeText(TREE_URI, "dataset/metadata/$treeName.json", metaJson))
            }
        }

        // 3. r1 finalize mirror + read-back verification (wrapped in withMirrorBatch as in SessionRepository)
        core.withMirrorBatch(TREE_URI) {
            ensureReservation()
            val remoteManifest = "dataset/manifests/$treeName.json"
            assertEquals(SafPathState.Absent, core.exists(TREE_URI, remoteManifest, forceRefresh = true))
            mirrorArtifacts(forceMediaOverwrite = !useOptimizedR1)
            assertTrue(core.writeText(TREE_URI, "dataset/metadata/$treeName.json", metaJson))
            assertTrue(core.writeText(TREE_URI, "Output JSON/$treeName.json", outputJson))
            assertTrue(core.writeText(TREE_URI, remoteManifest, manifestJson))

            // 4. verifySafPackageReadBack (streaming sha256Hex)
            val emptySha = DepthArtifactContract.sha256Hex(ByteArray(0))
            val objSha = DepthArtifactContract.sha256Hex("{}".toByteArray())
            for (i in 0 until sideCount) {
                val stem = "${treeName}_${i + 1}"
                assertEquals(imageShas[i], core.sha256Hex(TREE_URI, "dataset/images/field/$stem.jpg"))
                assertEquals(emptySha, core.sha256Hex(TREE_URI, "Output TXT/field/$stem.txt"))
                assertEquals(objSha, core.sha256Hex(TREE_URI, "dataset/annotlog/field/$stem.json"))
            }
            val verifyStaleDepth = core.existsAll(TREE_URI, ArtifactIdentityPolicy.remoteDepthPaths(treeName, sideIndices))
            assertTrue(verifyStaleDepth.values.all { it == SafPathState.Absent })
            assertEquals(DepthArtifactContract.sha256Hex(outputJson.toByteArray()), core.sha256Hex(TREE_URI, "Output JSON/$treeName.json"))
            assertEquals(DepthArtifactContract.sha256Hex(metaJson.toByteArray()), core.sha256Hex(TREE_URI, "dataset/metadata/$treeName.json"))
            assertEquals(DepthArtifactContract.sha256Hex(manifestJson.toByteArray()), core.sha256Hex(TREE_URI, remoteManifest))
        }
    }

    @Test
    fun benchmarkFinalOptimizedFieldWorkloads() {
        val tmpDir = File.createTempFile("saf-bench", "").apply { delete(); mkdirs() }
        try {
            val imageBytes = List(8) { idx -> ByteArray(64 * 1024) { ((it + idx) % 251).toByte() } }
            val imageShas = imageBytes.map(DepthArtifactContract::sha256Hex)
            val depthRawBytes = List(8) { idx -> ByteArray(128 * 1024) { ((it * 3 + idx) % 251).toByte() } }
            val depthRawShas = depthRawBytes.map(DepthArtifactContract::sha256Hex)
            val videoFile = File(tmpDir, "sample.mp4").apply {
                writeBytes(ByteArray(2 * 1024 * 1024) { (it % 251).toByte() })
            }

            // JIT warmup
            run {
                val warmBackend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val warmCore = SafMirrorCore(warmBackend)
                runVideoTreeMirrorSequence(warmCore, "WARM_0001", 8, imageBytes, imageShas, videoFile, runR0BeforeR1 = false, useOptimizedR1 = true)
            }

            // W1a: 1 new 8-side multiside-video tree (optimized r1 only, no r0 stampede)
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val t0 = System.nanoTime()
                runVideoTreeMirrorSequence(core, "DAMIMAS_A21B_VID_0001", 8, imageBytes, imageShas, videoFile, runR0BeforeR1 = false, useOptimizedR1 = true)
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W1a-opt (1 video tree, ExternalStorage): jvmMs=%.2f listings=%d rows=%d ipc=%d created=%d writtenMB=%.2f fieldEstMs=%.0f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.filesCreated, c.bytesWritten / 1_048_576.0, c.estimatedFieldSafMs()))
            }

            // W1a-generic: 1 new 8-side multiside-video tree on NON-ExternalStorage provider (no direct probe)
            run {
                val backend = FakeExternalStorageBackend(simulateExternalStorage = false).apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val t0 = System.nanoTime()
                runVideoTreeMirrorSequence(core, "DAMIMAS_A21B_VID_0001", 8, imageBytes, imageShas, videoFile, runR0BeforeR1 = false, useOptimizedR1 = true)
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W1a-generic (1 video tree, non-ExternalStorage): jvmMs=%.2f listings=%d rows=%d ipc=%d created=%d fieldEstMs=%.0f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.filesCreated, c.estimatedFieldSafMs()))
            }

            // W2: 1 new 8-side Orbbec RGB-D tree (r1 + read-back)
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val treeName = "DAMIMAS_A21B_0001"
                val sideIndices = (0 until 8).toList()
                val probePaths = ArtifactIdentityPolicy.collisionProbePaths(treeName, sideIndices)
                val t0 = System.nanoTime()
                assertTrue(core.existsAll(TREE_URI, probePaths).values.all { it == SafPathState.Absent })
                core.withMirrorBatch(TREE_URI) {
                    assertEquals(SafReadResult.Absent, core.readBytesResult(TREE_URI, "dataset/reservations/$treeName.json"))
                    assertTrue(core.existsAll(TREE_URI, probePaths).values.all { it == SafPathState.Absent })
                    assertTrue(core.createTextExclusively(TREE_URI, "dataset/reservations/$treeName.json", "{}"))
                    assertEquals(SafPathState.Absent, core.exists(TREE_URI, "dataset/manifests/$treeName.json", forceRefresh = true))
                    for (i in 0 until 8) {
                        val stem = "${treeName}_${i + 1}"
                        assertTrue(core.writeText(TREE_URI, "Output TXT/field/$stem.txt", ""))
                        assertTrue(core.writeText(TREE_URI, "dataset/annotlog/field/$stem.json", "{}"))
                        assertTrue(core.writeBytes(TREE_URI, "dataset/images/field/$stem.jpg", imageBytes[i], "image/jpeg"))
                        assertTrue(core.writeBytes(TREE_URI, "dataset/depth/field/$stem.raw", depthRawBytes[i], "application/octet-stream"))
                        assertTrue(core.writeText(TREE_URI, "dataset/depth/field/$stem.json", "{}"))
                    }
                    assertTrue(core.writeText(TREE_URI, "dataset/metadata/$treeName.json", "{}"))
                    assertTrue(core.writeText(TREE_URI, "Output JSON/$treeName.json", "{}"))
                    assertTrue(core.writeText(TREE_URI, "dataset/manifests/$treeName.json", "{}"))
                    val objSha = DepthArtifactContract.sha256Hex("{}".toByteArray())
                    for (i in 0 until 8) {
                        val stem = "${treeName}_${i + 1}"
                        assertEquals(imageShas[i], core.sha256Hex(TREE_URI, "dataset/images/field/$stem.jpg"))
                        assertEquals(depthRawShas[i], core.sha256Hex(TREE_URI, "dataset/depth/field/$stem.raw"))
                        assertEquals(objSha, core.sha256Hex(TREE_URI, "dataset/depth/field/$stem.json"))
                    }
                }
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W2-opt (1 Orbbec RGB-D tree): jvmMs=%.2f listings=%d rows=%d ipc=%d fieldEstMs=%.0f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.estimatedFieldSafMs()))
            }

            // W3: 21-tree multiside-video burst (reproducing exact 21-tree field session)
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val t0 = System.nanoTime()
                for (t in 1..21) {
                    runVideoTreeMirrorSequence(core, "DAMIMAS_A21B_VID_%04d".format(t), 8, imageBytes, imageShas, videoFile, runR0BeforeR1 = false, useOptimizedR1 = true)
                }
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W3-opt (21 video trees): jvmMs=%.2f listings=%d rows=%d ipc=%d writtenMB=%.2f fieldEstSec=%.2f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.bytesWritten / 1_048_576.0, c.estimatedFieldSafMs() / 1000.0))
            }

            // W4: r2 Carousel annotation edit on an already-mirrored 8-side tree (comparing media re-upload)
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                val treeName = "DAMIMAS_A21B_EDIT_0001"
                val sideIndices = (0 until 8).toList()
                // Initial r1 mirror
                runVideoTreeMirrorSequence(core, treeName, 8, imageBytes, imageShas, videoFile, runR0BeforeR1 = false, useOptimizedR1 = true)
                backend.resetCounters()
                val t0 = System.nanoTime()
                core.withMirrorBatch(TREE_URI) {
                    // Existing reservation hit -> O(1)
                    assertTrue(core.readBytesResult(TREE_URI, "dataset/reservations/$treeName.json") is SafReadResult.Success)
                    val remoteManifest = "dataset/manifests/$treeName.json"
                    assertEquals(SafPathState.Present, core.exists(TREE_URI, remoteManifest, forceRefresh = true))
                    assertTrue(core.deletePath(TREE_URI, remoteManifest))
                    assertEquals(SafPathState.Absent, core.exists(TREE_URI, remoteManifest, forceRefresh = true))
                    for (i in 0 until 8) {
                        val stem = "${treeName}_${i + 1}"
                        assertTrue(core.writeText(TREE_URI, "Output TXT/field/$stem.txt", "0 0.5 0.5 0.1 0.1\n"))
                        assertTrue(core.writeText(TREE_URI, "dataset/annotlog/field/$stem.json", """{"rev":2}"""))
                        val imgPath = "dataset/images/field/$stem.jpg"
                        val shouldWrite = when (core.exists(TREE_URI, imgPath)) {
                            SafPathState.Absent -> true
                            SafPathState.Present -> core.sha256Hex(TREE_URI, imgPath) != imageShas[i]
                            is SafPathState.Inaccessible -> error("inaccessible")
                        }
                        if (shouldWrite) assertTrue(core.writeBytes(TREE_URI, imgPath, imageBytes[i], "image/jpeg"))
                    }
                    assertTrue(core.existsAll(TREE_URI, ArtifactIdentityPolicy.remoteDepthPaths(treeName, sideIndices)).values.all { it == SafPathState.Absent })
                    assertTrue(core.mirrorLargeFile(TREE_URI, "dataset/video/$treeName.mp4", videoFile, "video/mp4"))
                    assertTrue(core.writeText(TREE_URI, "dataset/metadata/$treeName.json", """{"name":"$treeName"}"""))
                    assertTrue(core.writeText(TREE_URI, "Output JSON/$treeName.json", """{"rev":2}"""))
                    assertTrue(core.writeText(TREE_URI, remoteManifest, """{"rev":2}"""))
                    for (i in 0 until 8) {
                        assertEquals(imageShas[i], core.sha256Hex(TREE_URI, "dataset/images/field/${treeName}_${i + 1}.jpg"))
                    }
                    assertTrue(core.existsAll(TREE_URI, ArtifactIdentityPolicy.remoteDepthPaths(treeName, sideIndices)).values.all { it == SafPathState.Absent })
                }
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W4-opt (r2 Carousel edit, 0 media re-uploads): jvmMs=%.2f listings=%d rows=%d ipc=%d writtenBytes=%d fieldEstMs=%.0f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.bytesWritten, c.estimatedFieldSafMs()))
            }

            // W5: deleteDatasetTree on 8-side tree against 3,249 depth files
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val t0 = System.nanoTime()
                val res = core.deleteDatasetTree(TREE_URI, "OLD_TREE_0001", 8)
                assertEquals(SafDeleteResult.Verified, res)
                val jvmMs = (System.nanoTime() - t0) / 1_000_000.0
                val c = backend.snapshotCounters()
                println("BENCH W5-opt (deleteDatasetTree 8-side): jvmMs=%.2f listings=%d rows=%d ipc=%d deleted=%d fieldEstMs=%.0f"
                    .format(jvmMs, c.dirListings, c.rowsScanned, c.singleDocQueries, c.filesDeleted, c.estimatedFieldSafMs()))
            }

            // W6a & W6b: listFilesResult (3,249 files) + FolderResume pre-listed depthNames for 10 non-depth trees
            run {
                val backend = FakeExternalStorageBackend().apply { seedFieldTabletDataset() }
                val core = SafMirrorCore(backend)
                backend.resetCounters()
                val t0 = System.nanoTime()
                val listed = core.listFilesResult(TREE_URI, "dataset/depth/field")
                assertTrue(listed is SafListingResult.Success && listed.names.size == 3249)
                val depthNames = (listed as SafListingResult.Success).names.toHashSet()
                val listMs = (System.nanoTime() - t0) / 1_000_000.0
                val cList = backend.snapshotCounters()
                println("BENCH W6a-opt (listFilesResult 3249 files): jvmMs=%.2f listings=%d rows=%d ipc=%d fieldEstMs=%.0f"
                    .format(listMs, cList.dirListings, cList.rowsScanned, cList.singleDocQueries, cList.estimatedFieldSafMs()))

                backend.resetCounters()
                val t1 = System.nanoTime()
                var checkedAbsent = 0
                for (t in 1..10) {
                    for (s in 1..8) {
                        val rawName = "PHONE_%04d_%d.raw".format(t, s)
                        val jsonName = "PHONE_%04d_%d.json".format(t, s)
                        if (rawName !in depthNames && jsonName !in depthNames) {
                            checkedAbsent += 2
                        } else {
                            core.readBytesResult(TREE_URI, "dataset/depth/field/$rawName")
                        }
                    }
                }
                assertEquals(160, checkedAbsent)
                val resMs = (System.nanoTime() - t1) / 1_000_000.0
                val cRes = backend.snapshotCounters()
                println("BENCH W6b-opt (10 non-depth trees resume with depthNames): jvmMs=%.3f listings=%d rows=%d ipc=%d fieldEstMs=%.0f"
                    .format(resMs, cRes.dirListings, cRes.rowsScanned, cRes.singleDocQueries, cRes.estimatedFieldSafMs()))
            }

            // W7: Local 32 MB video publish + SHA-256: two-pass baseline vs single-pass copyFileSyncedWithSha256
            run {
                val bigVideo = File(tmpDir, "draft_32mb.mp4").apply {
                    outputStream().buffered().use { out ->
                        val chunk = ByteArray(1024 * 1024) { (it % 251).toByte() }
                        repeat(32) { out.write(chunk) }
                    }
                }
                val target = File(tmpDir, "published_32mb.mp4")
                // Warmup both paths
                copyFileSynced(bigVideo, target)
                val expectedSha = DepthArtifactContract.sha256Hex(target)
                assertEquals(expectedSha, copyFileSyncedWithSha256(bigVideo, target).second)

                val twoPass = DoubleArray(7)
                val singlePass = DoubleArray(7)
                for (r in 0 until 7) {
                    val t0 = System.nanoTime()
                    copyFileSynced(bigVideo, target)
                    val s0 = DepthArtifactContract.sha256Hex(target)
                    twoPass[r] = (System.nanoTime() - t0) / 1_000_000.0
                    assertEquals(expectedSha, s0)

                    val t1 = System.nanoTime()
                    val (_, s1) = copyFileSyncedWithSha256(bigVideo, target)
                    singlePass[r] = (System.nanoTime() - t1) / 1_000_000.0
                    assertEquals(expectedSha, s1)
                }
                twoPass.sort()
                singlePass.sort()
                println("BENCH W7-compare (32MB video): twoPassMedianMs=%.2f singlePassMedianMs=%.2f speedup=%.2fx"
                    .format(twoPass[3], singlePass[3], twoPass[3] / singlePass[3]))
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
