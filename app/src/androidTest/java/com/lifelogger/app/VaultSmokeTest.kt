package com.lifelogger.app

import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/** Runs against Android Keystore and real app-private storage on an emulator or device. */
class VaultSmokeTest : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = runCatching { checkRecovery() }
        val report = Bundle().apply {
            putString("stream", result.exceptionOrNull()?.stackTraceToString()
                ?: "Vault smoke passed: master recovery, attachment recovery, tampering, truncation and record isolation.\n")
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private fun checkRecovery() {
        val label = "vault-smoke-${UUID.randomUUID()}"
        val base = File(targetContext.cacheDir, label).apply { mkdirs() }
        val alias = "${targetContext.packageName}.$label"
        val master = "test-only recovery passphrase".toCharArray()
        val testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        // The backup scenarios run without a system dialog. The real Keystore is checked separately below.
        fun binding() = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, testKey) }
        fun vault(name: String): Vault = Vault(object : ContextWrapper(targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = alias
            override fun getCacheDir(): File = File(base, "$name-cache").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = File(base, "$name-data").apply { mkdirs() }
        })
        try {
            val original = vault("original")
            val restored = vault("restored")
            if (targetContext.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
                val unauthenticated = original.prepareDeviceBinding()
                check(runCatching { unauthenticated.doFinal(ByteArray(32)) }.isFailure) {
                    "Android Keystore allowed key wrapping without authentication"
                }
            }
            original.setup(master, binding())
            val photo = byteArrayOf(1, 2, 3, 4)
            val audio = ByteArray(150_000) { (it % 257).toByte() }
            val image = original.addAttachment(photo.inputStream(), "test.jpg", "image/jpeg")
            val voice = original.addAttachment(audio.inputStream(), "test.wav", "audio/wav")
            val first = JournalEntry(text = "Первая запись", transcript = "Расшифровка", attachments = listOf(image, voice))
            val second = JournalEntry(text = "Вторая запись")
            original.saveEntry(first)
            original.saveEntry(second)
            original.lock()
            check(runCatching { original.unlockWithMaster("wrong passphrase".toCharArray()) }.isFailure)
            original.unlockWithMaster(master)
            val backup = ByteArrayOutputStream().also { original.exportBackup(it, master) }.toByteArray()
            val clearText = first.text.toByteArray().toString(Charsets.ISO_8859_1)
            check(!backup.toString(Charsets.ISO_8859_1).contains(clearText))
            check(runCatching { restored.restoreBackup(backup.inputStream(), "wrong passphrase".toCharArray(), binding()) }.isFailure)
            check(runCatching { restored.restoreBackup(backup.copyOf(backup.size - 1).inputStream(), master, binding()) }.isFailure)
            val tampered = backup.copyOf().apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
            check(runCatching { restored.restoreBackup(tampered.inputStream(), master, binding()) }.isFailure)
            check(!restored.isInitialized)
            restored.restoreBackup(backup.inputStream(), master, binding())
            restored.lock()
            restored.unlockWithMaster(master)
            check(restored.entries().toSet() == setOf(first, second))
            check(restored.attachmentToCache(image).readBytes().contentEquals(photo))
            check(restored.attachmentToCache(voice).readBytes().contentEquals(audio))
            check(runCatching { restored.restoreBackup(backup.inputStream(), master, binding()) }.isFailure)
            val damaged = File(base, "restored-data").walkTopDown().single { it.name == "${first.id}.entry" }
            damaged.writeBytes(byteArrayOf(0))
            check(restored.readEntries() == VaultReadResult(listOf(second), 1))
            check(runCatching { restored.exportBackup(ByteArrayOutputStream()) }.isFailure)
            restored.lock()
            original.lock()
        } finally {
            master.fill('\u0000')
            base.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("$alias.vault.system.v1")
        }
    }
}
