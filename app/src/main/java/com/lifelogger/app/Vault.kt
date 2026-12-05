package com.lifelogger.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.KeyStore
import java.security.SecureRandom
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
 * Only encrypted bytes are written to noBackupFilesDir. attachmentToCache is the intentional
 * plaintext exception: the caller must remove playback cache on lock/background and cold start.
 * Android Auto Backup must also be disabled in the application manifest.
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

    val isInitialized: Boolean
        get() = File(root, "vault.json").exists() || File(root, "vault.json.bak").exists()
    @Synchronized fun needsPinMigration(): Boolean =
        isInitialized && runCatching { readConfig().has("pinDevice") }.getOrDefault(false)

    @Synchronized fun setup(masterPassword: CharArray, deviceCipher: Cipher) {
        require(!isInitialized) { "Хранилище уже создано" }
        validateMaster(masterPassword)
        root.mkdirs()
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
            folder.deleteRecursively()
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
        File(app.cacheDir, "vault-playback").deleteRecursively()
    }

    @Synchronized fun entries(): List<JournalEntry> = readEntries().entries

    @Synchronized fun readEntries(): VaultReadResult {
        val folder = dataDirectory()
        var corrupt = 0
        val files = folder.listFiles() ?: throw VaultException("Не удалось прочитать хранилище")
        val result = files.filter { it.name.endsWith(".entry") || it.name.endsWith(".entry.bak") }
            .map { it.name.removeSuffix(".bak").removeSuffix(".entry") }.distinct()
            .mapNotNull { id ->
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
        val encoded = readAtomic(target, MAX_ENTRY_BYTES + 128)
        val plain = decryptSmall(encoded, currentKey(), "entry:$id")
        try {
            return parseEntry(JSONObject(String(plain, Charsets.UTF_8))).also { require(it.id == id) }
        } finally { plain.fill(0) }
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
        val encoded = readAtomic(target, MAX_ENTRY_BYTES + 128)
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
    @Synchronized internal fun importQueuedRecording(id: String, timestamp: Long, audio: InputStream, filename: String, mimeType: String) {
        validId(id)
        val target = AtomicFile(File(dataDirectory(), "$id.entry"))
        if (target.baseFile.exists() || File(target.baseFile.path + ".bak").exists()) {
            val plain = decryptSmall(readAtomic(target, MAX_ENTRY_BYTES + 128), currentKey(), "entry:$id")
            try { require(parseEntry(JSONObject(String(plain, Charsets.UTF_8))).id == id) }
            finally { plain.fill(0) }
            return
        }
        val attachment = addAttachment(audio, filename, mimeType)
        saveEntry(JournalEntry(id = id, timestamp = timestamp, attachments = listOf(attachment)))
    }

    @Synchronized fun deleteEntry(id: String) {
        validId(id)
        // Keep attachment blobs: another entry may reference them; backups include only live references.
        AtomicFile(File(dataDirectory(), "$id.entry")).delete()
    }

    /** Does not close the supplied stream. Save the returned metadata in an entry afterwards. */
    @Synchronized fun addAttachment(input: InputStream, name: String, mimeType: String): Attachment {
        val id = UUID.randomUUID().toString()
        val target = AtomicFile(File(dataDirectory(), "$id.blob"))
        val output = target.startWrite()
        try {
            val encrypted = ChunkOutput(output, currentKey(), "attachment:$id", random)
            val size = copyLimited(input, encrypted, MAX_ATTACHMENT_BYTES)
            encrypted.finish()
            target.finishWrite(output)
            return Attachment(id, name.take(255), mimeType.take(128), size)
        } catch (e: Exception) {
            target.failWrite(output)
            throw e
        }
    }

    /** Decrypts and authenticates a complete attachment before returning a private cache file. */
    @Synchronized fun attachmentToCache(attachment: Attachment): File {
        validateAttachment(attachment)
        val folder = File(app.cacheDir, "vault-playback").apply { mkdirs() }
        val extension = when {
            attachment.mimeType.startsWith("image/") -> ".jpg"
            attachment.mimeType.startsWith("video/") -> ".mp4"
            attachment.mimeType.startsWith("audio/") -> ".m4a"
            else -> ".bin"
        }
        val result = File.createTempFile("play-", extension, folder)
        try {
            FileOutputStream(result).use { output ->
                FileInputStream(File(dataDirectory(), "${attachment.id}.blob")).use { raw ->
                    val decrypted = ChunkInput(raw, currentKey(), "attachment:${attachment.id}")
                    val size = copyLimited(decrypted, output, MAX_ATTACHMENT_BYTES)
                    require(size == attachment.size) { "Размер вложения не совпадает" }
                }
            }
            return result
        } catch (e: Exception) { result.delete(); throw e }
    }

    /** Verifies the supplied master password, then writes a portable encrypted snapshot. */
    @Synchronized fun exportBackup(output: OutputStream, masterPassword: CharArray) {
        val c = config ?: throw VaultException("Хранилище заблокировано")
        val verified = masterKey(c, masterPassword)
        try { require(java.security.MessageDigest.isEqual(verified, dataKey)) { "Неверный мастер-пароль" } }
        finally { verified.fill(0) }
        exportBackup(output)
    }

    /**
     * Portable password-encrypted stream using the existing master-password wrapper.
     * An unlocked session can snapshot without retaining or asking for the master password.
     * The caller owns [output] and must publish it only after successful return.
     */
    @Synchronized fun exportBackup(output: OutputStream) {
        val c = config ?: throw VaultException("Хранилище заблокировано")
        val snapshot = readEntries()
        require(snapshot.corruptEntryCount == 0) { "Есть повреждённые записи; копия не создана, чтобы не потерять их незаметно" }
        val header = DataOutputStream(output)
        header.write(BACKUP_MAGIC)
        header.writeInt(c.getInt("iterations"))
        header.write(unbase64(c.getString("masterSalt")))
        writeSized(header, unbase64(c.getString("masterWrap")), 128)
        val encrypted = ChunkOutput(output, currentKey(), "portable-backup-v1", random)
        val records = DataOutputStream(encrypted)
        val entries = snapshot.entries
        require(entries.size <= MAX_ENTRIES) { "Слишком много записей" }
        records.writeInt(entries.size)
        entries.forEach { writeSized(records, entryJson(it).toString().toByteArray(Charsets.UTF_8), MAX_ENTRY_BYTES) }
        val attachments = entries.flatMap { it.attachments }.distinctBy { it.id }
        require(attachments.size <= MAX_BACKUP_ATTACHMENTS)
        require(attachments.sumOf { it.size } <= MAX_BACKUP_BYTES) { "Резервная копия превышает 1 ТБ" }
        records.writeInt(attachments.size)
        attachments.forEach { attachment ->
            writeSized(records, attachmentJson(attachment).toString().toByteArray(Charsets.UTF_8), MAX_METADATA_BYTES)
            records.writeLong(attachment.size)
            FileInputStream(File(dataDirectory(), "${attachment.id}.blob")).use { raw ->
                val count = copyLimited(ChunkInput(raw, currentKey(), "attachment:${attachment.id}"), records, MAX_ATTACHMENT_BYTES)
                require(count == attachment.size) { "Вложение повреждено" }
            }
        }
        encrypted.finish()
        output.flush()
    }

    /**
     * Imports only into an uninitialized vault. Everything is verified in an encrypted staging
     * directory first; metadata is published last. Wrong passwords/truncation never replace data.
     */
    @Synchronized fun restoreBackup(input: InputStream, masterPassword: CharArray, deviceCipher: Cipher) {
        require(!isInitialized) { "Восстановление возможно только в пустое хранилище. Текущие записи сохранены." }
        validateMaster(masterPassword)
        val raw = DataInputStream(input)
        val magic = ByteArray(BACKUP_MAGIC.size).also { raw.readFully(it) }
        require(magic.contentEquals(BACKUP_MAGIC)) { "Это не резервная копия Lifelogger" }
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
        root.mkdirs()
        val staging = File(root, directory).apply { check(mkdirs()) }
        var committed = false
        try {
            val c = makeConfig(localKey, directory, masterPassword, deviceCipher)
            val records = DataInputStream(ChunkInput(input, SecretKeySpec(backupKey, "AES"), "portable-backup-v1"))
            val entryCount = records.readInt().also { require(it in 0..MAX_ENTRIES) }
            val referencedAttachments = HashMap<String, Attachment>()
            val ids = HashSet<String>()
            repeat(entryCount) {
                val bytes = readSized(records, MAX_ENTRY_BYTES)
                try {
                    val entry = parseEntry(JSONObject(String(bytes, Charsets.UTF_8)))
                    require(ids.add(entry.id)) { "Повторяющийся идентификатор записи" }
                    entry.attachments.forEach { attachment ->
                        val previous = referencedAttachments.put(attachment.id, attachment)
                        require(previous == null || previous == attachment) { "Несовпадающие описания вложения" }
                    }
                    require(referencedAttachments.size <= MAX_BACKUP_ATTACHMENTS)
                    writeAtomic(AtomicFile(File(staging, "${entry.id}.entry")), encryptSmall(bytes, SecretKeySpec(localKey, "AES"), "entry:${entry.id}"))
                } finally { bytes.fill(0) }
            }
            val attachmentCount = records.readInt().also { require(it in 0..MAX_BACKUP_ATTACHMENTS) }
            val attachments = HashMap<String, Attachment>()
            var totalBytes = 0L
            repeat(attachmentCount) {
                val attachment = parseAttachment(JSONObject(String(readSized(records, MAX_METADATA_BYTES), Charsets.UTF_8)))
                require(attachments.put(attachment.id, attachment) == null) { "Повторяющееся вложение" }
                val size = records.readLong()
                require(size == attachment.size && size in 0..MAX_ATTACHMENT_BYTES)
                totalBytes += size
                require(totalBytes <= MAX_BACKUP_BYTES) { "Резервная копия превышает 1 ТБ" }
                require(staging.usableSpace > size + size / 1000 + 16 * 1024 * 1024) { "Недостаточно места для восстановления вложения" }
                val target = AtomicFile(File(staging, "${attachment.id}.blob"))
                val file = target.startWrite()
                try {
                    val encrypted = ChunkOutput(file, SecretKeySpec(localKey, "AES"), "attachment:${attachment.id}", random)
                    copyExactly(records, encrypted, size)
                    encrypted.finish()
                    target.finishWrite(file)
                } catch (e: Exception) { target.failWrite(file); throw e }
            }
            // Reading EOF verifies the final authenticated chunk, so truncation is never accepted.
            require(records.read() == -1) { "Лишние данные в резервной копии" }
            referencedAttachments.values.forEach { require(attachments[it.id] == it) { "В резервной копии отсутствует вложение" } }
            writeAtomic(metadata, c.toString().toByteArray(Charsets.UTF_8))
            committed = true
            lock()
            config = c
            dataKey = localKey.copyOf()
            clearPinFailures()
        } catch (e: Exception) {
            throw VaultException("Не удалось восстановить копию: неверный пароль, повреждённый или неподдерживаемый файл. Текущие данные не изменены.", e)
        } finally {
            backupKey.fill(0)
            localKey.fill(0)
            if (!committed) staging.deleteRecursively()
        }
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
        private const val DRAFT_FILE = "editor.draft"
        private const val DRAFT_SCOPE = "editor-draft:v1"
        private const val MAX_METADATA_BYTES = 32 * 1024
        private const val MAX_ATTACHMENT_BYTES = 512L * 1024 * 1024
        private const val MAX_BACKUP_BYTES = 1024L * 1024 * 1024 * 1024
        private const val MAX_ENTRIES = 100_000
        private const val MAX_ATTACHMENTS = 100
        private const val MAX_BACKUP_ATTACHMENTS = 100_000
        private const val CHUNK_SIZE = 64 * 1024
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
            val output = target.startWrite()
            try { output.write(bytes); target.finishWrite(output) }
            catch (e: Exception) { target.failWrite(output); throw e }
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
        private fun writeSized(out: DataOutputStream, bytes: ByteArray, limit: Int) {
            require(bytes.size <= limit)
            out.writeInt(bytes.size)
            out.write(bytes)
        }
        private fun readSized(input: DataInputStream, limit: Int): ByteArray {
            val size = input.readInt()
            require(size in 0..limit)
            return ByteArray(size).also { input.readFully(it) }
        }
        private fun copyLimited(input: InputStream, output: OutputStream, limit: Long): Long {
            val buffer = ByteArray(CHUNK_SIZE)
            var count = 0L
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) return count
                    if (n == 0) continue
                    count += n
                    require(count <= limit) { "Файл превышает допустимый размер" }
                    output.write(buffer, 0, n)
                }
            } finally { buffer.fill(0) }
        }
        private fun copyExactly(input: InputStream, output: OutputStream, size: Long) {
            val buffer = ByteArray(CHUNK_SIZE)
            var remaining = size
            try {
                while (remaining > 0) {
                    val n = input.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                    if (n == -1) throw EOFException("Обрезанная резервная копия")
                    if (n == 0) continue
                    output.write(buffer, 0, n)
                    remaining -= n
                }
            } finally { buffer.fill(0) }
        }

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
