package com.lifelogger.app

import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.lifelogger.sync.WatchAudioProtocol
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WatchAudioListener : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != WatchAudioProtocol.PATH && channel.path != WatchAudioProtocol.MP3_PATH) return
        val channels = Wearable.getChannelClient(this)
        val timeout = deadlines.schedule({ channels.close(channel) }, 9, TimeUnit.MINUTES)
        try {
            val nodes = Tasks.await(Wearable.getNodeClient(this).connectedNodes, 15, TimeUnit.SECONDS)
            if (nodes.none { it.id == channel.nodeId && it.isNearby }) return
            val output = Tasks.await(channels.getOutputStream(channel), 15, TimeUnit.SECONDS)
            output.use { response ->
                val stream = Tasks.await(channels.getInputStream(channel), 15, TimeUnit.SECONDS)
                DataInputStream(BufferedInputStream(stream)).use { input ->
                    response.write(WatchAudioProtocol.READY)
                    response.flush()
                    val header = WatchAudioProtocol.readHeader(input)
                    AudioInbox.stage(
                        this, header.id, header.recordedAt, header.size,
                        WatchAudioProtocol.payload(input, header.size)
                    )
                    response.write(WatchAudioProtocol.COMMITTED)
                    response.flush()
                    // Give the watch time to read the receipt and close its side of the channel.
                    val receiptTimeout = deadlines.schedule({ channels.close(channel) }, 15, TimeUnit.SECONDS)
                    try {
                        runCatching { input.read() }
                    } finally {
                        receiptTimeout.cancel(false)
                    }
                }
            }
        } catch (error: Exception) {
            Log.d(TAG, "Watch transfer ended: ${error.javaClass.simpleName}")
        } finally {
            timeout.cancel(false)
            channels.close(channel)
        }
    }

    private companion object {
        const val TAG = "WatchAudioListener"
        val deadlines = Executors.newSingleThreadScheduledExecutor()
    }
}
