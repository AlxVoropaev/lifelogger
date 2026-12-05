package com.lifelogger.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.lifelogger.storage.EncryptedSpool
import com.lifelogger.storage.Mp3Encoder
import com.lifelogger.storage.syncDirectory
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.KeyStore
import java.security.SecureRandom
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

data class Attachment(val id: String, val name: String, val mimeType: String, val size: Long)

data class JournalEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val text: String = "",
    val transcript: String = "",
    val attachments: List<Attachment> = emptyList()
)

data class VaultReadResult(val entries: List<JournalEntry>, val corruptEntryCount: Int)

internal data class JournalDraft(
    val entry: JournalEntry,
    val fromFeed: Boolean,
    val pendingTranscriptionId: String? = null
)

class VaultException(message: String, cause: Throwable? = null) : IOException(message, cause)
class PinRetryException(val secondsRemaining: Long) : IOException("Повторите через $secondsRemaining сек.")

/**
 * Local-only vault. Call its synchronous methods on a worker thread. A random 256-bit data key
 * encrypts each entry and attachment independently. The master password wraps that key for
 * recovery. System authentication authorizes each use of a separate Android Keystore key.
 *
 * Files contain only encrypted payloads. Media is decrypted in bounded blocks in memory.
 *
 * Files are individually atomic, not an entire multi-entry transaction. A failed attachment
 * import can leave an encrypted orphan; it cannot corrupt a previously saved entry. There is
 * no promise of resistance to a rooted process or rollback of a complete old filesystem image.
 */
class Vault(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.noBackupFilesDir, "journal-vault")
    private val metadata get() = AtomicFile(File(root, "vault.json"))
    private val random = SecureRandom()
    private var dataKey: ByteArray? = null
    private var config: JSONObject? = null
    private var session = 0L

    val isInitialized: Boolean
        get() = File(root, "vault.json").exists() || File(root, "vault.json.bak").exists()
    @Synchronized fun needsPinMigration(): Boolean =
        isInitialized && runCatching { readConfig().has("pinDevice") }.getOrDefault(false)

    @Synchronized fun setup(masterPassword: CharArray, deviceCipher: Cipher) {
        require(!isInitialized) { "Хранилище уже создано" }
        validateMaster(masterPassword)
        if (root.mkdirs()) syncDirectory(app.noBackupFilesDir)
        val key = randomBytes(32)
        val directory = "data-${UUID.randomUUID()}"
        val folder = File(root, directory)
        check(folder.mkdirs()) { "Не удалось создать хранилище" }
        try {
            val c = makeConfig(key, directory, masterPassword, deviceCipher)
            writeAtomic(metadata, c.toString().toByteArray(Charsets.UTF_8))
            config = c
            dataKey = key
        } catch (e: Exception) {
            key.fill(0)
            if (e !is PublishedWriteException) folder.deleteRecursively()
            throw e
        }
    }

    @Synchronized fun unlockWithLegacyPin(pin: CharArray) {
        validatePin(pin)
        enforcePinDelay()
        val c = readConfig()
        val candidate = try {
            val legacyKey = loadKeyStore().getKey("${app.packageName}.vault.pin.v1", null) as? SecretKey
                ?: throw VaultException("Ключ устройства отсутствует")
            val inner = decryptSmall(unbase64(c.getString("pinDevice")), legacyKey, "pin-device")
            val kek = derive(pin, unbase64(c.getString("pinSalt")), ITERATIONS)
            try { decryptSmall(inner, SecretKeySpec(kek, "AES"), "pin-key") }
            finally { kek.fill(0); inner.fill(0) }
        } catch (e: Exception) {
            recordPinFailure()
            throw VaultException("Неверный PIN или недоступен ключ устройства. Используйте мастер-пароль.", e)
        }
        check(candidate.size == 32) { "Повреждён ключ хранилища" }
        lock()
        config = c
        dataKey = candidate
        clearPinFailures()
    }

    @Synchronized fun unlockWithMaster(masterPassword: CharArray) {
        val c = readConfig()
        val key = masterKey(c, masterPassword)
        lock()
        config = c
        dataKey = key
    }

    @Synchronized fun prepareDeviceUnlock(): Cipher {
        val c = readConfig()
        val wrapped = unbase64(c.getString("deviceWrap"))
        require(wrapped.size == 60) { "Повреждён ключ хранилища" }
        val key = loadKeyStore().getKey(deviceAlias, null) as? SecretKey
            ?: throw VaultException("Ключ устройства недоступен. Восстановите вход мастер-паролем.")
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped.copyOfRange(0, 12)))
        }
    }

    @Synchronized fun unlockWithDevice(cipher: Cipher) {
        val c = readConfig()
        val wrapped = unbase64(c.getString("deviceWrap"))
        require(wrapped.size == 60 && wrapped.copyOfRange(0, 12).contentEquals(cipher.iv))
        cipher.updateAAD(deviceScope(c))
        val key = cipher.doFinal(wrapped, 12, wrapped.size - 12)
        lock()
        config = c
        dataKey = key
    }

    @Synchronized fun prepareDeviceBinding(): Cipher {
        val store = loadKeyStore()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val existing = store.getKey(deviceAlias, null) as? SecretKey
        if (existing != null) {
            try {
                cipher.init(Cipher.ENCRYPT_MODE, existing)
                return cipher
            } catch (_: KeyPermanentlyInvalidatedException) {
                store.deleteEntry(deviceAlias)
            }
        }
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(deviceAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .build())
        }.generateKey()
        return cipher.apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    @Synchronized fun bindDevice(cipher: Cipher) {
        val key = dataKey ?: throw VaultException("Хранилище заблокировано")
        val updated = readConfig()
        addDeviceBinding(updated, key, cipher)
        updated.remove("pinSalt")
        updated.remove("pinDevice")
        writeAtomic(metadata, updated.toString().toByteArray(Charsets.UTF_8))
        config = updated
        clearPinFailures()
    }

    @Synchronized fun lock() {
        dataKey?.fill(0)
        dataKey = null
        config = null
        session++
    }

    @Synchronized fun entries(): List<JournalEntry> = readEntries().entries

    @Synchronized fun readEntries(checkActive: () -> Unit = {}): VaultReadResult {
        val folder = dataDirectory()
        var corrupt = 0
        val files = folder.listFiles() ?: throw VaultException("Не удалось прочитать хранилище")
        val result = files.filter { it.name.endsWith(".entry") || it.name.endsWith(".entry.bak") }
            .map { it.name.removeSuffix(".bak").removeSuffix(".entry") }.distinct()
            .mapNotNull { id ->
                checkActive()
                try {
                    validId(id)
                    readEntryFile(AtomicFile(File(folder, "$id.entry")), id)
                } catch (_: Exception) { corrupt++; null }
            }.sortedByDescending { it.timestamp }
        return VaultReadResult(result, corrupt)
    }

    @Synchronized internal fun readEntry(id: String): JournalEntry? {
        validId(id)
        val target = AtomicFile(File(dataDirectory(), "$id.entry"))
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return null
        return readEntryFile(target, id)
    }

    private fun readEntryFile(target: AtomicFile, id: String): JournalEntry {
        val encoded = readAtomic(target, MAX_ENCRYPTED_ENTRY_BYTES)
        return decodeEntry(encoded, id, currentKey())
    }

    @Synchronized fun saveEntry(entry: JournalEntry) {
        val folder = dataDirectory()
        writeEntryData(entry, entryJson(entry), AtomicFile(File(folder, "${entry.id}.entry")), "entry:${entry.id}", folder)
    }

    @Synchronized internal fun saveQueuedTranscript(id: String, audio: Attachment, transcript: String): JournalEntry? {
        val entry = readEntry(id) ?: return null
        if (entry.transcript.isNotBlank() || audio !in entry.attachments) return null
        return entry.copy(transcript = transcript).also(::saveEntry)
    }

    @Synchronized internal fun saveDraft(draft: JournalDraft) {
        val folder = dataDirectory()
        val json = entryJson(draft.entry).put("fromFeed", draft.fromFeed)
            .put("pendingTranscriptionId", draft.pendingTranscriptionId)
        writeEntryData(draft.entry, json, AtomicFile(File(folder, DRAFT_FILE)), DRAFT_SCOPE, folder)
    }

    @Synchronized internal fun readDraft(): JournalDraft? {
        val target = AtomicFile(File(dataDirectory(), DRAFT_FILE))
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return null
        val encoded = readAtomic(target, MAX_ENCRYPTED_ENTRY_BYTES)
        val plain = decryptSmall(encoded, currentKey(), DRAFT_SCOPE)
        try {
            val json = JSONObject(String(plain, Charsets.UTF_8))
            return JournalDraft(
                parseEntry(json), json.getBoolean("fromFeed"),
                json.optString("pendingTranscriptionId").takeIf { it.isNotEmpty() }
            )
        } finally { plain.fill(0) }
    }

    @Synchronized internal fun clearDraft() {
        AtomicFile(File(dataDirectory(), DRAFT_FILE)).delete()
    }

    private fun writeEntryData(entry: JournalEntry, json: JSONObject, target: AtomicFile, scope: String, folder: File) {
        validId(entry.id)
        require(entry.attachments.size <= MAX_ATTACHMENTS) { "Слишком много вложений" }
        entry.attachments.forEach {
            validateAttachment(it)
            require(File(folder, "${it.id}.blob").exists()) { "Вложение отсутствует" }
        }
        val plain = json.toString().toByteArray(Charsets.UTF_8)
        try {
            require(plain.size <= MAX_ENTRY_BYTES) { "Запись слишком большая" }
            writeAtomic(target, encryptSmall(plain, currentKey(), scope))
        } finally { plain.fill(0) }
    }

    /** A stable recording ID makes a retry after an interrupted inbox import harmless. */
    internal fun importQueuedRecording(id: String, timestamp: Long, audio: InputStream, filename: String) {
        if (readEntry(id) != null) return
        val attachment = addAudioAttachment(audio, filename)
        saveEntry(JournalEntry(id = id, timestamp = timestamp, attachments = listOf(attachment)))
    }

    @Synchronized fun deleteEntry(id: String) {
        validId(id)
        // Keep attachment blobs: another entry may reference them; backups include only live references.
        AtomicFile(File(dataDirectory(), "$id.entry")).delete()
    }

    /** Does not close the supplied stream. Save the returned metadata in an entry afterwards. */
    @Synchronized fun addAttachment(
        input: InputStream, name: String, mimeType: String, id: String = UUID.randomUUID().toString()
    ): Attachment {
        return writeAttachment(name, mimeType, id) { copyLimited(input, it, MAX_ATTACHMENT_BYTES) }
    }

    @Synchronized private fun writeAttachment(name: String, mimeType: String, id: String, write: (OutputStream) -> Long): Attachment {
        validId(id)
        val target = AtomicFile(File(dataDirectory(), "$id.blob"))
        return target.writeChecked { output ->
            val encrypted = ChunkOutput(output, currentKey(), "attachment:$id", random)
            val size = write(encrypted)
            encrypted.finish()
            Attachment(id, name.take(255), mimeType.take(128), size)
        }
    }

    /** Encrypts the original while Android probes and seeks through it, then publishes only MP3. */
    internal fun addAudioAttachment(
        input: InputStream, name: String, id: String = UUID.randomUUID().toString(), checkActive: () -> Unit = {}
    ): Attachment {
        val folder = synchronized(this) { dataDirectory() }
        val original = writeAttachment(name, "audio/*", UUID.randomUUID().toString()) {
            copyLimited(input, it, MAX_ATTACHMENT_BYTES, checkActive)
        }
        try {
            return convertAudio(original, id, checkActive)
        } finally {
            AtomicFile(File(folder, "${original.id}.blob")).delete()
        }
    }

    private fun convertAudio(original: Attachment, id: String, checkActive: () -> Unit): Attachment {
        val filename = Mp3Encoder.filename(original.name)
        return attachmentSource(original).use { source ->
            Mp3Import(source).use conversion@{ audio ->
                if (audio.isMp3) {
                    return@conversion openAttachment(original).use { input ->
                        writeAttachment(filename, Mp3Encoder.MIME, id) {
                            copyLimited(input, it, MAX_ATTACHMENT_BYTES, checkActive)
                        }
                    }
                }
                val encoded = File.createTempFile("lifelogger-audio-", ".sealed", app.cacheDir)
                try {
                    EncryptedSpool.write(encoded) { encrypted ->
                        var size = 0L
                        audio.encode(object : OutputStream() {
                            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                require(size + length <= MAX_ATTACHMENT_BYTES) { "Аудиозапись слишком большая" }
                                encrypted.write(bytes, offset, length)
                                size += length
                            }
                        }, checkActive)
                    }
                    EncryptedSpool.open(encoded).use { input ->
                        writeAttachment(filename, Mp3Encoder.MIME, id) {
                            copyLimited(input, it, MAX_ATTACHMENT_BYTES, checkActive)
                        }
                    }
                } finally {
                    encoded.delete()
                }
            }
        }
    }

    internal data class AudioMigration(val converted: Int, val failed: Int)

    /** Publish replacement blobs before changing references. A failed conversion keeps its original. */
    internal fun migrateAudio(checkActive: () -> Unit): AudioMigration {
        val journal = readEntries(checkActive)
        val draft = readDraft()
        val replacements = mutableMapOf<Attachment, Attachment?>()
        fun migrate(entry: JournalEntry): JournalEntry = entry.copy(attachments = entry.attachments.map { original ->
            checkActive()
            if (!original.mimeType.startsWith("audio/") ||
                (original.mimeType == Mp3Encoder.MIME && original.name.endsWith(".mp3", ignoreCase = true))) {
                original
            } else {
                if (!replacements.containsKey(original)) {
                    replacements[original] = try {
                        openAttachment(original).use { copyLimited(it, null, MAX_ATTACHMENT_BYTES, checkActive) }
                        convertAudio(original, UUID.randomUUID().toString(), checkActive)
                    } catch (_: Exception) {
                        null
                    }
                }
                checkActive()
                replacements[original] ?: original
            }
        })
        val referenced = mutableSetOf<String>()
        journal.entries.forEach { entry ->
            val updated = migrate(entry)
            if (updated != entry) saveEntry(updated)
            updated.attachments.mapTo(referenced) { it.id }
        }
        if (draft != null) {
            val updated = migrate(draft.entry)
            if (updated != draft.entry) {
                val pendingIndex = draft.entry.attachments.indexOfFirst { it.id == draft.pendingTranscriptionId }
                saveDraft(draft.copy(entry = updated,
                    pendingTranscriptionId = updated.attachments.getOrNull(pendingIndex)?.id))
            }
            updated.attachments.mapTo(referenced) { it.id }
        }
        if (journal.corruptEntryCount == 0) {
            replacements.filterValues { it != null }.keys.filter { it.id !in referenced }.forEach { original ->
                AtomicFile(File(dataDirectory(), "${original.id}.blob")).delete()
            }
        }
        return AudioMigration(replacements.count { it.value != null }, replacements.count { it.value == null })
    }

    /** Provides authenticated in-memory reads, including seeks for Android's media decoder. */
    @Synchronized internal fun attachmentSource(attachment: Attachment): android.media.MediaDataSource {
        validateAttachment(attachment)
        val file = RandomAccessFile(File(dataDirectory(), "${attachment.id}.blob"), "r")
        val owner = session
        val scope = "attachment:${attachment.id}"
        try {
            val prefix = ByteArray(12).also(file::readFully)
            val attachmentSize = attachment.size
            val frames = ((attachmentSize + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
            val footer = 12 + attachmentSize + frames * 20L
            require(file.length() == footer + 20) { "Размер вложения не совпадает" }
            file.seek(footer)
            require(file.readInt() == 0) { "Вложение обрезано" }
            val tag = ByteArray(16).also(file::readFully)
            chunkCipher(Cipher.DECRYPT_MODE, streamKey(currentKey(), prefix, scope), prefix, frames, scope, true)
                .doFinal(tag)
            return object : android.media.MediaDataSource() {
                private var cachedIndex = -1
                private var buffer = ByteArray(0)
                private var closed = false

                override fun getSize() = attachmentSize

                private fun block(index: Int): ByteArray {
                    if (index != cachedIndex) {
                        buffer.fill(0)
                        cachedIndex = -1
                        val start = index * CHUNK_SIZE.toLong()
                        val count = min(CHUNK_SIZE.toLong(), attachmentSize - start).toInt()
                        file.seek(12 + index * (CHUNK_SIZE + 20L))
                        require(file.readInt() == count) { "Повреждён зашифрованный блок" }
                        val encoded = ByteArray(count + 16).also(file::readFully)
                        buffer = chunkCipher(Cipher.DECRYPT_MODE, streamKey(currentKey(), prefix, scope),
                            prefix, index, scope, false).doFinal(encoded)
                        cachedIndex = index
                    }
                    return buffer
                }

                override fun readAt(position: Long, bytes: ByteArray, offset: Int, size: Int): Int =
                    synchronized(this@Vault) {
                        check(!closed && owner == session) { "Хранилище заблокировано" }
                        require(position >= 0 && offset >= 0 && size >= 0 && offset <= bytes.size - size)
                        if (size == 0) return@synchronized 0
                        if (position >= attachmentSize) return@synchronized -1
                        val total = min(size.toLong(), attachmentSize - position).toInt()
                        var copied = 0
                        while (copied < total) {
                            val current = position + copied
                            val data = block((current / CHUNK_SIZE).toInt())
                            val start = (current % CHUNK_SIZE).toInt()
                            val count = min(total - copied, data.size - start)
                            data.copyInto(bytes, offset + copied, start, start + count)
                            copied += count
                        }
                        copied
                    }

                override fun close() = synchronized(this@Vault) {
                    if (!closed) {
                        closed = true
                        buffer.fill(0)
                        file.close()
                    }
                }
            }
        } catch (error: Throwable) {
            file.close()
            throw error
        }
    }

    internal fun openAttachment(attachment: Attachment): InputStream {
        val source = attachmentSource(attachment)
        return object : InputStream() {
            private var position = 0L
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                source.readAt(position, bytes, offset, length).also { if (it > 0) position += it }
            override fun close() = source.close()
        }
    }

    @Synchronized internal fun checkMasterPassword(password: CharArray) {
        masterKey(readConfig(), password).fill(0)
    }

    @Synchronized internal fun backupZone(): ZoneId {
        val c = readConfig()
        val saved = c.optString("backupZone")
        if (saved.isNotEmpty()) return ZoneId.of(saved)
        val zone = ZoneId.systemDefault()
        c.put("backupZone", zone.id)
        writeAtomic(metadata, c.toString().toByteArray(Charsets.UTF_8))
        config = c
        return zone
    }

    @Synchronized internal fun backupSnapshot(zone: ZoneId, checkActive: () -> Unit): VaultBackupSnapshot {
        val folder = dataDirectory()
        val files = checkNotNull(folder.listFiles())
        val records = files.mapNotNull { file ->
            val name = file.name.removeSuffix(".bak")
            if (name.endsWith(".entry")) name.removeSuffix(".entry") else null
        }.distinct().sorted().map { id ->
            checkActive()
            validId(id)
            val bytes = readAtomic(AtomicFile(File(folder, "$id.entry")), MAX_ENCRYPTED_ENTRY_BYTES)
            val entry = decodeEntry(bytes, id, currentKey())
            BackupRecord(entry.id, entry.timestamp, entry.attachments, backupDigest(bytes))
        }
        check(records.size <= MAX_ENTRIES)
        val c = checkNotNull(config)
        val wrap = JSONObject().put("iterations", c.getInt("iterations"))
            .put("masterSalt", c.getString("masterSalt")).put("masterWrap", c.getString("masterWrap"))
        val restored = c.optJSONObject("restoredFingerprints")
        return VaultBackupSnapshot(folder, wrap, checkNotNull(dataKey).copyOf(), zone, records,
            c.getString("directory"),
            restored?.keys()?.asSequence()?.associateWith { restored.getString(it) }.orEmpty())
    }

    /** Reads the portable .lifelog format after its magic header. */
    private fun restoreLegacyBackup(
        raw: DataInputStream, masterPassword: CharArray, deviceCipher: Cipher, checkActive: () -> Unit
    ) {
        val iterations = raw.readInt()
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Неподдерживаемые параметры шифрования" }
        val salt = ByteArray(16).also { raw.readFully(it) }
        val kek = derive(masterPassword, salt, iterations)
        val backupKey = try {
            decryptSmall(readSized(raw, 128), SecretKeySpec(kek, "AES"), "master-key").also { require(it.size == 32) }
        } catch (e: Exception) { throw VaultException("Неверный мастер-пароль или повреждена копия", e) }
        finally { kek.fill(0) }
        val localKey = randomBytes(32)
        val directory = "data-${UUID.randomUUID()}"
        try {
            stageRecovery(directory) { staging ->
                val localCipherKey = SecretKeySpec(localKey, "AES")
                val records = DataInputStream(ChunkInput(raw, SecretKeySpec(backupKey, "AES"), "portable-backup-v1"))
                val entryCount = records.readInt().also { require(it in 0..MAX_ENTRIES) }
                val referencedAttachments = HashMap<String, Attachment>()
                val ids = HashSet<String>()
                repeat(entryCount) {
                    checkActive()
                    val bytes = readSized(records, MAX_ENTRY_BYTES)
                    try {
                        val entry = parseEntry(JSONObject(String(bytes, Charsets.UTF_8)))
                        require(ids.add(entry.id)) { "Повторяющийся идентификатор записи" }
                        entry.attachments.forEach { attachment ->
                            val previous = referencedAttachments.put(attachment.id, attachment)
                            require(previous == null || previous == attachment) { "Несовпадающие описания вложения" }
                        }
                        require(referencedAttachments.size <= MAX_BACKUP_ATTACHMENTS)
                        writeAtomic(AtomicFile(File(staging, "${entry.id}.entry")), encryptSmall(bytes, localCipherKey, "entry:${entry.id}"))
                    } finally { bytes.fill(0) }
                }
                val attachmentCount = records.readInt().also { require(it in 0..MAX_BACKUP_ATTACHMENTS) }
                val attachments = HashMap<String, Attachment>()
                var totalBytes = 0L
                repeat(attachmentCount) {
                    checkActive()
                    val attachment = parseAttachment(JSONObject(String(readSized(records, MAX_METADATA_BYTES), Charsets.UTF_8)))
                    require(attachments.put(attachment.id, attachment) == null) { "Повторяющееся вложение" }
                    val size = records.readLong()
                    require(size == attachment.size && size in 0..MAX_ATTACHMENT_BYTES)
                    totalBytes += size
                    require(totalBytes <= MAX_BACKUP_BYTES) { "Резервная копия превышает 1 ТБ" }
                    require(staging.usableSpace > size + size / 1000 + 16 * 1024 * 1024) { "Недостаточно места для восстановления вложения" }
                    val target = AtomicFile(File(staging, "${attachment.id}.blob"))
                    target.writeChecked { file ->
                        val encrypted = ChunkOutput(file, localCipherKey, "attachment:${attachment.id}", random)
                        copyExactly(records, encrypted, size, checkActive)
                        encrypted.finish()
                    }
                }
                // Reading EOF verifies the final authenticated chunk, so truncation is never accepted.
                require(records.read() == -1) { "Лишние данные в резервной копии" }
                referencedAttachments.values.forEach { require(attachments[it.id] == it) { "В резервной копии отсутствует вложение" } }
                checkActive()
                val c = makeConfig(localKey, directory, masterPassword, deviceCipher)
                publishRecovery(c, localKey)
            }
        } finally {
            backupKey.fill(0)
            localKey.fill(0)
        }
    }

    /** Verify the selected backup before publishing the local vault. */
    @Synchronized internal fun restoreBackups(
        archives: List<File>, masterPassword: CharArray, deviceCipher: Cipher, checkActive: () -> Unit = {}
    ) {
        require(!isInitialized && archives.isNotEmpty())
        validateMaster(masterPassword)
        checkActive()
        val candidate = archives.singleOrNull()
        if (candidate != null) {
            DataInputStream(candidate.inputStream().buffered()).use { input ->
                val magic = ByteArray(BACKUP_MAGIC.size).also(input::readFully)
                if (magic.contentEquals(BACKUP_MAGIC)) {
                    restoreLegacyBackup(input, masterPassword, deviceCipher, checkActive)
                    return
                }
            }
        }
        val directory = "data-${UUID.randomUUID()}"
        stageRecovery(directory) { staging ->
            restoreMonthlyBackups(archives, masterPassword, deviceCipher, checkActive, staging)
        }
    }

    private fun restoreMonthlyBackups(
        archives: List<File>, masterPassword: CharArray, deviceCipher: Cipher, checkActive: () -> Unit, staging: File
    ) {
        var restoredKey: ByteArray? = null
        var restoredZone: ZoneId? = null
        try {
            val months = HashSet<YearMonth>()
            val fingerprints = JSONObject()
            val references = HashMap<String, String>()
            for (file in archives) {
                val archive = MonthlyBackupArchive.open(file, masterPassword)
                require(restoredZone == null || restoredZone == archive.zone) { "Архивы используют разные часовые пояса" }
                restoredZone = archive.zone
                val key = masterKey(archive.wrapper, masterPassword)
                try {
                    val previousKey = restoredKey
                    require(previousKey == null || java.security.MessageDigest.isEqual(previousKey, key)) {
                        "Выберите архивы одного дневника"
                    }
                    require(months.add(archive.month)) { "Выберите один архив на каждый месяц" }
                    fingerprints.put(archive.month.toString(), backupFingerprint(
                        archive.hashes.toSortedMap().filterKeys { it.endsWith(".entry") }.values))
                    val cipherKey = SecretKeySpec(key, "AES")
                    val attachments = HashMap<String, Attachment>()
                    for ((name, hash) in archive.hashes.filterKeys { it.endsWith(".entry") }) {
                        checkActive()
                        val id = name.removeSuffix(".entry")
                        val encoded = archive.readEntry(name, hash, MAX_ENCRYPTED_ENTRY_BYTES)
                        val entry = decodeEntry(encoded, id, cipherKey)
                        require(backupMonth(entry.timestamp, archive.zone) == archive.month)
                        val target = File(staging, name)
                        require(!target.exists()) { "Повторяющаяся запись" }
                        writeAtomic(AtomicFile(target), encoded)
                        for (item in entry.attachments) {
                            require(attachments.put(item.id, item).let { it == null || it == item })
                        }
                    }
                    require(archive.hashes.keys.filter { it.endsWith(".blob") }.toSet() ==
                        attachments.keys.map { "$it.blob" }.toSet())
                    for ((id, item) in attachments) {
                        checkActive()
                        val name = "$id.blob"
                        val digest = archive.hashes.getValue(name)
                        require(references.put(id, digest).let { it == null || it == digest })
                        val target = File(staging, name)
                        val candidate = if (target.exists()) File(staging, "$id.duplicate") else target
                        archive.extract(name, digest, candidate, maxEncryptedBlob(item.size), checkActive)
                        candidate.inputStream().use { raw ->
                            require(copyLimited(ChunkInput(raw, cipherKey, "attachment:$id"), discardBackupBytes,
                                item.size, checkActive) == item.size)
                        }
                        if (candidate != target) {
                            require(candidate.delete())
                        }
                    }
                    if (previousKey == null) restoredKey = key.copyOf()
                } finally {
                    key.fill(0)
                }
            }
            checkActive()
            val key = checkNotNull(restoredKey)
            val c = makeConfig(key, staging.name, masterPassword, deviceCipher)
                .put("backupZone", checkNotNull(restoredZone).id).put("restoredFingerprints", fingerprints)
            publishRecovery(c, key)
        } finally {
            restoredKey?.fill(0)
        }
    }

    private fun stageRecovery(directory: String, restore: (File) -> Unit) {
        if (root.mkdirs()) syncDirectory(app.noBackupFilesDir)
        val staging = File(root, directory).apply { check(mkdirs()) }
        try {
            restore(staging)
        } finally {
            // The vault metadata is created last and may already reference staging after a write error.
            if (!isInitialized) staging.deleteRecursively()
        }
    }

    private fun publishRecovery(c: JSONObject, key: ByteArray) {
        writeAtomic(metadata, c.toString().toByteArray(Charsets.UTF_8))
        lock()
        config = c
        dataKey = key.copyOf()
        clearPinFailures()
    }

    private fun makeConfig(key: ByteArray, directory: String, master: CharArray, deviceCipher: Cipher): JSONObject {
        val salt = randomBytes(16)
        val kek = derive(master, salt, ITERATIONS)
        val c = try {
            JSONObject().put("version", 1).put("directory", directory).put("iterations", ITERATIONS)
                .put("masterSalt", base64(salt)).put("masterWrap", base64(encryptSmall(key, SecretKeySpec(kek, "AES"), "master-key")))
        } finally { kek.fill(0) }
        addDeviceBinding(c, key, deviceCipher)
        return c
    }

    private fun addDeviceBinding(c: JSONObject, key: ByteArray, cipher: Cipher) {
        require(cipher.iv.size == 12)
        cipher.updateAAD(deviceScope(c))
        c.put("deviceWrap", base64(cipher.iv + cipher.doFinal(key)))
    }

    private fun deviceScope(c: JSONObject) = "system-device-key:${c.getString("directory")}".toByteArray(Charsets.UTF_8)

    private fun masterKey(c: JSONObject, master: CharArray): ByteArray {
        val iterations = c.getInt("iterations")
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS)
        val kek = derive(master, unbase64(c.getString("masterSalt")), iterations)
        return try {
            decryptSmall(unbase64(c.getString("masterWrap")), SecretKeySpec(kek, "AES"), "master-key")
                .also { require(it.size == 32) }
        } catch (e: Exception) { throw VaultException("Неверный мастер-пароль или повреждено хранилище", e) }
        finally { kek.fill(0) }
    }

    private fun readConfig(): JSONObject {
        check(isInitialized) { "Сначала создайте хранилище" }
        return JSONObject(String(readAtomic(metadata, MAX_METADATA_BYTES), Charsets.UTF_8)).also {
            require(it.getInt("version") == 1) { "Неподдерживаемая версия хранилища" }
            require(it.getString("directory").matches(Regex("data-[a-f0-9-]{36}")))
        }
    }

    private fun currentKey(): SecretKey = SecretKeySpec(dataKey ?: throw VaultException("Хранилище заблокировано"), "AES")
    private fun dataDirectory(): File {
        currentKey()
        return File(root, (config ?: throw VaultException("Хранилище заблокировано")).getString("directory"))
            .also { check(it.isDirectory) { "Файлы хранилища отсутствуют" } }
    }

    private val deviceAlias get() = "${app.packageName}.vault.system.v1"
    private fun loadKeyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun enforcePinDelay() {
        val file = AtomicFile(File(root, "pin-delay.json"))
        if (!file.baseFile.exists() && !File(root, "pin-delay.json.bak").exists()) return
        val state = JSONObject(String(readAtomic(file, MAX_METADATA_BYTES), Charsets.UTF_8))
        val remaining = state.optLong("until") - System.currentTimeMillis()
        if (remaining > 0) throw PinRetryException((remaining + 999) / 1000)
    }

    private fun recordPinFailure() {
        val file = AtomicFile(File(root, "pin-delay.json"))
        val old = try { JSONObject(String(readAtomic(file, MAX_METADATA_BYTES), Charsets.UTF_8)).optInt("attempts") }
        catch (_: Exception) { 0 }
        val attempts = (old + 1).coerceAtMost(30)
        val delay = if (attempts < 5) 0L else min(300_000L, 30_000L * (1L shl min(attempts - 5, 4)))
        writeAtomic(file, JSONObject().put("attempts", attempts).put("until", System.currentTimeMillis() + delay).toString().toByteArray())
    }

    private fun clearPinFailures() = AtomicFile(File(root, "pin-delay.json")).delete()
    private fun randomBytes(count: Int) = ByteArray(count).also { random.nextBytes(it) }

    companion object {
        private const val ITERATIONS = 600_000
        private const val MIN_ITERATIONS = 100_000
        private const val MAX_ITERATIONS = 2_000_000
        private const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
        internal const val MAX_ENCRYPTED_ENTRY_BYTES = MAX_ENTRY_BYTES + 128
        private const val DRAFT_FILE = "editor.draft"
        private const val DRAFT_SCOPE = "editor-draft:v1"
        private const val MAX_METADATA_BYTES = 32 * 1024
        internal const val MAX_ATTACHMENT_BYTES = 512L * 1024 * 1024
        private const val MAX_ENTRIES = 100_000
        private const val MAX_ATTACHMENTS = 100
        private const val CHUNK_SIZE = 64 * 1024
        private const val MAX_BACKUP_ATTACHMENTS = 100_000
        private const val MAX_BACKUP_BYTES = 1024L * 1024 * 1024 * 1024
        private val BACKUP_MAGIC = "LFLBACK1".toByteArray(Charsets.US_ASCII)

        private fun validatePin(pin: CharArray) = require(pin.size in 4..12 && pin.all { it in '0'..'9' }) { "PIN должен содержать от 4 до 12 цифр" }
        private fun validateMaster(master: CharArray) = require(master.size in 12..1024) { "Мастер-пароль должен содержать от 12 до 1024 символов" }
        private fun validId(id: String) = require(id.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))) { "Некорректный идентификатор" }
        private fun validateAttachment(a: Attachment) {
            validId(a.id)
            require(a.size in 0..MAX_ATTACHMENT_BYTES && a.name.length <= 255 && a.mimeType.length <= 128)
        }
        private fun base64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
        private fun unbase64(text: String) = Base64.decode(text, Base64.NO_WRAP)
        private fun derive(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
            require(salt.size == 16)
            val spec = PBEKeySpec(password, salt, iterations, 256)
            return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        }
        private fun encryptSmall(plain: ByteArray, key: SecretKey, scope: String): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
            require(cipher.iv.size == 12)
            return cipher.iv + cipher.doFinal(plain)
        }
        private fun decryptSmall(encoded: ByteArray, key: SecretKey, scope: String): ByteArray {
            require(encoded.size >= 28) { "Повреждён зашифрованный файл" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encoded.copyOfRange(0, 12)))
            cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
            return cipher.doFinal(encoded, 12, encoded.size - 12)
        }
        private fun writeAtomic(target: AtomicFile, bytes: ByteArray) {
            target.writeChecked { it.write(bytes) }
        }
        private fun readAtomic(file: AtomicFile, maxBytes: Int): ByteArray = file.openRead().use {
            val output = ByteArrayOutputStream()
            copyLimited(it, output, maxBytes.toLong())
            output.toByteArray()
        }
        private fun attachmentJson(a: Attachment) = JSONObject().put("id", a.id).put("name", a.name).put("mimeType", a.mimeType).put("size", a.size)
        private fun parseAttachment(j: JSONObject) = Attachment(j.getString("id"), j.getString("name"), j.getString("mimeType"), j.getLong("size")).also { validateAttachment(it) }
        private fun entryJson(entry: JournalEntry): JSONObject = JSONObject().put("id", entry.id).put("timestamp", entry.timestamp)
            .put("text", entry.text).put("transcript", entry.transcript)
            .put("attachments", JSONArray().also { list -> entry.attachments.forEach { list.put(attachmentJson(it)) } })
        private fun parseEntry(j: JSONObject): JournalEntry {
            val array = j.getJSONArray("attachments")
            require(array.length() <= MAX_ATTACHMENTS)
            return JournalEntry(j.getString("id"), j.getLong("timestamp"), j.getString("text"), j.optString("transcript"),
                List(array.length()) { parseAttachment(array.getJSONObject(it)) }).also { validId(it.id) }
        }
        private fun readSized(input: DataInputStream, limit: Int): ByteArray {
            val size = input.readInt()
            require(size in 0..limit)
            return ByteArray(size).also { input.readFully(it) }
        }
        private fun copyLimited(
            input: InputStream, output: OutputStream?, limit: Long, checkActive: () -> Unit = {}
        ): Long {
            val buffer = ByteArray(CHUNK_SIZE)
            var count = 0L
            try {
                while (true) {
                    checkActive()
                    val n = input.read(buffer)
                    if (n == -1) return count
                    if (n == 0) continue
                    count += n
                    require(count <= limit) { "Файл превышает допустимый размер" }
                    output?.write(buffer, 0, n)
                }
            } finally { buffer.fill(0) }
        }
        private fun copyExactly(
            input: InputStream, output: OutputStream, size: Long, checkActive: () -> Unit
        ) {
            val buffer = ByteArray(CHUNK_SIZE)
            var remaining = size
            try {
                while (remaining > 0) {
                    checkActive()
                    val n = input.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                    if (n == -1) throw EOFException("Обрезанная резервная копия")
                    if (n == 0) continue
                    output.write(buffer, 0, n)
                    remaining -= n
                }
            } finally { buffer.fill(0) }
        }
        private fun decodeEntry(encoded: ByteArray, id: String, key: SecretKey): JournalEntry {
            val plain = decryptSmall(encoded, key, "entry:$id")
            try {
                return parseEntry(JSONObject(String(plain, Charsets.UTF_8))).also { require(it.id == id) }
            } finally { plain.fill(0) }
        }

        internal fun maxEncryptedBlob(size: Long): Long =
            12 + size + 20 * ((size + CHUNK_SIZE - 1) / CHUNK_SIZE + 1)

        // Give every stream its own key, so frequent large backups do not consume the data
        // key's AES-GCM nonce budget. The data key is uniformly random; HMAC is a keyed PRF.
        private fun streamKey(key: SecretKey, seed: ByteArray, scope: String): SecretKey {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
            mac.update("lifelogger-stream-v1:".toByteArray(Charsets.UTF_8))
            mac.update(scope.toByteArray(Charsets.UTF_8))
            val derived = mac.doFinal(seed)
            return try { SecretKeySpec(derived, "AES") } finally { derived.fill(0) }
        }

        /** Each frame authenticates position, scope and whether it is the mandatory final frame. */
        private fun chunkCipher(mode: Int, key: SecretKey, prefix: ByteArray, index: Int, scope: String, final: Boolean): Cipher {
            require(index >= 0) { "Файл слишком большой" }
            val nonce = prefix.copyOf()
            val tail = java.nio.ByteBuffer.wrap(nonce, 8, 4)
            tail.putInt(tail.getInt(8) xor index)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, key, GCMParameterSpec(128, nonce))
                updateAAD(("$scope:$index:${if (final) 1 else 0}").toByteArray(Charsets.UTF_8))
            }
        }
        internal class ChunkOutput(out: OutputStream, private val key: SecretKey, private val scope: String, random: SecureRandom) : OutputStream() {
            private val target = DataOutputStream(out)
            private val prefix = ByteArray(12).also { random.nextBytes(it); target.write(it) }
            private val encryptionKey = streamKey(key, prefix, scope)
            private val buffer = ByteArray(CHUNK_SIZE)
            private var used = 0
            private var index = 0
            private var finished = false
            override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                check(!finished)
                var position = off
                var remaining = len
                while (remaining > 0) {
                    val n = min(CHUNK_SIZE - used, remaining)
                    bytes.copyInto(buffer, used, position, position + n)
                    used += n; position += n; remaining -= n
                    if (used == CHUNK_SIZE) frame(false)
                }
            }
            private fun frame(final: Boolean) {
                target.writeInt(if (final) 0 else used)
                target.write(chunkCipher(Cipher.ENCRYPT_MODE, encryptionKey, prefix, index++, scope, final).doFinal(buffer, 0, if (final) 0 else used))
                buffer.fill(0); used = 0
            }
            fun finish() { check(!finished); if (used > 0) frame(false); frame(true); finished = true; target.flush() }
        }
        internal class ChunkInput(input: InputStream, private val key: SecretKey, private val scope: String) : InputStream() {
            private val source = DataInputStream(input)
            private val prefix = ByteArray(12).also { source.readFully(it) }
            private val encryptionKey = streamKey(key, prefix, scope)
            private var buffer = ByteArray(0)
            private var position = 0
            private var index = 0
            private var ended = false
            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255 }
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (ended) return -1
                if (position == buffer.size) {
                    buffer.fill(0)
                    val size = source.readInt()
                    require(size in 0..CHUNK_SIZE) { "Повреждён зашифрованный блок" }
                    val ciphertext = ByteArray(size + 16).also { source.readFully(it) }
                    buffer = chunkCipher(Cipher.DECRYPT_MODE, encryptionKey, prefix, index++, scope, size == 0).doFinal(ciphertext)
                    position = 0
                    if (size == 0) {
                        require(source.read() == -1) { "Лишние данные после зашифрованного файла" }
                        ended = true
                        return -1
                    }
                }
                val count = min(len, buffer.size - position)
                buffer.copyInto(bytes, off, position, position + count)
                position += count
                return count
            }
        }
    }
}
