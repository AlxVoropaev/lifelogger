package com.lifelogger.app

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.widget.RemoteViews
import android.widget.Toast

open class RecordingWidget : AppWidgetProvider() {
    protected open val compact = false

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        update(context, manager, ids, compact)
    }

    companion object {
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, RecordingWidget::class.java))
            update(context, manager, ids, compact = false)
            val compactIds = manager.getAppWidgetIds(ComponentName(context, CompactRecordingWidget::class.java))
            update(context, manager, compactIds, compact = true)
        }

        private fun update(context: Context, manager: AppWidgetManager, ids: IntArray, compact: Boolean) {
            if (ids.isEmpty()) return
            val recording = QuickRecordingService.phase == QuickRecordingService.Phase.RECORDING
            val saving = QuickRecordingService.phase == QuickRecordingService.Phase.SAVING
            val action = if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                PendingIntent.getForegroundService(
                    context, 0, QuickRecordingService.toggleIntent(context), PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getActivity(
                    context, 0, Intent(context, WidgetMicrophonePermission::class.java), PendingIntent.FLAG_IMMUTABLE
                )
            }
            val title = context.getString(when {
                saving -> R.string.widget_recording_saving
                recording -> R.string.widget_recording_stop
                else -> R.string.widget_recording_start
            })
            val icon = if (recording) R.drawable.ic_journal_stop else R.drawable.ic_journal_mic
            val background = if (recording) R.drawable.widget_recording_active else R.drawable.widget_recording_background
            val layout = if (compact) R.layout.recording_widget_compact else R.layout.recording_widget
            val views = RemoteViews(context.packageName, layout).apply {
                if (compact) {
                    setContentDescription(R.id.widget_recording_button, title)
                    setImageViewResource(R.id.widget_recording_icon,
                        if (recording) R.drawable.widget_phone_recording else R.drawable.widget_phone_idle)
                } else {
                    setTextViewText(R.id.widget_recording_button, title)
                    setTextViewCompoundDrawablesRelative(R.id.widget_recording_button, icon, 0, 0, 0)
                    setInt(R.id.widget_recording_button, "setBackgroundResource", background)
                }
                setOnClickPendingIntent(R.id.widget_recording_button, action)
            }
            manager.updateAppWidget(ids, views)
        }
    }
}

class CompactRecordingWidget : RecordingWidget() {
    override val compact = true
}

/** Opened only when Android needs the user to grant microphone access. */
class WidgetMicrophonePermission : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        }
    }

    @Deprecated("Platform permission callback")
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != MICROPHONE) return
        RecordingWidget.refresh(this)
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            Toast.makeText(this, R.string.widget_recording_permission, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun startRecording() {
        val reply = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) = finish()
        }
        runCatching { startForegroundService(QuickRecordingService.startIntent(this, reply)) }
            .onFailure {
                Toast.makeText(this, R.string.widget_recording_start_failed, Toast.LENGTH_SHORT).show()
                finish()
            }
    }

    private companion object {
        const val MICROPHONE = 1
    }
}
