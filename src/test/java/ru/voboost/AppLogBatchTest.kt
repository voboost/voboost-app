package ru.voboost

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppLogBatchTest {
    @Test fun producerContextUsesExistingFieldsWithoutChangingWireKeys() {
        val fields = mapOf("producerTimestamp" to "2026-10-26T09:00:00.000Z", "event" to "log.line", "outcome" to "info")
        val batch = AppLogBatch.new(listOf(AppLogRecord("info", "wire", "line \"quoted\"", fields)))
        val wire = JSONObject(batch.encoded().toString(Charsets.UTF_8))
        assertEquals(setOf("schemaVersion", "batchId", "records"), wire.keys().asSequence().toSet())
        val record = wire.getJSONArray("records").getJSONObject(0)
        assertEquals(setOf("level", "component", "message", "fields"), record.keys().asSequence().toSet())
        val restored = record.getJSONObject("fields")
        fields.forEach { (key, value) -> assertEquals(value, restored.getString(key)) }
        assertEquals("line \"quoted\"", record.getString("message"))
    }

    private companion object {
        const val MAX_QUARANTINED_BATCHES = 8
    }

    @Test fun exactRecordAndTimeLimitsCloseBatch() {
        val builder = AppLogBatchBuilder(1_000)
        repeat(64) { assertTrue(builder.offer(AppLogRecord("debug", "test", "$it"), 1_000)) }
        assertTrue(builder.mustClose(1_000))
        assertFalse(builder.offer(AppLogRecord("info", "test", "overflow"), 1_000))

        val timed = AppLogBatchBuilder(1_000)
        assertTrue(timed.offer(AppLogRecord("info", "test", "first"), 1_000))
        assertTrue(timed.mustClose(1_250))
    }

    @Test fun errorClosesImmediatelyAndWarningIsRejected() {
        val builder = AppLogBatchBuilder(0)
        assertTrue(builder.offer(AppLogRecord("error", "test", "failed"), 0))
        assertTrue(builder.mustClose(0))
        assertThrows(IllegalArgumentException::class.java) {
            AppLogRecord("warning", "test", "invalid")
        }
    }

    @Test fun ackQuarantinesMismatchInsteadOfBlockingDelivery() {
        val directory = Files.createTempDirectory("app-log-spool").toFile()
        val batch = AppLogBatch.new(listOf(AppLogRecord("info", "test", "ready")))
        val mismatch = AppLogSpool(directory, sender = { "0".repeat(32) })
        val persisted = mismatch.persist(batch)
        // A wrong ACK is a permanent protocol rejection: the batch is
        // quarantined rather than blocking all later delivery.
        assertEquals(0, mismatch.deliverPending())
        assertFalse(persisted.exists())
        assertTrue(File(persisted.parentFile, "${persisted.name}.quarantined").exists())

        val accepted = AppLogSpool(directory, sender = { batch.id })
        // A quarantined batch is never replayed to the daemon.
        assertEquals(0, accepted.deliverPending())
        assertTrue(File(persisted.parentFile, "${persisted.name}.quarantined").exists())
        directory.deleteRecursively()
    }

    @Test fun overdueQuarantineKeepsLaterBatchesDeliverable() {
        val directory = Files.createTempDirectory("app-log-spool-quarantine").toFile()
        val stuck = AppLogBatch.new(listOf(AppLogRecord("info", "test", "stuck")))
        val later = AppLogBatch.new(listOf(AppLogRecord("info", "test", "later")))
        val pendingIds = ArrayDeque(listOf(stuck.id, later.id))
        var seenStuck = false
        val spool =
            AppLogSpool(
                directory,
                sender = {
                    val id = pendingIds.removeFirst()
                    // The daemon persistently refuses to ACK the first batch ID.
                    if (id == stuck.id) {
                        seenStuck = true
                        "f".repeat(32)
                    } else {
                        check(seenStuck)
                        id
                    }
                },
            )
        spool.persist(stuck)
        Thread.sleep(5)
        spool.persist(later)

        assertEquals(1, spool.deliverPending())
        val names = directory.listFiles().orEmpty().map { it.name }
        assertTrue(names.any { it == "batch-${stuck.id}.json.quarantined" })
        assertTrue(names.none { it == "batch-${stuck.id}.json" })
        assertTrue(names.none { it == "batch-${later.id}.json" })
        directory.deleteRecursively()
    }

    @Test fun corruptOwnedBatchesKeepTheirBytesInQuarantineAndDoNotBlockDelivery() {
        val directory = spoolDirectory("app-log-spool-corrupt-head")
        try {
            val pending =
                listOf(
                    "1".repeat(32) to """{"schemaVersion":1,"batchId":"${"1".repeat(32)}","records":[""".toByteArray(),
                    "2".repeat(32) to """[1,"${"f".repeat(32)}",[["info","app","wrong file ID"]]]""".toByteArray(),
                    "3".repeat(32) to """[1,"${"3".repeat(32)}",[["info","app","bad field",{"event":false}]]]""".toByteArray(),
                    "4".repeat(32) to """[1,"${"4".repeat(32)}",[["info","app","trailing bytes"]]]{""".toByteArray(),
                    "5".repeat(32) to byteArrayOf(0xc0.toByte(), 0x80.toByte()),
                    "6".repeat(32) to ByteArray(APP_LOG_MAX_BATCH_BYTES + 1) { ' '.code.toByte() },
                    "7".repeat(32) to byteArrayOf(),
                )
            pending.forEachIndexed { index, (id, bytes) ->
                val suffix = if (index == 0) ".json.retry" else ".json"
                val file = File(directory, "batch-$id$suffix")
                AppSecureFiles.writeAtomically(file, bytes)
                assertTrue(file.setLastModified(1L))
            }
            val later = AppLogBatch.new(listOf(AppLogRecord("info", "test", "later")))
            val sent = mutableListOf<ByteArray>()
            val spool =
                AppLogSpool(directory, {
                    sent += it
                    if (it.contentEquals(later.encoded())) later.id else throw EOFException("daemon rejected invalid batch")
                })
            spool.persist(later)

            assertEquals(1, spool.deliverPending())
            assertArrayEquals(later.encoded(), sent.single())
            assertEquals(pending.map { "batch-${it.first}.json.quarantined" }.toSet(), directory.list().orEmpty().toSet())
            pending.forEach { (id, bytes) -> assertArrayEquals(bytes, File(directory, "batch-$id.json.quarantined").readBytes()) }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun transientTransportFailureRetriesRustLegacyBatchesByteForByte() {
        val directory = spoolDirectory("app-log-spool-legacy-transport")
        try {
            val headId = "a".repeat(32)
            val legacy =
                """
                [1, "$headId", [
                    [{"info": null}," ","line 1\n\tline 2"],
                    {"level":"debug","component":"\uD83D\uDE80","message":"context","fields":{"k":"old","k":"new"}}
                ]]
                """.toByteArray()
            val persisted = File(directory, "batch-$headId.json")
            AppSecureFiles.writeAtomically(persisted, legacy)
            assertTrue(persisted.setLastModified(1L))
            val later = AppLogBatch.new(listOf(AppLogRecord("info", "test", "later")))
            val failures = ArrayDeque(listOf(EOFException("lost ACK"), SocketTimeoutException("timed out")))
            val sent = mutableListOf<ByteArray>()
            val sender =
                AppLogBatchSender {
                    sent += it
                    if (failures.isNotEmpty()) throw failures.removeFirst()
                    if (it.contentEquals(legacy)) headId else later.id
                }
            val spool = AppLogSpool(directory, sender)
            spool.persist(later)
            assertThrows(EOFException::class.java) { spool.deliverPending() }
            assertThrows(SocketTimeoutException::class.java) { AppLogSpool(directory, sender).deliverPending() }
            assertEquals(setOf("batch-$headId.json.retry", "batch-${later.id}.json"), directory.list().orEmpty().toSet())
            assertArrayEquals(legacy, File(directory, "batch-$headId.json.retry").readBytes())

            assertEquals(2, AppLogSpool(directory, sender).deliverPending())
            assertEquals(4, sent.size)
            sent.take(3).forEach { assertArrayEquals(legacy, it) }
            assertArrayEquals(later.encoded(), sent.last())
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun quotaAdmissionQuarantinesMalformedLossNoticeWithoutEvictingValidBatch() {
        val directory = spoolDirectory("app-log-spool-corrupt-quota")
        try {
            val corruptId = "0".repeat(32)
            val corrupt =
                """
                [1,"$corruptId",[
                    ["error","app","invalid notice",{"event":"spool-overflow-loss"}],
                    ["nonsense","app","invalid level"]
                ]]
                """.toByteArray()
            AppSecureFiles.writeAtomically(File(directory, "batch-$corruptId.json"), corrupt)
            val older = AppLogBatch.new(listOf(AppLogRecord("debug", "app", "retained older batch")))
            val incoming = AppLogBatch.new(listOf(AppLogRecord("info", "app", "retained new batch")))
            val sent = mutableSetOf<String>()
            val spool =
                AppLogSpool(
                    directory,
                    sender = { JSONObject(it.toString(Charsets.UTF_8)).getString("batchId").also(sent::add) },
                    maximumBytes = (older.encoded().size + incoming.encoded().size).toLong(),
                )
            spool.persist(older)
            spool.persist(incoming)

            assertEquals(2, spool.deliverPending())
            assertEquals(setOf(older.id, incoming.id), sent)
            assertArrayEquals(corrupt, File(directory, "batch-$corruptId.json.quarantined").readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun quarantineStaysBoundedWhileKeepsDelivering() {
        val directory = Files.createTempDirectory("app-log-spool-quarantine-bound").toFile()
        val spool =
            AppLogSpool(
                directory,
                sender = {
                    // Every batch is permanently refused: a wrong ACK each time.
                    "0".repeat(32)
                },
            )
        val ids = mutableListOf<String>()
        repeat(12) { index ->
            val batch = AppLogBatch.new(listOf(AppLogRecord("error", "test", "mismatch-$index")))
            ids.add(batch.id)
            spool.persist(batch)
            assertEquals(0, spool.deliverPending())
            Thread.sleep(2)
        }
        val quarantined = directory.listFiles().orEmpty().filter { it.name.endsWith(".quarantined") }
        assertEquals(MAX_QUARANTINED_BATCHES, quarantined.size)
        // The quarantine keeps the NEWEST batches and drops the oldest overflow.
        val quarantinedIds = quarantined.map { it.name.removePrefix("batch-").removeSuffix(".json.quarantined") }.toSet()
        assertEquals(ids.takeLast(MAX_QUARANTINED_BATCHES).toSet(), quarantinedIds)
        val names = directory.listFiles().orEmpty().map { it.name }
        assertEquals(0, names.count { it.matches(Regex("batch-[0-9a-f]{32}\\.json")) })
        directory.deleteRecursively()
    }

    @Test fun quarantineTrimRejectsFileWithUnsafeMode() {
        val directory = Files.createTempDirectory(File("build").toPath(), "app-log-spool-quarantine-").toFile()
        try {
            val spool = AppLogSpool(directory, sender = { "0".repeat(32) })
            repeat(MAX_QUARANTINED_BATCHES - 1) {
                spool.persist(AppLogBatch.new(listOf(AppLogRecord("info", "test", "rejected-$it"))))
                assertEquals(0, spool.deliverPending())
            }
            val invalid = File(directory, "batch-${"0".repeat(32)}.json.quarantined").apply { writeText("fixture") }
            Files.setPosixFilePermissions(invalid.toPath(), setOf(PosixFilePermission.OWNER_READ))
            assertTrue(invalid.setLastModified(1L))
            val batch = AppLogBatch.new(listOf(AppLogRecord("info", "test", "rejected")))
            spool.persist(batch)

            assertThrows(IOException::class.java) { spool.deliverPending() }
            assertEquals("fixture", invalid.readText())
            assertTrue(File(directory, "batch-${batch.id}.json.quarantined").isFile)
            assertEquals(0, spool.deliverPending())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun spoolRejectsSymlinkAndHardlinkWithoutTouchingVictim() {
        val directory = Files.createTempDirectory("app-log-spool-substitution").toFile()
        val victim = File(directory, "victim").apply { writeText("private") }
        Files.setPosixFilePermissions(
            victim.toPath(),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
        val sends = AtomicInteger()
        val spool =
            AppLogSpool(directory, {
                sends.incrementAndGet()
                "0".repeat(32)
            })

        val symlink = File(directory, "batch-${"0".repeat(32)}.json")
        Files.createSymbolicLink(symlink.toPath(), victim.toPath())
        assertThrows(IOException::class.java) { spool.deliverPending() }
        assertEquals("private", victim.readText())
        assertEquals(0, sends.get())
        Files.delete(symlink.toPath())

        val hardlink = File(directory, "batch-${"1".repeat(32)}.json")
        Files.createLink(hardlink.toPath(), victim.toPath())
        assertThrows(IOException::class.java) { spool.deliverPending() }
        assertEquals("private", victim.readText())
        assertEquals(0, sends.get())
        Files.delete(hardlink.toPath())

        directory.deleteRecursively()
    }

    @Test fun successfulOffersGuaranteeValidCloseAcrossEnvelopeBoundary() {
        // Maximum-size valid messages whose raw record JSON sums sit below
        // the batch bound while the FULL envelope (commas, batchId, braces)
        // would exceed it: admission must account the real close-time bytes.
        val builder = AppLogBatchBuilder(0)
        val long = AppLogRecord("info", "probe", "界".repeat(2048))
        var admitted = 0
        while (builder.offer(long, 0)) admitted++
        assertTrue("admitted some records", admitted > 0)
        val batch = builder.close()
        assertTrue(
            "close must succeed after successful offers",
            batch.encoded().size <= APP_LOG_MAX_BATCH_BYTES,
        )
        // N-1 / N / N+1 boundary: exactly at the bound offers still succeed
        // and close; one byte beyond it the next offer is refused.
        val tail = AppLogBatchBuilder(0)
        val mid = AppLogRecord("info", "probe", "x".repeat(1024))
        var count = 0
        while (tail.offer(mid, 0)) count++
        assertTrue(tail.close().encoded().size <= APP_LOG_MAX_BATCH_BYTES)
        assertTrue("boundary exercised", count > 32)
    }

    @Test fun sixtyFiveSmallBatchesSurviveSenderOutageAndDrainOnRecovery() {
        val directory = Files.createTempDirectory("app-log-spool").toFile()
        val available = java.util.concurrent.atomic.AtomicBoolean(false)
        val delivered = AtomicInteger(0)
        val sender =
            AppLogBatchSender { encoded ->
                if (!available.get()) throw IOException("sender unavailable")
                delivered.incrementAndGet()
                JSONObject(encoded.toString(Charsets.UTF_8)).getString("batchId")
            }
        val spool = AppLogSpool(directory, sender)
        repeat(65) { spool.persist(AppLogBatch.new(listOf(AppLogRecord("info", "probe", "seed-$it")))) }
        assertEquals(65, directory.listFiles()!!.size)
        runCatching { spool.deliverPending() }
        // Unexpected persistence must not have been required for the outage.
        available.set(true)
        repeat(3) { runCatching { spool.deliverPending() } }
        assertEquals(
            "a recovered sender drains the whole admissible backlog",
            65,
            delivered.get(),
        )
    }

    @Test fun daemonRecordContractRejectsControlAndOversizeComponent() {
        assertThrows(IllegalArgumentException::class.java) {
            AppLogRecord("info", "probe", "line1\nline2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AppLogRecord("info", "control\u0001", "ok")
        }
        assertThrows(IllegalArgumentException::class.java) {
            // 33 CJK chars = 99 UTF-8 bytes > 64-byte daemon component bound.
            AppLogRecord("info", "界".repeat(33), "ok")
        }
        // In-bounds Unicode component is accepted.
        AppLogRecord("info", "界".repeat(10), "message")
    }

    @Test fun lostAckOfLegacyBatchSurvivesConcurrentOverflowAndRestart() {
        val directory = spoolDirectory("app-log-spool-retry")
        val executor = Executors.newFixedThreadPool(2)
        val published = CountDownLatch(1)
        val loseAck = CountDownLatch(1)
        val pressureStarted = CountDownLatch(1)
        val headId = "a".repeat(32)
        val legacy =
            """{"schemaVersion":1, "batchId":"$headId", "records":[""" +
                """{"level":"debug","component":"test","message":"${"x".repeat(220)}","fields":{}},""" +
                """{"level":"info","component":"test","message":"already published","fields":{}}]}"""
        val quota = 620L
        try {
            AppSecureFiles.writeAtomically(File(directory, "batch-$headId.json"), legacy.toByteArray())
            val outage =
                AppLogSpool(
                    directory,
                    sender = {
                        assertArrayEquals(legacy.toByteArray(), it)
                        published.countDown()
                        check(loseAck.await(5, TimeUnit.SECONDS))
                        throw IOException("ACK lost after persistence")
                    },
                    maximumBytes = quota,
                )
            val delivery =
                executor.submit {
                    assertThrows(IOException::class.java) { outage.deliverPending() }
                }
            assertTrue(published.await(5, TimeUnit.SECONDS))
            val pressure =
                executor.submit {
                    pressureStarted.countDown()
                    outage.persist(AppLogBatch.new(listOf(AppLogRecord("debug", "test", "y".repeat(220)))))
                }
            assertTrue(pressureStarted.await(5, TimeUnit.SECONDS))
            loseAck.countDown()
            delivery.get(5, TimeUnit.SECONDS)
            pressure.get(5, TimeUnit.SECONDS)
            assertTrue(directory.listFiles().orEmpty().sumOf { it.length() } <= quota)

            val later = AppLogBatch.new(listOf(AppLogRecord("info", "test", "later")))
            val accepted = mutableListOf<String>()
            val recovered =
                AppLogSpool(
                    directory,
                    sender = { bytes ->
                        val id = JSONObject(bytes.toString(Charsets.UTF_8)).getString("batchId")
                        if (id == headId && !bytes.contentEquals(legacy.toByteArray())) {
                            throw IOException("daemon receipt rejects an altered duplicate")
                        }
                        accepted += id
                        id
                    },
                    maximumBytes = quota,
                )
            recovered.persist(AppLogBatch.new(listOf(AppLogRecord("debug", "test", "z".repeat(220)))))
            recovered.persist(later)
            assertTrue(directory.listFiles().orEmpty().sumOf { it.length() } <= quota)
            assertEquals(2, recovered.deliverPending())
            assertEquals(listOf(headId, later.id), accepted)
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        } finally {
            loseAck.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            directory.deleteRecursively()
        }
    }

    @Test fun overflowPreservesTheWholeBatchThatContainsAnError() {
        val directory = spoolDirectory("app-log-spool-severity")
        try {
            val important =
                AppLogBatch.new(
                    listOf(AppLogRecord("debug", "test", "context"), AppLogRecord("error", "test", "failure")),
                )
            val disposable = AppLogBatch.new(listOf(AppLogRecord("debug", "test", "x".repeat(120))))
            val sent = mutableListOf<JSONObject>()
            val spool =
                AppLogSpool(
                    directory,
                    sender = { bytes ->
                        val batch = JSONObject(bytes.toString(Charsets.UTF_8))
                        sent += batch
                        batch.getString("batchId")
                    },
                    maximumBytes = 350,
                )
            spool.persist(important)
            spool.persist(disposable)
            assertTrue(directory.listFiles().orEmpty().sumOf { it.length() } <= 350)
            assertEquals(1, spool.deliverPending())
            assertEquals(important.id, sent.single().getString("batchId"))
            assertEquals(2, sent.single().getJSONArray("records").length())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun spoolDirectory(prefix: String): File {
        val parent = File("build/test-work").absoluteFile.apply { mkdirs() }
        return Files.createTempDirectory(parent.toPath(), prefix).toFile()
    }

    @Test fun errorOnlyOverflowCreatesOneNonrecursiveLossRecord() {
        val directory = spoolDirectory("app-log-spool-overflow")
        try {
            val sender = AppLogBatchSender { error("not delivered") }
            var spool = AppLogSpool(directory, sender, 700)
            repeat(8) {
                if (it == 4) spool = AppLogSpool(directory, sender, 700)
                spool.persist(
                    AppLogBatch.new(
                        listOf(AppLogRecord("error", "test", "failure-$it-${"x".repeat(160)}")),
                    ),
                )
            }
            val records =
                directory.listFiles().orEmpty().flatMap { file ->
                    val batch = JSONObject(file.readText()).getJSONArray("records")
                    (0 until batch.length()).map(batch::getJSONObject)
                }
            val (notices, errors) = records.partition { it.getJSONObject("fields").optString("event") == "spool-overflow-loss" }
            assertEquals(1, notices.size)
            assertEquals(listOf("failure-7-${"x".repeat(160)}"), errors.map { it.getString("message") })
            assertTrue(directory.listFiles().orEmpty().sumOf { it.length() } <= 700)
        } finally {
            directory.deleteRecursively()
        }
    }
}
