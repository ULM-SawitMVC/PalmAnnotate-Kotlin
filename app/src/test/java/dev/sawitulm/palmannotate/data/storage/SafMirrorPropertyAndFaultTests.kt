package dev.sawitulm.palmannotate.data.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Differential oracle property tests, historical bug regressions, fault-injection tests, and
 * lock-freedom concurrency tests for SafMirrorCore, SafDeleteVerifier, and copyFileSyncedWithSha256.
 */
class SafMirrorPropertyAndFaultTests {

    private val treeUri = SafSyncBenchmarkTest.TREE_URI

    /**
     * Uncached ground-truth oracle for differential property testing: tracks the exact filesystem
     * state and checks that SafMirrorCore produces identical answers for every operation.
     */
    @Test
    fun `differential property test matches uncached oracle across randomized ops and external mutations`() {
        for (simulateExternalStorage in listOf(true, false)) {
            val rng = Random(if (simulateExternalStorage) 0x5A17_0001L else 0x5A17_0002L)
            val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(
                simulateExternalStorage = simulateExternalStorage,
            )
            backend.seedDirectory("dataset/images/field")
            backend.seedDirectory("dataset/depth/field")
            backend.seedDirectory("dataset/annotlog/field")
            backend.seedDirectory("Output TXT/field")
            backend.seedDirectory("dataset/metadata")
            backend.seedDirectory("dataset/manifests")
            backend.seedDirectory("dataset/reservations")
            backend.seedDirectory("Output JSON")

            val core = SafMirrorCore(backend)
            val dirs = listOf(
                "dataset/images/field",
                "dataset/depth/field",
                "dataset/annotlog/field",
                "Output TXT/field",
                "dataset/metadata",
                "dataset/manifests",
                "dataset/reservations",
                "Output JSON",
            )
            val names = (1..8).map { "T_$it.json" }

            fun randomPath(): String = "${dirs[rng.nextInt(dirs.size)]}/${names[rng.nextInt(names.size)]}"

            fun runStep(step: Int) {
                val path = randomPath()
                val dir = path.substringBeforeLast('/')
                when (rng.nextInt(11)) {
                    // 0..2: writeBytes via SafMirrorCore
                    0, 1, 2 -> {
                        val payload = "step-$step-${rng.nextInt()}".toByteArray()
                        val expectedIsDir = backend.listDirectNames(dir).contains(path.substringAfterLast('/')) &&
                            backend.readDirect(path) == null
                        val ok = core.writeBytes(treeUri, path, payload, "application/json")
                        assertEquals("writeBytes mismatch at step $step (ext=$simulateExternalStorage)", !expectedIsDir, ok)
                        if (ok) {
                            assertArrayEquals(payload, backend.readDirect(path))
                        }
                        // Never leave provider-suffixed " (1)" orphan files behind.
                        assertTrue(
                            "Suffixed duplicate leaked in $dir at step $step: ${backend.listDirectNames(dir)}",
                            backend.listDirectNames(dir).none { it.contains(" (") },
                        )
                    }
                    // 3: readBytesResult & sha256Hex
                    3 -> {
                        val expected = backend.readDirect(path)
                        val actual = core.readBytesResult(treeUri, path)
                        val actualSha = core.sha256Hex(treeUri, path)
                        if (expected == null) {
                            val existsAsDir = backend.listDirectNames(dir).contains(path.substringAfterLast('/'))
                            if (existsAsDir) {
                                assertTrue(actual is SafReadResult.Inaccessible)
                                assertNull(actualSha)
                            } else {
                                assertEquals("readBytes Absent mismatch at step $step", SafReadResult.Absent, actual)
                                assertNull(actualSha)
                            }
                        } else {
                            assertTrue("readBytes Success mismatch at step $step", actual is SafReadResult.Success)
                            assertArrayEquals(expected, (actual as SafReadResult.Success).bytes)
                            assertEquals(DepthArtifactContract.sha256Hex(expected), actualSha)
                        }
                    }
                    // 4: exists(forceRefresh = true)
                    4 -> {
                        val actual = core.exists(treeUri, path, forceRefresh = true)
                        val expectedBytes = backend.readDirect(path)
                        val expectedInDir = backend.listDirectNames(dir).contains(path.substringAfterLast('/'))
                        val expected = when {
                            expectedBytes != null -> SafPathState.Present
                            expectedInDir -> null // directory -> Inaccessible
                            else -> SafPathState.Absent
                        }
                        if (expected == null) {
                            assertTrue(actual is SafPathState.Inaccessible)
                        } else {
                            assertEquals("exists(forceRefresh) mismatch at step $step", expected, actual)
                        }
                    }
                    // 5: existsAll across multiple directories
                    5 -> {
                        val batch = (0 until 6).map { randomPath() }
                        val actual = core.existsAll(treeUri, batch)
                        for (p in batch) {
                            val d = p.substringBeforeLast('/')
                            val n = p.substringAfterLast('/')
                            val bytes = backend.readDirect(p)
                            val inDir = backend.listDirectNames(d).contains(n)
                            when {
                                bytes != null -> assertEquals(SafPathState.Present, actual[p])
                                inDir -> assertTrue(actual[p] is SafPathState.Inaccessible)
                                else -> assertEquals(SafPathState.Absent, actual[p])
                            }
                        }
                    }
                    // 6: createTextExclusively
                    6 -> {
                        val existed = backend.listDirectNames(dir).contains(path.substringAfterLast('/'))
                        val payload = """{"exclusive":$step}"""
                        val ok = core.createTextExclusively(treeUri, path, payload)
                        assertEquals("createTextExclusively mismatch at step $step", !existed, ok)
                        if (ok) {
                            assertEquals(payload, backend.readDirect(path)?.toString(Charsets.UTF_8))
                        }
                        assertTrue(backend.listDirectNames(dir).none { it.contains(" (") })
                    }
                    // 7: deletePath
                    7 -> {
                        val existedAsFile = backend.readDirect(path) != null
                        val ok = core.deletePath(treeUri, path)
                        assertEquals("deletePath mismatch at step $step", existedAsFile, ok)
                        if (ok) assertNull(backend.readDirect(path))
                    }
                    // 8: external creation behind cache's back
                    8 -> {
                        if (!backend.listDirectNames(dir).contains(path.substringAfterLast('/'))) {
                            backend.seedFile(path, "external-$step".toByteArray(), "application/json")
                        }
                    }
                    // 9: external deletion behind cache's back
                    9 -> {
                        if (backend.readDirect(path) != null) {
                            backend.externalDelete(path)
                        }
                    }
                    // 10: listFilesResult
                    10 -> {
                        val expectedFiles = backend.listDirectNames(dir)
                            .filter { backend.readDirect("$dir/$it") != null }
                            .toSet()
                        val listed = core.listFilesResult(treeUri, dir)
                        assertTrue(listed is SafListingResult.Success)
                        assertEquals(expectedFiles, (listed as SafListingResult.Success).names.toSet())
                    }
                }
            }

            for (step in 1..400) {
                if (step % 25 == 0) {
                    core.withMirrorBatch(treeUri) {
                        repeat(5) { runStep(step * 10 + it) }
                    }
                } else {
                    runStep(step)
                }
            }
        }
    }

    @Test
    fun `permission revocation fails closed across every probe even after direct-probe calibration`() {
        val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        backend.seedFieldTabletDataset()
        val core = SafMirrorCore(backend)

        // Warm up & calibrate direct probe.
        assertEquals(
            SafPathState.Absent,
            core.exists(treeUri, "dataset/depth/field/MISSING_1.raw", forceRefresh = true),
        )
        assertEquals(
            SafPathState.Present,
            core.exists(treeUri, "dataset/depth/field/OLD_ORBBEC_0001_1.raw", forceRefresh = true),
        )

        // Revoke SAF permission mid-session.
        backend.revoked = true

        assertTrue(core.exists(treeUri, "dataset/depth/field/MISSING_1.raw", forceRefresh = true) is SafPathState.Inaccessible)
        assertTrue(core.exists(treeUri, "dataset/depth/field/OLD_ORBBEC_0001_1.raw", forceRefresh = false) is SafPathState.Inaccessible)
        val batch = core.existsAll(treeUri, listOf("dataset/depth/field/MISSING_1.raw", "Output JSON/OLD_TREE_0001.json"))
        assertTrue(batch.values.all { it is SafPathState.Inaccessible })
        assertTrue(core.readBytesResult(treeUri, "Output JSON/OLD_TREE_0001.json") is SafReadResult.Inaccessible)
        assertNull(core.sha256Hex(treeUri, "Output JSON/OLD_TREE_0001.json"))
        assertTrue(core.listFilesResult(treeUri, "Output JSON") is SafListingResult.Inaccessible)
        assertTrue(core.deleteDatasetTree(treeUri, "OLD_TREE_0001", 8) is SafDeleteResult.Failed)
    }

    @Test
    fun `mid-probe parent disappearance cannot masquerade as Absent`() {
        val inner = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        inner.seedFile("dataset/depth/field/EXIST_1.raw", ByteArray(4), "application/octet-stream")

        val failParentOnSecondCheck = AtomicBoolean(false)
        val parentQueryCount = AtomicInteger(0)
        val depthDirId = "${SafSyncBenchmarkTest.ROOT_DOC_ID}/dataset/depth/field"

        val wrapped = object : SafBackend by inner {
            override fun queryDocument(treeKey: String, documentId: String): SafSingleDocResult {
                if (failParentOnSecondCheck.get() && documentId == depthDirId) {
                    val n = parentQueryCount.incrementAndGet()
                    if (n >= 3) {
                        // Simulate USB-OTG unplug / unmount right after child query returned Missing.
                        inner.revoked = true
                        return SafSingleDocResult.Missing
                    }
                }
                return inner.queryDocument(treeKey, documentId)
            }
        }

        val core = SafMirrorCore(wrapped)
        // Calibrate while healthy.
        assertEquals(SafPathState.Present, core.exists(treeUri, "dataset/depth/field/EXIST_1.raw", forceRefresh = true))

        // Arm mid-probe failure during a forced probe of a missing path.
        failParentOnSecondCheck.set(true)
        val result = core.existsAll(treeUri, listOf("dataset/depth/field/ABSENT_99.raw"))
        assertTrue(
            "Mid-probe unmount must fail closed as Inaccessible, got ${result.values}",
            result["dataset/depth/field/ABSENT_99.raw"] is SafPathState.Inaccessible,
        )
    }

    @Test
    fun `case-insensitive displayName mismatch falls back to full listing for exact parity`() {
        val inner = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        inner.seedFile("dataset/images/field/TREE_1.JPG", "upper".toByteArray(), "image/jpeg")

        val wrapped = object : SafBackend by inner {
            override fun queryDocument(treeKey: String, documentId: String): SafSingleDocResult {
                if (documentId.endsWith("/TREE_1.jpg")) {
                    // Simulate FAT32/exFAT returning uppercase displayName for lowercase query.
                    return inner.queryDocument(treeKey, documentId.removeSuffix(".jpg") + ".JPG")
                }
                return inner.queryDocument(treeKey, documentId)
            }
        }

        val core = SafMirrorCore(wrapped)
        // Calibrate first.
        assertEquals(SafPathState.Present, core.exists(treeUri, "dataset/images/field/TREE_1.JPG", forceRefresh = true))
        val listingsBefore = inner.dirListings.get()
        // Querying lowercase must detect displayName mismatch and fall back to exact listing -> Absent.
        assertEquals(SafPathState.Absent, core.exists(treeUri, "dataset/images/field/TREE_1.jpg", forceRefresh = true))
        assertTrue("Expected fallback to listChildren on case mismatch", inner.dirListings.get() > listingsBefore)
    }

    @Test
    fun `external file or directory created behind cache never causes suffixed duplicate on writeBytes`() {
        val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        backend.seedDirectory("dataset/images/field")
        val core = SafMirrorCore(backend)

        // Warm dirCache with empty directory.
        assertEquals(SafPathState.Absent, core.exists(treeUri, "dataset/images/field/T_1.jpg", forceRefresh = true))

        // External process creates T_1.jpg behind cache's back.
        backend.seedFile("dataset/images/field/T_1.jpg", "old-external".toByteArray(), "image/jpeg")
        assertTrue(core.writeBytes(treeUri, "dataset/images/field/T_1.jpg", "new-ours".toByteArray(), "image/jpeg"))
        assertEquals("new-ours", backend.readDirect("dataset/images/field/T_1.jpg")?.toString(Charsets.UTF_8))
        assertEquals(setOf("T_1.jpg"), backend.listDirectNames("dataset/images/field"))

        // External process creates a DIRECTORY at the target file path.
        backend.seedDirectory("dataset/images/field/T_2.jpg")
        assertFalse(core.writeBytes(treeUri, "dataset/images/field/T_2.jpg", "should-fail".toByteArray(), "image/jpeg"))
        assertEquals(setOf("T_1.jpg", "T_2.jpg"), backend.listDirectNames("dataset/images/field"))
    }

    @Test
    fun `stale handle recovery works on writeBytes, readBytesResult, sha256Hex, and deletePath`() {
        val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        val core = SafMirrorCore(backend)

        assertTrue(core.writeText(treeUri, "Output JSON/T_1.json", "v1"))
        // Externally delete and re-create the file so the cached handle points to an invalidated entry,
        // or delete it completely.
        assertTrue(backend.externalDelete("Output JSON/T_1.json"))
        // After external delete, readBytesResult and sha256Hex must report Absent/null (not crash).
        assertEquals(SafReadResult.Absent, core.readBytesResult(treeUri, "Output JSON/T_1.json"))
        assertNull(core.sha256Hex(treeUri, "Output JSON/T_1.json"))

        // Recreate via core, then externally delete and check writeBytes recovers by recreating it.
        assertTrue(core.writeText(treeUri, "Output JSON/T_1.json", "v2"))
        assertTrue(backend.externalDelete("Output JSON/T_1.json"))
        assertTrue(core.writeText(treeUri, "Output JSON/T_1.json", "v3"))
        assertEquals("v3", core.readText(treeUri, "Output JSON/T_1.json"))

        // Externally delete before deletePath -> returns false cleanly.
        assertTrue(backend.externalDelete("Output JSON/T_1.json"))
        assertFalse(core.deletePath(treeUri, "Output JSON/T_1.json"))
    }

    @Test
    fun `delete inside withMirrorBatch invalidates cached directory for subsequent existsAll`() {
        val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = false)
        backend.seedFile("dataset/depth/field/T_1.raw", ByteArray(4), "application/octet-stream")
        val core = SafMirrorCore(backend)

        core.withMirrorBatch(treeUri) {
            val before = core.existsAll(treeUri, listOf("dataset/depth/field/T_1.raw"))
            assertEquals(SafPathState.Present, before["dataset/depth/field/T_1.raw"])
            assertTrue(core.deletePath(treeUri, "dataset/depth/field/T_1.raw"))
            // Re-seed externally to verify the next existsAll inside the batch actually re-queries
            // the provider instead of trusting the stale batch cache after delete.
            backend.seedFile("dataset/depth/field/T_1.raw", ByteArray(4), "application/octet-stream")
            val after = core.existsAll(treeUri, listOf("dataset/depth/field/T_1.raw"))
            assertEquals(SafPathState.Present, after["dataset/depth/field/T_1.raw"])
        }
    }

    @Test
    fun `streaming writeBytes and sha256Hex do not hold cacheLock during stream IO`() {
        val inner = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
        inner.seedFile("dataset/images/field/EXISTING_1.jpg", "hello-world".toByteArray(), "image/jpeg")

        val streamStarted = CountDownLatch(1)
        val allowStreamFinish = CountDownLatch(1)
        val blockNextStream = AtomicBoolean(false)

        val wrapped = object : SafBackend by inner {
            override fun openOutputStream(doc: SafDocHandle, mode: String?): OutputStream? {
                val base = inner.openOutputStream(doc, mode) ?: return null
                if (!blockNextStream.compareAndSet(true, false)) return base
                return object : OutputStream() {
                    override fun write(b: Int) {
                        streamStarted.countDown()
                        assertTrue("Timed out waiting for concurrent probe", allowStreamFinish.await(5, TimeUnit.SECONDS))
                        base.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        streamStarted.countDown()
                        assertTrue("Timed out waiting for concurrent probe", allowStreamFinish.await(5, TimeUnit.SECONDS))
                        base.write(b, off, len)
                    }
                    override fun close() = base.close()
                }
            }
        }

        val core = SafMirrorCore(wrapped)
        blockNextStream.set(true)

        val writerResult = AtomicBoolean(false)
        val writerThread = Thread {
            writerResult.set(core.writeBytes(treeUri, "dataset/images/field/NEW_1.jpg", "payload".toByteArray(), "image/jpeg"))
        }
        writerThread.start()

        assertTrue("Writer never entered stream IO", streamStarted.await(5, TimeUnit.SECONDS))

        // While writerThread is stalled INSIDE openOutputStream.write, foreground existsAll on
        // another tree must complete immediately without blocking on cacheLock!
        val probeDone = CountDownLatch(1)
        var probeState: SafPathState? = null
        val probeThread = Thread {
            probeState = core.existsAll(treeUri, listOf("dataset/images/field/EXISTING_1.jpg"))["dataset/images/field/EXISTING_1.jpg"]
            probeDone.countDown()
        }
        probeThread.start()

        assertTrue(
            "Foreground existsAll was blocked by background writeBytes stream IO!",
            probeDone.await(2, TimeUnit.SECONDS),
        )
        assertEquals(SafPathState.Present, probeState)

        allowStreamFinish.countDown()
        writerThread.join(5_000)
        assertTrue(writerResult.get())
    }

    @Test
    fun `verifyBatch fails closed when inspection fails or file survives delete`() {
        val failInspect = SafDeleteVerifier.verifyBatch(
            paths = listOf("a", "b"),
            inspectBatch = { mapOf("a" to SafPathState.Absent, "b" to SafPathState.Inaccessible(IOException("revoked"))) },
            delete = { error("must not delete when inspection failed") },
        )
        assertTrue(failInspect is SafDeleteResult.Failed)

        val survives = SafDeleteVerifier.verifyBatch(
            paths = listOf("a"),
            inspectBatch = { mapOf("a" to SafPathState.Present) },
            delete = { true },
        )
        assertTrue(survives is SafDeleteResult.Failed)
    }

    @Test
    fun `single-pass copyFileSyncedWithSha256 matches DepthArtifactContract across boundary sizes`() {
        val dir = File.createTempFile("copy-digest", "").apply { delete(); mkdirs() }
        try {
            val sizes = listOf(0, 1, 128 * 1024 - 1, 128 * 1024, 128 * 1024 + 1, 400_000)
            for (size in sizes) {
                val src = File(dir, "src_$size.bin")
                val dst = File(dir, "dst_$size.bin")
                val bytes = ByteArray(size) { ((it * 31 + size) % 251).toByte() }
                src.writeBytes(bytes)

                val (copiedSize, sha) = copyFileSyncedWithSha256(src, dst)
                assertEquals(size.toLong(), copiedSize)
                assertEquals(DepthArtifactContract.sha256Hex(bytes), sha)
                assertEquals(DepthArtifactContract.sha256Hex(dst), sha)
                assertArrayEquals(bytes, dst.readBytes())
                assertFalse(File(dir, "${dst.name}.tmp").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mirrorLargeFile skips re-copy when remote length already matches and cleans partial failure`() {
        val dir = File.createTempFile("mirror-large", "").apply { delete(); mkdirs() }
        try {
            val video = File(dir, "tree.mp4").apply {
                writeBytes(ByteArray(200_000) { (it % 251).toByte() })
            }
            val backend = SafSyncBenchmarkTest.FakeExternalStorageBackend(simulateExternalStorage = true)
            backend.seedDirectory("dataset/video")
            val core = SafMirrorCore(backend)

            // First upload copies once.
            assertTrue(core.mirrorLargeFile(treeUri, "dataset/video/T_1.mp4", video, "video/mp4"))
            val writtenAfterFirst = backend.bytesWritten.get()
            assertEquals(video.length(), writtenAfterFirst)

            // Second call sees identical remote length and skips copy (0 bytes written!).
            assertTrue(core.mirrorLargeFile(treeUri, "dataset/video/T_1.mp4", video, "video/mp4"))
            assertEquals(writtenAfterFirst, backend.bytesWritten.get())

            // Injected write failure deletes remote partial and returns false.
            backend.failNextWrite = true
            assertFalse(core.mirrorLargeFile(treeUri, "dataset/video/T_2.mp4", video, "video/mp4"))
            assertNull(backend.readDirect("dataset/video/T_2.mp4"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
