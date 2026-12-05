package ru.voboost

import android.net.LocalSocketAddress
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import ru.voboost.ota.AndroidDaemonSocketFactory
import ru.voboost.ota.DaemonSocketFactory
import ru.voboost.ota.LocalSocketDaemonOtaGateway
import ru.voboost.ota.socketOperationWithDeadline
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.UUID

internal const val APP_LOG_MAX_BATCH_RECORDS = 64
internal const val APP_LOG_MAX_BATCH_BYTES = 256 * 1024
internal const val APP_LOG_MAX_BATCH_AGE_MS = 250L
internal const val APP_LOG_MAX_SPOOL_BYTES = 2 * 1024 * 1024L
internal const val APP_LOG_SOCKET_TIMEOUT_MS = 3_000

internal data class AppLogRecord(
    val level: String,
    val component: String,
    val message: String,
    val fields: Map<String, String> = emptyMap(),
) {
    init {
        require(level == "debug" || level == "info" || level == "error")
        // Byte-identical to the daemon's canonical_log contract: components
        // are bounded in UTF-8 bytes, not UTF-16 chars, and no ISO control
        // survives anywhere in a record the daemon must accept.
        require(component.isNotBlank() && component.toByteArray(Charsets.UTF_8).size <= 64)
        require(component.none(Char::isISOControl) && message.none(Char::isISOControl))
        require(message.toByteArray(Charsets.UTF_8).size <= 8 * 1024)
        require(fields.size <= 32)
    }

    fun json(): JSONObject =
        JSONObject()
            .put("level", level)
            .put("component", component)
            .put("message", message)
            .put("fields", JSONObject(fields))
}

internal data class AppLogBatch(val id: String, val records: List<AppLogRecord>) {
    init {
        require(BATCH_ID.matches(id))
        require(records.isNotEmpty() && records.size <= APP_LOG_MAX_BATCH_RECORDS)
        require(encoded().size <= APP_LOG_MAX_BATCH_BYTES)
    }

    fun encoded(): ByteArray =
        JSONObject()
            .put("schemaVersion", 1)
            .put("batchId", id)
            .put("records", JSONArray(records.map(AppLogRecord::json)))
            .toString()
            .toByteArray(Charsets.UTF_8)

    companion object {
        private val BATCH_ID = Regex("[0-9a-f]{32}")

        fun new(records: List<AppLogRecord>): AppLogBatch = AppLogBatch(UUID.randomUUID().toString().replace("-", ""), records)
    }
}

internal fun interface AppLogBatchSender {
    /** Returns the acknowledged batch ID. */
    fun send(encodedBatch: ByteArray): String
}

internal class DaemonAppLogBatchSender(
    private val sockets: DaemonSocketFactory =
        AndroidDaemonSocketFactory(
            LocalSocketAddress(SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM),
            APP_LOG_SOCKET_TIMEOUT_MS,
        ),
) : AppLogBatchSender {
    override fun send(encodedBatch: ByteArray): String {
        require(encodedBatch.isNotEmpty() && encodedBatch.size <= APP_LOG_MAX_BATCH_BYTES)
        return sockets.create().use { socket ->
            socket.connect()
            require(socket.peerCredentials().uid == LocalSocketDaemonOtaGateway.EXPECTED_DAEMON_UID) { "Untrusted log socket peer" }
            socketOperationWithDeadline("log-exchange", APP_LOG_SOCKET_TIMEOUT_MS, socket::abort) {
                val output = DataOutputStream(socket.output)
                output.writeInt(encodedBatch.size)
                output.write(encodedBatch)
                output.flush()
                val input = DataInputStream(socket.input)
                val length = input.readInt()
                require(length == 32)
                val ack = ByteArray(length).also(input::readFully).toString(Charsets.US_ASCII)
                require(ack.matches(Regex("[0-9a-f]{32}"))) { "Malformed app log ACK" }
                ack
            }
        }
    }

    private companion object {
        const val SOCKET_PATH = "/data/voboost/run/daemon.sock"
    }
}

/** App-private, atomic retry spool. Canonical persistence remains daemon-owned. */
internal class AppLogSpool(
    private val directory: File,
    private val sender: AppLogBatchSender,
    private val maximumBytes: Long = APP_LOG_MAX_SPOOL_BYTES,
    private val fileOps: AppFileOps = platformAppFileOps,
) {
    private data class SpoolFile(val file: File, val identity: AppFileIdentity) {
        val id: String get() = file.name.removePrefix("batch-").substringBefore('.')
        val retry: Boolean get() = file.name.endsWith(RETRY_SUFFIX)
    }

    private enum class Priority { DEBUG, INFO, ERROR, LOSS_NOTICE }

    private data class StoredBatch(val bytes: ByteArray, val priority: Priority)

    private data class EvictionCandidate(val entry: SpoolFile?, val bytes: Long, val priority: Priority)

    private var mismatchEpisodeReported = false

    @Synchronized
    fun persist(batch: AppLogBatch): File {
        val files = pending()
        val destination = File(directory, batchName(batch.id))
        val bytes = batch.encoded()
        val existing = files.firstOrNull { it.id == batch.id }
        if (existing != null) {
            check(read(existing).contentEquals(bytes)) { "existing app log batch ID has different bytes" }
            return existing.file
        }
        val removedError = admit(destination, bytes, batch.records.maxOf { priority(it.level) }, files)
        if (removedError) recordOverflow()
        return destination
    }

    @Synchronized
    fun deliverPending(): Int {
        var delivered = 0
        while (true) {
            val entry = markForRetry(pending().firstOrNull() ?: break)
            val batch = checkedBatch(entry) ?: continue
            try {
                val ack = sender.send(batch.bytes)
                check(ack == entry.id) { ACK_MISMATCH_MESSAGE }
                remove(entry)
                mismatchEpisodeReported = false
                delivered++
            } catch (error: Exception) {
                if (!isQuarantinable(error)) throw error
                // A batch the daemon persistently refuses would otherwise block
                // every later batch forever; quarantine it and keep delivering.
                quarantine(entry)
                // The diagnostic uses this same spool. Keep it from generating
                // another diagnostic when the peer also refuses its batch.
                // Only a successful ACK ends the continuous mismatch episode.
                if (!mismatchEpisodeReported) {
                    mismatchEpisodeReported = true
                    Logger.error(
                        "app-log-spool",
                        "one app log batch was quarantined: ${error.javaClass.simpleName}: ${error.message}",
                    )
                }
            }
        }
        return delivered
    }

    private fun markForRetry(entry: SpoolFile): SpoolFile =
        withDirectory { authority ->
            val marked =
                if (entry.retry) {
                    requireEntry(authority, entry)
                    entry
                } else {
                    move(authority, entry, "${entry.file.name}$RETRY_SUFFIX")
                }
            // Sync even an existing mark in case a previous sync failed after the rename.
            authority.sync()
            marked
        }

    /**
     * After local validation, a mismatched ACK is the only response that
     * quarantines the batch. Transport failures leave it marked for retry.
     */
    private fun isQuarantinable(error: Exception): Boolean = error is IllegalStateException && error.message == ACK_MISMATCH_MESSAGE

    /**
     * Keep rejected batches in a bounded quarantine so delivery can continue.
     */
    private fun quarantine(entry: SpoolFile) {
        withDirectory { authority ->
            move(authority, entry, "${batchName(entry.id)}.quarantined")
            authority.sync()
            // Sorted oldest-first: keep the newest MAX_QUARANTINED_BATCHES
            // entries and remove the older overflow.
            quarantinedBatches(authority).dropLast(MAX_QUARANTINED_BATCHES).forEach { candidate ->
                AppSecureFiles.requireBoundPrivateDirectory(fileOps, directory, authority)
                requireEntry(authority, candidate)
                authority.remove(candidate.file.name)
            }
            authority.sync()
        }
    }

    private fun move(
        authority: AppDirectoryAuthority,
        entry: SpoolFile,
        name: String,
    ): SpoolFile {
        requireEntry(authority, entry)
        if (authority.lstat(name) != null) throw IOException("App log batch destination already exists")
        authority.rename(entry.file.name, name)
        val moved = spoolFile(authority, name)
        if (!moved.identity.sameObject(entry.identity) || moved.identity.size != entry.identity.size ||
            authority.lstat(entry.file.name) != null
        ) {
            throw IOException("App log batch identity changed during rename")
        }
        AppSecureFiles.requireBoundPrivateDirectory(fileOps, directory, authority)
        return moved
    }

    private fun requireEntry(
        authority: AppDirectoryAuthority,
        entry: SpoolFile,
    ) {
        if (authority.lstat(entry.file.name) != entry.identity) throw IOException("App log batch identity changed")
    }

    private fun quarantinedBatches(authority: AppDirectoryAuthority): List<SpoolFile> =
        authority.listNames()
            .filter { QUARANTINED_FILE.matches(it) }
            .map { spoolFile(authority, it) }
            .sortedWith(
                compareBy({ it.identity.modifiedSeconds }, { it.identity.modifiedNanoseconds }, { it.file.name }),
            )

    private fun pending(): List<SpoolFile> {
        require(directory.isDirectory || directory.mkdirs())
        return withDirectory { authority ->
            authority.listNames()
                .filter { it.matches(BATCH_FILE) }
                .map { spoolFile(authority, it) }
                .sortedWith(
                    compareBy<SpoolFile>(
                        { !it.retry },
                        { it.identity.modifiedSeconds },
                        { it.identity.modifiedNanoseconds },
                        { it.file.name },
                    ),
                )
        }
    }

    private fun <T> withDirectory(action: (AppDirectoryAuthority) -> T): T =
        fileOps.openPrivateDirectory(directory).use { authority ->
            AppSecureFiles.requireBoundPrivateDirectory(fileOps, directory, authority)
            action(authority)
        }

    private fun spoolFile(
        authority: AppDirectoryAuthority,
        name: String,
    ): SpoolFile {
        val identity = authority.lstat(name) ?: throw IOException("App log batch disappeared")
        AppSecureFiles.requireExactFile(identity, fileOps.effectiveUid(), fileOps.effectiveGid(), null, "App log batch")
        return SpoolFile(File(directory, name), identity)
    }

    private fun admit(
        destination: File,
        bytes: ByteArray,
        priority: Priority,
        files: List<SpoolFile>,
    ): Boolean {
        var total = files.sumOf { it.identity.size } + bytes.size
        var count = files.size + 1
        var retained = true
        var removedError = false
        if (overQuota(total, count)) {
            val queued =
                files.mapNotNull { entry ->
                    val stored = checkedBatch(entry)
                    if (stored == null) {
                        total -= entry.identity.size
                        count--
                    }
                    if (stored == null || entry.retry) null else EvictionCandidate(entry, entry.identity.size, stored.priority)
                }
            val evictable = queued.filterNot { it.priority == Priority.LOSS_NOTICE }
            if (total - evictable.sumOf { it.bytes } > maximumBytes && !overQuota(total - bytes.size, count - 1)) {
                // No amount of eviction could fit the incoming batch alongside the protected files.
                return priority == Priority.ERROR
            }
            val incoming = EvictionCandidate(null, bytes.size.toLong(), priority)
            // Files arrive sorted oldest first, and equal priorities keep that order.
            for (candidate in (evictable + incoming).sortedBy { it.priority }) {
                if (!overQuota(total, count)) break
                if (candidate.entry != null) remove(candidate.entry) else retained = false
                total -= candidate.bytes
                count--
                removedError = removedError || candidate.priority == Priority.ERROR
            }
        }
        if (retained) {
            AppSecureFiles.writeAtomically(
                destination,
                bytes,
                fileOps = fileOps,
                expectedTarget = AppExpectedTarget(null),
                childrenBound = AppSecureFiles.DirectoryChildrenBound.LOG_SPOOL,
            )
        }
        return removedError
    }

    private fun overQuota(
        bytes: Long,
        count: Int,
    ): Boolean = bytes > maximumBytes || count > MAX_PENDING_BATCHES

    private fun recordOverflow() {
        val files = pending().mapNotNull { entry -> checkedBatch(entry)?.let { entry to it.priority } }
        if (files.any { (_, priority) -> priority == Priority.LOSS_NOTICE }) return
        val loss =
            AppLogBatch.new(
                listOf(
                    AppLogRecord(
                        "error",
                        "app-log-spool",
                        "messages were discarded because the app log spool was full",
                        mapOf("event" to "spool-overflow-loss"),
                    ),
                ),
            )
        admit(File(directory, batchName(loss.id)), loss.encoded(), Priority.LOSS_NOTICE, files.map { it.first })
    }

    private fun checkedBatch(entry: SpoolFile): StoredBatch? {
        if (entry.identity.size <= APP_LOG_MAX_BATCH_BYTES) {
            val bytes = read(entry)
            try {
                val document = bytes.decodeToString(throwOnInvalidSequence = true)
                return StoredBatch(bytes, StoredBatchReader(document).priority(entry.id))
            } catch (_: CharacterCodingException) {
                // Invalid UTF-8 in the wire or an unpaired escape in a string.
            } catch (_: InvalidStoredBatch) {
                // The complete owned file violates the canonical wire shape.
            }
        }
        quarantine(entry)
        return null
    }

    private fun priority(level: String): Priority =
        when (level) {
            "debug" -> Priority.DEBUG
            "info" -> Priority.INFO
            "error" -> Priority.ERROR
            else -> throw IOException("Invalid app log record level")
        }

    private fun read(entry: SpoolFile): ByteArray {
        check(fileOps.lstat(entry.file) == entry.identity) { "app log batch identity changed" }
        val bytes =
            AppSecureFiles.readBounded(entry.file, APP_LOG_MAX_BATCH_BYTES.toLong(), fileOps)
                ?: error("app log batch disappeared")
        check(fileOps.lstat(entry.file) == entry.identity) { "app log batch identity changed" }
        return bytes
    }

    private fun remove(entry: SpoolFile) {
        AppSecureFiles.clearExact(
            entry.file,
            fileOps = fileOps,
            expectedIdentity = entry.identity,
            childrenBound = AppSecureFiles.DirectoryChildrenBound.LOG_SPOOL,
        )
    }

    private class InvalidStoredBatch : Exception()

    /** Checks the wire shape and string bounds. Validation after normalization and redaction stays daemon-owned. */
    private class StoredBatchReader(private val document: String) {
        private var offset = 0

        fun priority(id: String): Priority {
            var highest = Priority.DEBUG
            struct(BATCH_KEYS, BATCH_KEYS.size) { field ->
                when (field) {
                    0 -> expect('1')
                    1 -> validate(string() == id)
                    2 -> {
                        expect('[')
                        var count = 0
                        elements(']') {
                            validate(++count <= APP_LOG_MAX_BATCH_RECORDS)
                            highest = maxOf(highest, record())
                        }
                        validate(count > 0)
                    }
                }
            }
            validate(peek() == null)
            return highest
        }

        private fun record(): Priority {
            var priority = Priority.DEBUG
            var lossNotice = false
            struct(RECORD_KEYS, 3) { field ->
                when (field) {
                    0 -> priority = level()
                    1 -> validate(validText(string(), 64, allowEmpty = false))
                    2 -> validate(validText(string(), 8 * 1024, allowLines = true))
                    3 -> {
                        val fields = mutableMapOf<String, String>()
                        expect('{')
                        elements('}') {
                            val key = string()
                            expect(':')
                            fields[key] = string()
                        }
                        validate(fields.size <= 32)
                        validate(fields.all { (key, value) -> validText(key, 64, allowEmpty = false) && validText(value, 1024) })
                        lossNotice = fields["event"] == "spool-overflow-loss"
                    }
                }
            }
            return if (lossNotice) Priority.LOSS_NOTICE else priority
        }

        private fun level(): Priority {
            val label = stringLevel()
            return when (label) {
                "debug" -> Priority.DEBUG
                "info" -> Priority.INFO
                "error" -> Priority.ERROR
                else -> throw InvalidStoredBatch()
            }
        }

        private fun stringLevel(): String {
            if (!take('{')) return string()
            // serde_json also accepts a unit enum variant as a single-entry object.
            val name = string()
            expect(':')
            expect('n')
            "ull".forEach(::expectUnspaced)
            expect('}')
            return name
        }

        private fun validText(
            text: String,
            maximumBytes: Int,
            allowEmpty: Boolean = true,
            allowLines: Boolean = false,
        ): Boolean =
            (allowEmpty || text.isNotEmpty()) && text.toByteArray(Charsets.UTF_8).size <= maximumBytes &&
                text.none { it.isISOControl() && !(allowLines && (it == '\n' || it == '\t')) }

        private inline fun struct(
            names: List<String>,
            required: Int,
            member: (Int) -> Unit,
        ) {
            // serde_json accepts structs as named objects or ordered arrays.
            if (take('{')) {
                val seen = BooleanArray(names.size)
                elements('}') {
                    val index = names.indexOf(string())
                    validate(index >= 0 && !seen[index])
                    seen[index] = true
                    expect(':')
                    member(index)
                }
                validate((0 until required).all { seen[it] })
            } else {
                expect('[')
                var index = 0
                elements(']') {
                    validate(index < names.size)
                    member(index++)
                }
                validate(index >= required)
            }
        }

        private inline fun elements(
            end: Char,
            element: () -> Unit,
        ) {
            if (take(end)) return
            do {
                element()
                if (take(end)) return
            } while (take(','))
            throw InvalidStoredBatch()
        }

        private fun string(): String {
            expect('"')
            val start = offset - 1
            var escaped = false
            while (offset < document.length) {
                val char = document[offset++]
                when {
                    char == '"' -> {
                        if (!escaped) return document.substring(start + 1, offset - 1)
                        val decoded = JSONTokener(document.substring(start, offset)).nextValue() as String
                        decoded.encodeToByteArray(throwOnInvalidSequence = true)
                        return decoded
                    }
                    char == '\\' -> {
                        escaped = true
                        val escape = document.getOrNull(offset++) ?: throw InvalidStoredBatch()
                        if (escape == 'u') {
                            repeat(4) { validate(document.getOrNull(offset++) in HEX_DIGITS) }
                        } else {
                            validate(escape in "\"\\/bfnrt")
                        }
                    }
                    else -> validate(char >= ' ')
                }
            }
            throw InvalidStoredBatch()
        }

        private fun peek(): Char? {
            while (document.getOrNull(offset) in JSON_WHITESPACE) offset++
            return document.getOrNull(offset)
        }

        private fun take(expected: Char): Boolean = (peek() == expected).also { if (it) offset++ }

        private fun expect(expected: Char) = validate(take(expected))

        private fun expectUnspaced(expected: Char) = validate(document.getOrNull(offset++) == expected)

        private fun validate(valid: Boolean) {
            if (!valid) throw InvalidStoredBatch()
        }

        private companion object {
            val BATCH_KEYS = listOf("schemaVersion", "batchId", "records")
            val RECORD_KEYS = listOf("level", "component", "message", "fields")
            val JSON_WHITESPACE = setOf(' ', '\t', '\n', '\r')
            val HEX_DIGITS = ('0'..'9').toSet() + ('a'..'f') + ('A'..'F')
        }
    }

    private companion object {
        const val RETRY_SUFFIX = ".retry"
        val BATCH_FILE = Regex("batch-[0-9a-f]{32}\\.json(?:\\.retry)?")
        val QUARANTINED_FILE = Regex("batch-[0-9a-f]{32}\\.json\\.quarantined")
        const val MAX_QUARANTINED_BATCHES = 8

        // Leave room for quarantine and one atomic-write temporary file.
        val MAX_PENDING_BATCHES = AppSecureFiles.DirectoryChildrenBound.LOG_SPOOL.maximum - MAX_QUARANTINED_BATCHES - 1
        const val ACK_MISMATCH_MESSAGE = "daemon ACK batch ID mismatch"

        fun batchName(id: String): String = "batch-$id.json"
    }
}

internal class AppLogBatchBuilder(private val startedAtMs: Long) {
    private val records = mutableListOf<AppLogRecord>()

    /**
     * The FULL encoded envelope, exactly as [AppLogBatch.encoded] will emit it
     * at close (schema prefix, 32-hex batch ID, record separators, closing
     * braces) — never the bare sum of record JSON. A record is admitted only
     * when the resulting batch provably satisfies the close-time size
     * requirement, so a successful `offer` sequence guarantees a valid close.
     */
    private fun fullEnvelopeBytes(candidateRecords: List<AppLogRecord>): Int =
        JSONObject()
            .put("schemaVersion", 1)
            .put("batchId", "0".repeat(32))
            .put("records", JSONArray(candidateRecords.map(AppLogRecord::json)))
            .toString()
            .toByteArray(Charsets.UTF_8)
            .size

    fun offer(
        record: AppLogRecord,
        nowMs: Long,
    ): Boolean {
        if (records.isNotEmpty() &&
            (
                records.size >= APP_LOG_MAX_BATCH_RECORDS ||
                    nowMs - startedAtMs >= APP_LOG_MAX_BATCH_AGE_MS
            )
        ) {
            return false
        }
        // The placeholder ID is exactly as long as the minted one, so this is
        // the true close-time size, not an estimate.
        if (fullEnvelopeBytes(records + record) > APP_LOG_MAX_BATCH_BYTES) {
            return false
        }
        records += record
        return true
    }

    fun mustClose(nowMs: Long): Boolean =
        records.lastOrNull()?.level == "error" ||
            records.size == APP_LOG_MAX_BATCH_RECORDS ||
            fullEnvelopeBytes(records) >= APP_LOG_MAX_BATCH_BYTES ||
            nowMs - startedAtMs >= APP_LOG_MAX_BATCH_AGE_MS

    fun close(): AppLogBatch = AppLogBatch.new(records.toList())
}
