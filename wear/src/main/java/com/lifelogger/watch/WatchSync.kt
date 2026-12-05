package com.lifelogger.watch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.lifelogger.sync.WatchAudioProtocol
import com.lifelogger.storage.EncryptedRecorder
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object WatchSync {
    private const val JOB_ID = 17291
    internal const val TAG = "WatchAudioSync"
    val main = Handler(Looper.getMainLooper())
    var running = false // Accessed on the main thread.

    private val deliveredNames = linkedSetOf<String>()

    @Synchronized
    fun markDelivered(name: String) {
        deliveredNames.add(name)
        if (deliveredNames.size > 32) deliveredNames.remove(deliveredNames.first())
    }

    @Synchronized
    fun wasDelivered(name: String): Boolean = name in deliveredNames

    fun schedule(context: Context) {
        val app = context.applicationContext
        main.post {
            if (running || !hasQueuedAudio(app)) return@post
            val job = JobInfo.Builder(JOB_ID, ComponentName(app, WatchSyncJobService::class.java))
                .setPersisted(true)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            val scheduler = app.getSystemService(JobScheduler::class.java)
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                Log.w(TAG, "Could not schedule audio delivery")
            }
        }
    }

    fun pending(context: Context): List<File> =
        WatchRecording.directory(context).listFiles { file -> file.isFile && file.extension in recordingExtensions }
            ?.sortedBy { it.lastModified() }.orEmpty()

    fun hasQueuedAudio(context: Context): Boolean =
        WatchRecording.directory(context).listFiles()?.any { it.isFile && it.extension in queueExtensions } == true

    private val recordingExtensions = setOf("m4a", "pcm", "mp3")
    private val queueExtensions = recordingExtensions + "ready"
}

class WatchConnectionListener : WearableListenerService() {
    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name in setOf(WatchAudioProtocol.PHONE_CAPABILITY, WatchAudioProtocol.MP3_PHONE_CAPABILITY) &&
            capabilityInfo.nodes.any { it.isNearby }) {
            WatchSync.schedule(this)
        }
    }
}

class WatchSyncJobService : JobService() {
    private var active: Transfer? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val transfer = Transfer(applicationContext)
        active = transfer
        WatchSync.running = true
        transfer.task = worker.submit {
            try {
                transfer.sendPending()
            } catch (error: Exception) {
                Log.d(WatchSync.TAG, "Delivery will retry: ${error.javaClass.simpleName}")
            } finally {
                WatchSync.main.post {
                    if (active !== transfer) return@post
                    active = null
                    WatchSync.running = false
                    jobFinished(params, WatchSync.hasQueuedAudio(this))
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopTransfer()
        return true
    }

    override fun onDestroy() {
        stopTransfer()
        super.onDestroy()
    }

    private fun stopTransfer() {
        val transfer = active ?: return
        active = null
        WatchSync.running = false
        transfer.cancel()
    }

    private class Transfer(private val context: Context) {
        private val client = Wearable.getChannelClient(context)
        private val openChannel = AtomicReference<ChannelClient.Channel>()
        var task: Future<*>? = null

        fun cancel() {
            task?.cancel(true)
            openChannel.get()?.let { client.close(it) }
        }

        fun sendPending() {
            WatchRecording.recover(context)
            val files = WatchSync.pending(context)
            if (files.isEmpty()) return
            fun reachablePhone(name: String): String? {
                val capability = Tasks.await(
                    Wearable.getCapabilityClient(context).getCapability(name, CapabilityClient.FILTER_REACHABLE),
                    15, TimeUnit.SECONDS
                )
                return capability.nodes.filter { it.isNearby }.minByOrNull { it.id }?.id
            }
            val mp3Phone = reachablePhone(WatchAudioProtocol.MP3_PHONE_CAPABILITY)
            val legacyPhone = mp3Phone ?: reachablePhone(WatchAudioProtocol.PHONE_CAPABILITY)
            for (file in files) {
                if (Thread.currentThread().isInterrupted) break
                val mp3 = file.extension == "mp3"
                val phone = (if (mp3) mp3Phone else legacyPhone) ?: continue
                try {
                    send(phone, file, if (mp3) WatchAudioProtocol.MP3_PATH else WatchAudioProtocol.PATH)
                    WatchSync.markDelivered(file.name)
                    if (!file.delete()) Log.w(WatchSync.TAG, "Could not remove delivered audio")
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    Log.d(WatchSync.TAG, "Recording remains queued: ${error.javaClass.simpleName}")
                }
            }
        }

        private fun send(nodeId: String, file: File, path: String) {
            val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes, 15, TimeUnit.SECONDS)
            if (nodes.none { it.id == nodeId && it.isNearby }) throw IOException("Phone is no longer nearby")
            val (id, recordedAt) = file.nameWithoutExtension.split('_', limit = 2)
            val capture = EncryptedRecorder.isCapture(file)
            val header = WatchAudioProtocol.Header(
                UUID.fromString(id), recordedAt.toLong(), if (capture) EncryptedRecorder.size(file) else WatchRecording.clearSize(file)
            )
            val channel = Tasks.await(client.openChannel(nodeId, path), 15, TimeUnit.SECONDS)
            openChannel.set(channel)
            val timeout = deadlines.schedule({ client.close(channel) }, 9, TimeUnit.MINUTES)
            var committed = false
            try {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val input = Tasks.await(client.getInputStream(channel), 15, TimeUnit.SECONDS)
                input.use { response ->
                    val output = Tasks.await(client.getOutputStream(channel), 15, TimeUnit.SECONDS)
                    DataOutputStream(BufferedOutputStream(output)).use { stream ->
                        if (response.read() != WatchAudioProtocol.READY) throw IOException("Phone is not ready")
                        val recording = if (capture) EncryptedRecorder.open(file) else WatchRecording.open(context, file)
                        recording.use { audio ->
                            WatchAudioProtocol.write(stream, header, audio)
                        }
                        if (response.read() != WatchAudioProtocol.COMMITTED) {
                            throw IOException("Phone did not confirm delivery")
                        }
                        committed = true
                    }
                }
            } catch (error: Exception) {
                // Closing either stream can race with the phone closing the channel after its receipt.
                if (!committed) throw error
            } finally {
                timeout.cancel(false)
                openChannel.set(null)
                client.close(channel)
            }
        }
    }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
        val deadlines = Executors.newSingleThreadScheduledExecutor()
    }
}
