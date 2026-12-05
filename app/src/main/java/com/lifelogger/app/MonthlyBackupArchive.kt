package com.lifelogger.app

import android.util.AtomicFile
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import javax.crypto.spec.SecretKeySpec

internal fun backupMonth(timestamp: Long, zone: ZoneId): YearMonth =
    YearMonth.from(Instant.ofEpochMilli(timestamp).atZone(zone))

internal data class BackupRecord(
    val id: String, val timestamp: Long, val attachments: List<Attachment>, val hash: String
)

internal class VaultBackupSnapshot(
    private val source: File,
    private val wrapper: JSONObject,
    private val key: ByteArray,
    private val zone: ZoneId,
    records: List<BackupRecord>,
    val publisher: String,
    val restoredFingerprints: Map<String, String>
) : Closeable {
    val months = records.groupBy { backupMonth(it.timestamp, zone) }
    val journalId = sha256().digest(key).hex()

    fun writeMonth(month: YearMonth, file: File, password: CharArray, checkActive: () -> Unit = {}) {
        val records = months[month].orEmpty()
        val hashes = JSONObject()
        ZipOutputStream(file.outputStream().buffered(), password).use { zip ->
            for (record in records) {
                checkActive()
                val name = "${record.id}.entry"
                val bytes = AtomicFile(File(source, name)).openRead().use {
                    val out = ByteArrayOutputStream()
                    it.copyBounded(out, Vault.MAX_ENCRYPTED_ENTRY_BYTES.toLong(), checkActive)
                    out.toByteArray()
                }
                require(backupDigest(bytes) == record.hash) { "Запись изменилась во время копирования" }
                zip.add(name, bytes.size.toLong()) { zip.write(bytes) }
                hashes.put(name, record.hash)
            }
            val attachments = records.flatMap { it.attachments }.distinctBy { it.id }
            val vaultKey = SecretKeySpec(key, "AES")
            for (attachment in attachments) {
                checkActive()
                val name = "${attachment.id}.blob"
                val blob = File(source, name)
                val size = Vault.maxEncryptedBlob(attachment.size)
                require(blob.length() == size) { "Вложение повреждено" }
                // Validate the immutable source before committing the archive.
                blob.inputStream().buffered().use { raw ->
                    val plain = Vault.Companion.ChunkInput(raw, vaultKey, "attachment:${attachment.id}")
                    require(plain.copyBounded(discardBackupBytes, attachment.size, checkActive) == attachment.size)
                }
                val digest = sha256()
                zip.add(name, size) {
                    DigestInputStream(blob.inputStream().buffered(), digest).use { raw ->
                        require(raw.copyBounded(zip, size, checkActive) == size)
                    }
                }
                hashes.put(name, digest.digest().hex())
            }
            val manifest = JSONObject().put("version", 1).put("month", month.toString())
                .put("zone", zone.id).put("key", wrapper).put("files", hashes).toString().toByteArray(Charsets.UTF_8)
            require(manifest.size <= MonthlyBackupArchive.MAX_MANIFEST)
            zip.add("manifest.json", manifest.size.toLong()) { zip.write(manifest) }
        }
    }

    fun fingerprint(month: YearMonth): String = backupFingerprint(months[month].orEmpty().map { it.hash })

    override fun close() { key.fill(0) }

    private fun ZipOutputStream.add(name: String, size: Long, write: () -> Unit) {
        putNextEntry(ZipParameters().apply {
            fileNameInZip = name
            entrySize = size
            compressionMethod = CompressionMethod.STORE
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.AES
            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        })
        write()
        closeEntry()
    }
}

internal class MonthlyBackupArchive private constructor(
    private val zip: ZipFile,
    val month: YearMonth,
    val zone: ZoneId,
    val wrapper: JSONObject,
    val hashes: Map<String, String>
) {
    fun readEntry(name: String, hash: String, limit: Int): ByteArray = ByteArrayOutputStream().use { out ->
        copy(name, hash, out, limit.toLong()) {}
        out.toByteArray()
    }

    fun extract(name: String, hash: String, target: File, size: Long, checkActive: () -> Unit) {
        AtomicFile(target).writeChecked { out -> require(copy(name, hash, out, size, checkActive) == size) }
    }

    private fun copy(name: String, hash: String, out: OutputStream, limit: Long, checkActive: () -> Unit): Long {
        val header = checkNotNull(zip.getFileHeader(name))
        require(header.uncompressedSize in 0..limit)
        val digest = sha256()
        val length = DigestInputStream(zip.getInputStream(header), digest).use { it.copyBounded(out, limit, checkActive) }
        require(length == header.uncompressedSize && digest.digest().hex() == hash)
        return length
    }

    companion object {
        const val MAX_MANIFEST = 32 * 1024 * 1024
        private val dataName = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(entry|blob)")
        private val hashPattern = Regex("[0-9a-f]{64}")

        fun open(file: File, password: CharArray): MonthlyBackupArchive {
            val zip = ZipFile(file, password)
            val headers = zip.fileHeaders
            require(headers.size in 1..200_001)
            val names = HashSet<String>()
            for (header in headers) {
                require(names.add(header.fileName) && !header.isDirectory && header.isEncrypted &&
                    header.encryptionMethod == EncryptionMethod.AES &&
                    header.aesExtraDataRecord?.aesKeyStrength == AesKeyStrength.KEY_STRENGTH_256)
            }
            val manifest = checkNotNull(zip.getFileHeader("manifest.json"))
            require(manifest.uncompressedSize in 1..MAX_MANIFEST.toLong())
            val bytes = ByteArrayOutputStream()
            zip.getInputStream(manifest).use { it.copyBounded(bytes, MAX_MANIFEST.toLong()) {} }
            val json = JSONObject(bytes.toString(Charsets.UTF_8.name()))
            require(json.getInt("version") == 1)
            val entries = json.getJSONObject("files")
            val hashes = entries.keys().asSequence().associateWith { name ->
                entries.getString(name).also { require(dataName.matches(name) && hashPattern.matches(it)) }
            }
            require(hashes.keys + "manifest.json" == names)
            return MonthlyBackupArchive(zip, YearMonth.parse(json.getString("month")),
                ZoneId.of(json.getString("zone")), json.getJSONObject("key"), hashes)
        }
    }
}

internal val discardBackupBytes = object : OutputStream() {
    override fun write(value: Int) = Unit
    override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
}

internal fun backupDigest(bytes: ByteArray): String = sha256().digest(bytes).hex()

internal fun backupFingerprint(hashes: Iterable<String>): String {
    val digest = sha256()
    for (hash in hashes) digest.update(hash.toByteArray(Charsets.US_ASCII))
    return digest.digest().hex()
}

private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

private fun InputStream.copyBounded(out: OutputStream, limit: Long, checkActive: () -> Unit): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    try {
        while (true) {
            checkActive()
            val count = read(buffer)
            if (count < 0) return total
            total += count
            require(total <= limit)
            out.write(buffer, 0, count)
        }
    } finally { buffer.fill(0) }
}
