package org.hotwordtest

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Started by the visible record action, never recreated to resume microphone capture. */
class RecordingService : Service() {
    private var source: String? = null
    private var task: RecordingTask? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var notificationPhase: RecordingSession.Phase? = null
    private var notificationSupplement = false
    private val notificationListener: (RecordingSession.State?) -> Unit = { state ->
        if (state != null && state.id == source && state.running &&
            (state.phase != notificationPhase || state.supplementRunning != notificationSupplement)) {
            notificationPhase = state.phase
            notificationSupplement = state.supplementRunning
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(state))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_SOURCE)
        if (intent?.action == ACTION_STOP && id != null) {
            RecordingSession.shared.requestStop(id)
            if (task == null && source == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || id == null || task != null) {
            if (task == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val settings = RecordingSession.shared.claim(id) ?: run {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        try {
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "需要麦克风权限"
            }
            createChannel()
            val initial = checkNotNull(RecordingSession.shared.current)
            val foreground = notification(initial)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, foreground, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, foreground)
            }
            source = id
            notificationPhase = initial.phase
            notificationSupplement = initial.supplementRunning
            RecordingSession.shared.observe(notificationListener)
            acquireWakeLock()
            val worker = RecordingTask(applicationContext, id, settings,
                publish = { change -> RecordingSession.shared.update(id, change) },
                finished = { failed, rows, continuous, learning ->
                    mainExecutor.post {
                        if (source == id) {
                            task = null
                            clearForeground()
                            stopSelf()
                        }
                        RecordingSession.shared.complete(id, failed, rows, continuous, learning)
                    }
                })
            task = worker
            RecordingSession.shared.bind(id, worker::requestStop, worker::requestSupplementStop)
            worker.start()
        } catch (e: Exception) {
            task?.abandon()
            task = null
            clearForeground()
            RecordingSession.shared.fail(id, "无法打开麦克风录音：" + (e.message ?: e.javaClass.simpleName))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        task?.abandon()
        source?.let { id ->
            RecordingSession.shared.update(id) { it.copy(phase = RecordingSession.Phase.FINISHING, preview = "",
                status = "录音任务已中断，正在保存已采集内容…") }
        }
        task = null
        clearForeground()
        super.onDestroy()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "手机录音", NotificationManager.IMPORTANCE_LOW)
        channel.description = "显示正在进行的录音和停止按钮"
        channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(state: RecordingSession.State): Notification {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val opening = PendingIntent.getActivity(this, NOTIFICATION_ID, launch, PendingIntent.FLAG_IMMUTABLE)
        val stopping = Intent(this, RecordingService::class.java).setAction(ACTION_STOP)
            .setData(Uri.fromParts("asrtestii-recording", state.id, null)).putExtra(EXTRA_SOURCE, state.id)
        val stopAction = PendingIntent.getService(this, NOTIFICATION_ID, stopping, PendingIntent.FLAG_IMMUTABLE)
        val label = when (state.phase) {
            RecordingSession.Phase.PREPARING -> "正在准备录音"
            RecordingSession.Phase.RECORDING -> "正在录音和转写"
            else -> "正在保存录音结果"
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("ASRtestII手机录音")
            .setContentText(label)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(opening)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_SERVICE)
            .apply {
                if (state.phase == RecordingSession.Phase.RECORDING || state.phase == RecordingSession.Phase.PREPARING ||
                    state.supplementRunning) {
                    addAction(Notification.Action.Builder(null,
                        if (state.supplementRunning) "停止补分人" else "停止录音", stopAction).build())
                }
            }.build()
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ASRtestII:Recording").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun clearForeground() {
        RecordingSession.shared.removeObserver(notificationListener)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (source != null) stopForeground(STOP_FOREGROUND_REMOVE)
        source = null
    }

    private val mainExecutor = android.os.Handler(android.os.Looper.getMainLooper())

    companion object {
        private const val CHANNEL = "phone-recording"
        private const val NOTIFICATION_ID = 351
        private const val ACTION_START = "org.hotwordtest.recording.START"
        private const val ACTION_STOP = "org.hotwordtest.recording.STOP"
        private const val EXTRA_SOURCE = "recording-source"

        internal fun startIntent(context: Context, source: String): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_START).putExtra(EXTRA_SOURCE, source)
    }
}
