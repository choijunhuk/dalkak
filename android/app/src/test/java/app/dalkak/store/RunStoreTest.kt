package app.dalkak.store

import app.dalkak.engine.run.RunRecord
import app.dalkak.engine.run.RunStatus
import app.dalkak.engine.run.StepRecord
import app.dalkak.engine.run.StepStatus
import java.nio.file.Files
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class RunStoreTest {
    @Test
    fun fullRecordRoundTripsAndCopyIsValidJson() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val record = record("run-1", 1).copy(
                status = RunStatus.FAILED,
                errorMessage = "연결이 거부됐어요",
                droppedStepCount = 47,
                steps = listOf(
                    StepRecord(
                        path = "do[0]", typeId = "http.request", status = StepStatus.FAILED,
                        attempts = 3, elapsedMillis = 29,
                        input = mapOf(
                            "body" to mapOf("nested" to listOf(1L, 1.0, "… [7 entries dropped]", null)),
                            "userValue" to mapOf("__dalkak_number" to "long", "value" to "123"),
                            "otherValue" to mapOf("__dalkak_map" to mapOf("key" to "original")),
                        ),
                        output = mapOf("status" to 503, "… [4 entries dropped]" to 4),
                        errorMessage = "연결이 거부됐어요",
                        attemptErrors = listOf("첫 실패", "둘째 실패", "셋째 실패"),
                    ),
                ),
            )
            val store = JsonRunStore(root)
            store.save(record)
            root.resolve("sample/corrupt.json").writeText("{")
            assertEquals(record, store.list("sample").single())
            assertEquals(record, RunRecordJson.decode(RunRecordJson.encode(record)))
            val copy = JSONObject(RunRecordJson.forClipboard(record))
            assertEquals(47, copy.getInt("droppedStepCount"))
            assertEquals(3, copy.getJSONArray("steps").getJSONObject(0).getInt("attempts"))
            assertEquals("run-1", copy.getString("id"))
            assertEquals(1, copy.getJSONArray("steps").getJSONObject(0)
                .getJSONObject("input").getJSONObject("body").getJSONArray("nested").getInt(0))
            assertTrue(RunRecordJson.fields(record.steps[0].output).contains("503"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retainsNewestTwoHundredPerMacro() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            repeat(201) { index -> store.save(record("run-$index", index)) }
            val all = store.list("sample")
            assertEquals(200, all.size)
            assertEquals("run-200", all.first().id)
            assertFalse(all.any { it.id == "run-0" })
            assertEquals(200, root.resolve("sample").listFiles { file ->
                file.extension == "json" && !file.name.endsWith(".summary.json")
            }?.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun summariesArePagedAndFullStepsLoadOnlyOnDemand() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            repeat(13) { second ->
                store.save(record("run-$second", second).copy(
                    steps = listOf(StepRecord("do[0]", "log", StepStatus.SUCCESS, 1, 1)),
                ), "hash-$second")
            }
            assertEquals((12 downTo 3).map { "run-$it" }, store.listSummaries("sample").map { it.id })
            val older = store.history("sample", 10, 10)
            assertEquals((2 downTo 0).map { "run-$it" }, older.records.map { it.id })
            assertNull(older.nextOffset)
            assertEquals("hash-12", store.load("sample", "run-12")?.yamlHash)
            assertEquals(1, store.load("sample", "run-12")?.record?.steps?.size)
            assertEquals(5, store.countStartedBetween("sample", Instant.ofEpochSecond(8), Instant.ofEpochSecond(13)))
            val badSummary = root.resolve("sample").listFiles()!!.single { it.name.endsWith("-run-11.summary.json") }
            badSummary.writeText("{")
            // A summary that cannot be read does not hide the run: the full record stands in for it.
            val recent = store.history("sample", 0, 10)
            assertEquals((12 downTo 3).map { "run-$it" }, recent.records.map { it.id })
            assertEquals(10, recent.nextOffset)
            assertEquals(older, store.history("sample", requireNotNull(recent.nextOffset), 10))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyFilesMigrateAndDeletionRemovesRecords() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val folder = root.resolve("sample").apply { mkdirs() }
            val old = record("run-old", 1).copy(steps = listOf(StepRecord(
                "do[0]", "http.request", StepStatus.SUCCESS, 1, 1,
                input = mapOf("headers" to mapOf("Authorization" to "Bearer literal"), "method" to "GET"),
            )))
            folder.resolve("run-old.json").writeText(RunRecordJson.encode(old))
            val store = JsonRunStore(root)
            assertEquals("run-old", store.listSummaries("sample").single().id)
            assertEquals("run-old", store.load("sample", "run-old")?.record?.id)
            assertFalse(folder.resolve("run-old.json").exists())
            assertTrue(folder.listFiles().orEmpty().any { it.name.endsWith("-S-run-old.json") })
            assertFalse(folder.listFiles().orEmpty().filter { it.name.endsWith("-S-run-old.json") }.single()
                .readText().contains("Bearer literal"))
            store.deleteMacro("sample")
            assertTrue(store.listSummaries("sample").isEmpty())
            assertNull(store.load("sample", "run-old"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupPrunesWithoutDeserializingNewRecords() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val first = JsonRunStore(root)
            repeat(201) { index -> first.save(record("run-$index", index)) }
            val folder = root.resolve("sample")
            val expired = folder.resolve("0000000000000000000.000000-S-run-0.json")
            expired.writeText("not valid JSON")
            val newest = folder.listFiles().orEmpty().filter { it.extension == "json" && !it.name.endsWith(".summary.json") }.maxBy { it.name }
            newest.writeText("not valid JSON")
            val reopened = JsonRunStore(root)
            assertEquals(200, folder.listFiles().orEmpty().count { it.extension == "json" && !it.name.endsWith(".summary.json") })
            assertFalse(expired.exists())
            assertEquals("run-200", reopened.listSummaries("sample").first().id)
            assertNull(reopened.load("sample", "run-200"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun clipboardLimitUsesUtf8Bytes() {
        val large = record("run-large", 1).copy(steps = listOf(
            StepRecord("do[0]", "log", StepStatus.SUCCESS, 1, 1,
                output = mapOf("message" to "가".repeat(100)))
        ))
        val bytes = RunRecordJson.forClipboard(large).toByteArray(Charsets.UTF_8).size
        assertNull(RunRecordJson.forClipboardIfSmall(large, maxBytes = bytes - 1))
        assertNotNull(RunRecordJson.forClipboardIfSmall(large, maxBytes = bytes))
    }

    @Test
    fun failedPruneIsRetriedOnNextStartup() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root) { file ->
                if (file.name.endsWith("-S-run-0.json")) false else file.delete()
            }
            repeat(201) { index -> store.save(record("run-$index", index)) }
            assertEquals(201, root.resolve("sample").listFiles().orEmpty().count {
                it.name.endsWith(".json") && !it.name.endsWith(".summary.json")
            })
            assertEquals(200, store.history("sample", 0, 250).records.size)
            val reopened = JsonRunStore(root)
            assertEquals(200, root.resolve("sample").listFiles().orEmpty().count {
                it.name.endsWith(".json") && !it.name.endsWith(".summary.json")
            })
            assertEquals(200, reopened.list("sample").size)
            assertFalse(reopened.list("sample").any { it.id == "run-0" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedSidecarPruneIsRetriedOnNextStartup() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root) { file ->
                if (file.name.endsWith("-S-run-0.summary.json")) false else file.delete()
            }
            repeat(201) { index -> store.save(record("run-$index", index)) }
            val folder = root.resolve("sample")
            assertEquals(201, folder.listFiles().orEmpty().count { it.name.endsWith(".summary.json") })
            JsonRunStore(root)
            assertEquals(200, folder.listFiles().orEmpty().count { it.name.endsWith(".summary.json") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exactRunLookupAndFailureIndexUseFilename() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("a-x", 1).copy(status = RunStatus.FAILED, errorMessage = "실패"))
            store.save(record("x", 2).copy(status = RunStatus.SUCCESS))
            assertEquals("x", store.load("sample", "x")?.record?.id)
            assertEquals(listOf("a-x"), store.listUnreviewedFailures(setOf("sample"), emptySet()).map { it.id })
            assertTrue(store.listUnreviewedFailures(setOf("sample"), setOf("a-x")).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun saveIfAbsentNeverMakesASecondRecordForTheSameRunId() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            assertEquals(SaveResult.SAVED, store.saveIfAbsent(record("run-1", 1), null, RunKind.NOT_STARTED))
            // A later start time and another status would be another file name: the id decides.
            val later = record("run-1", 5).copy(status = RunStatus.FAILED)
            assertEquals(SaveResult.ALREADY_EXISTED, store.saveIfAbsent(later, null, RunKind.NORMAL))
            assertTrue(store.has("sample", "run-1"))
            assertEquals(1, root.resolve("sample").listFiles { f -> f.name.endsWith("run-1.json") && !f.name.endsWith(".summary.json") }!!.size)
            assertEquals(RunKind.NOT_STARTED, store.load("sample", "run-1")!!.kind)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun twoThreadsSavingTheSameRunIdMakeOneFileEachTime() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            repeat(100) { n ->
                val id = "race-$n"
                val results = java.util.Collections.synchronizedList(mutableListOf<SaveResult>())
                val start = java.util.concurrent.CountDownLatch(1)
                val threads = (1..2).map { who ->
                    Thread { start.await(); results += store.saveIfAbsent(record(id, 10 + who), null, RunKind.NORMAL) }.also(Thread::start)
                }
                start.countDown()
                threads.forEach(Thread::join)
                assertEquals(1, results.count { it == SaveResult.SAVED })
                assertEquals(id, 1, root.resolve("sample").listFiles { f -> f.name.endsWith("-$id.json") }!!.size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicCreateDoesNotReplaceAnExistingFile() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val file = root.resolve("a.json")
            assertTrue(atomicCreate(file, "first"))
            assertFalse(atomicCreate(file, "second"))
            assertEquals("first", file.readText())
            assertEquals(listOf("a.json"), root.list()!!.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aRecordSavedOlderThanTheNewestTwoHundredStaysAfterItsOwnSave() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            (1..200).forEach { store.save(record("run-$it", 1_000 + it)) }
            assertEquals(SaveResult.SAVED, store.saveIfAbsent(record("old-one", 1), null, RunKind.INTERRUPTED))
            assertTrue(store.has("sample", "old-one"))
            // It is the next save's pruning that may take it; the firing id was settled when it was saved.
            store.save(record("run-201", 2_000))
            assertFalse(store.has("sample", "old-one"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFolderThatCannotBeListedFailsTheCheckAndTheSaveInsteadOfLookingEmpty() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-1", 1))
            val folder = root.resolve("sample")
            folder.setReadable(false)
            try {
                org.junit.Assume.assumeTrue("cannot make the folder unreadable here", folder.listFiles() == null)
                org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.has("sample", "run-1") }
                org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                    store.saveIfAbsent(record("run-1", 9), null, RunKind.NORMAL)
                }
            } finally {
                folder.setReadable(true)
            }
            assertEquals(1, folder.listFiles { f -> f.name.endsWith("run-1.json") }!!.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun twoStoreObjectsOnTheSameFolderStillMakeOneRecord() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val a = JsonRunStore(root)
            val b = JsonRunStore(root)
            repeat(100) { n ->
                val id = "two-$n"
                val results = java.util.Collections.synchronizedList(mutableListOf<SaveResult>())
                val start = java.util.concurrent.CountDownLatch(1)
                val threads = listOf(a to 10, b to 11).map { (store, second) ->
                    Thread { start.await(); results += store.saveIfAbsent(record(id, second), null, RunKind.NORMAL) }.also(Thread::start)
                }
                start.countDown()
                threads.forEach(Thread::join)
                assertEquals(1, results.count { it == SaveResult.SAVED })
                assertEquals(id, 1, root.resolve("sample").listFiles { f -> f.name.endsWith("-$id.json") }!!.size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aNameTakenByAFolderFailsTheSaveAndAHalfWrittenFileIsReplaced() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            val rec = record("run-1", 5)
            val name = "%019d.%06d-S-run-1.json".format(java.util.Locale.US, 5_000L, 0)
            root.resolve("sample").mkdirs()
            // A folder where the record file should go: not a record, and the save must fail, not claim "already there".
            root.resolve("sample/$name").mkdirs()
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.saveIfAbsent(rec, null, RunKind.NORMAL) }
            assertFalse(store.has("sample", "run-1"))
            root.resolve("sample/$name").deleteRecursively()
            // A half written file of a crashed write has the name: it is not a record, and the save replaces it.
            root.resolve("sample/$name").writeText("{ half")
            assertEquals(SaveResult.SAVED, store.saveIfAbsent(rec, null, RunKind.NORMAL))
            assertEquals(rec, store.load("sample", "run-1")!!.record)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theCreateWithoutALinkNeverReplacesAndOldTemporariesGoAtStart() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val noLink: (java.nio.file.Path, java.nio.file.Path) -> Unit = { _, _ -> throw UnsupportedOperationException() }
            val file = root.resolve("b.json")
            assertTrue(atomicCreate(file, "first", noLink))
            assertFalse(atomicCreate(file, "second", noLink))
            assertEquals("first", file.readText())
            assertEquals(listOf("b.json"), root.list()!!.toList())
            val old = root.resolve(".x.json.123.tmp").also { it.writeText("x"); it.setLastModified(System.currentTimeMillis() - 120_000L) }
            val fresh = root.resolve(".y.json.456.tmp").also { it.writeText("y") }
            removeStaleTemporaries(root)
            assertFalse(old.exists())
            assertTrue(fresh.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aRecordFileThatCannotBeReadIsNotNoRecord() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-1", 1))
            val file = root.resolve("sample").listFiles { f -> f.name.endsWith("-run-1.json") }!!.single()
            file.setReadable(false)
            try {
                org.junit.Assume.assumeTrue("cannot make the file unreadable here", runCatching { file.readText() }.isFailure)
                org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.has("sample", "run-1") }
                // The same id, another start time: a second file would be a second record.
                org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                    store.saveIfAbsent(record("run-1", 9), null, RunKind.NORMAL)
                }
            } finally {
                file.setReadable(true)
            }
            assertEquals(1, root.resolve("sample").listFiles { f -> f.name.endsWith("-run-1.json") }!!.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aSummaryThatCannotBeWrittenDoesNotTakeTheFinishedRecordBack() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-0", 1))
            val folder = root.resolve("sample")
            // The summary's name is taken by a folder that is not empty: writing the summary fails.
            val blocked = "%019d.%06d-S-run-1.summary.json".format(java.util.Locale.US, 2_000L, 0)
            folder.resolve(blocked).mkdirs()
            folder.resolve(blocked).resolve("x").writeText("x")
            assertEquals(SaveResult.SAVED, store.saveIfAbsent(record("run-1", 2), null, RunKind.NORMAL))
            assertTrue(store.has("sample", "run-1"))
            assertEquals(record("run-1", 2), store.load("sample", "run-1")!!.record)
            // The same for the plain save.
            folder.resolve("%019d.%06d-S-run-2.summary.json".format(java.util.Locale.US, 3_000L, 0)).also { it.mkdirs(); it.resolve("x").writeText("x") }
            store.save(record("run-2", 3))
            assertTrue(store.has("sample", "run-2"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aMissingSummaryIsMadeAgainFromTheRecordWhenTheHistoryAsks() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-1", 1))
            root.resolve("sample").listFiles { f -> f.name.endsWith(".summary.json") }!!.forEach { it.delete() }
            assertEquals(listOf("run-1"), store.listSummaries("sample").map { it.id })
            assertEquals(1, root.resolve("sample").listFiles { f -> f.name.endsWith(".summary.json") }!!.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aRunIdThatARecoverySourceCanStillCallBackIsNeverPruned() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            var asking = true
            val store = JsonRunStore(root, protect = { { id -> asking && id == "run-1" } })
            (1..205).forEach { store.save(record("run-$it", it)) }
            assertTrue(store.has("sample", "run-1"))
            assertFalse(store.has("sample", "run-2"))
            // When the sources cannot be read, nothing is pruned at all.
            val unknown = JsonRunStore(Files.createTempDirectory("run-store").toFile(), protect = { throw java.io.IOException("unknown") })
            (1..205).forEach { unknown.save(record("run-$it", it)) }
            assertTrue(unknown.has("sample", "run-1"))
            asking = false
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aWriteThatTakesOnlyPartOfTheBufferStillWritesAllOfIt() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val noLink: (java.nio.file.Path, java.nio.file.Path) -> Unit = { _, _ -> throw UnsupportedOperationException() }
            val text = "x".repeat(100) + "끝"
            val three: (java.nio.channels.FileChannel, java.nio.ByteBuffer) -> Int = { channel, buffer ->
                val part = buffer.slice().also { if (it.remaining() > 3) it.limit(3) }
                channel.write(part).also { buffer.position(buffer.position() + it) }
            }
            val file = root.resolve("c.json")
            assertTrue(atomicCreate(file, text, noLink, three))
            assertEquals(text, file.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aRecordWhoseFolderListsButCannotBeEnteredIsUnknownNotAbsent() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-1", 1))
            val folder = root.resolve("sample")
            // Names can be listed, but nothing inside can be looked at (no search permission).
            folder.setExecutable(false)
            try {
                val names = folder.list()
                org.junit.Assume.assumeTrue("cannot make the folder untraversable here",
                    names != null && names.isNotEmpty() && runCatching { folder.resolve(names.first()).readText() }.isFailure)
                org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.has("sample", "run-1") }
                org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.saveIfAbsent(record("run-1", 9), null, RunKind.NORMAL) }
            } finally {
                folder.setExecutable(true)
            }
            assertEquals(1, folder.listFiles { f -> f.name.endsWith("-run-1.json") }!!.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aRunWhoseSummaryIsMissingOrUnreadableStillCountsAndShows() {
        val root = Files.createTempDirectory("run-store").toFile()
        try {
            val store = JsonRunStore(root)
            store.save(record("run-1", 10))
            store.save(record("run-2", 20))
            val folder = root.resolve("sample")
            val summaries = folder.listFiles { f -> f.name.endsWith(".summary.json") }!!.sortedBy { it.name }
            summaries[0].delete()
            summaries[1].writeText("{ not a summary")
            assertEquals(2, store.countStartedBetween("sample", Instant.ofEpochSecond(0), Instant.ofEpochSecond(100)))
            assertEquals(listOf("run-2", "run-1"), store.history("sample", 0, 10).records.map { it.id })
        } finally {
            root.deleteRecursively()
        }
    }

    private fun record(id: String, second: Int) = RunRecord(
        id = id, macroId = "sample", macroVersion = "1.0.0", triggerType = "manual",
        startedAt = Instant.ofEpochSecond(second.toLong()),
        endedAt = Instant.ofEpochSecond(second.toLong(), 1_000_000),
        status = RunStatus.SUCCESS, steps = emptyList(), dryRun = false,
    )
}
