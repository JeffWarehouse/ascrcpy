package ernest.ascrcpy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import ernest.ascrcpy.MainActivity
import ernest.ascrcpy.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MirroringService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private lateinit var sessionController: MirroringSessionController

  inner class LocalBinder : Binder() {
    internal fun controller(): MirroringSessionController = sessionController
  }

  private val binder = LocalBinder()

  override fun onCreate() {
    super.onCreate()
    sessionController = MirroringSessionController.get(application)
    ensureNotificationChannel()
    serviceScope.launch {
      sessionController.mirroringActive.collect { active ->
        if (!active && !sessionController.shouldKeepForeground()) {
          stopForegroundAndSelf()
        }
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_DISCONNECT -> {
        ensureForeground()
        serviceScope.launch {
          sessionController.closeSession()
          stopForegroundAndSelf()
        }
      }
      else -> {
        ensureForeground()
        if (!sessionController.shouldKeepForeground()) {
          stopForegroundAndSelf()
        }
      }
    }
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent?): IBinder = binder

  override fun onDestroy() {
    serviceScope.cancel()
    super.onDestroy()
  }

  private fun ensureForeground() {
    ServiceCompat.startForeground(
      this,
      NOTIFICATION_ID,
      buildNotification(),
      ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
    )
  }

  private fun stopForegroundAndSelf() {
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun ensureNotificationChannel() {
    val manager = getSystemService(NotificationManager::class.java) ?: return
    if (manager.getNotificationChannel(CHANNEL_ID) != null) return
    val channel = NotificationChannel(
      CHANNEL_ID,
      getString(R.string.notification_channel_mirroring_name),
      NotificationManager.IMPORTANCE_LOW,
    ).apply {
      description = getString(R.string.notification_channel_mirroring_description)
      setShowBadge(false)
    }
    manager.createNotificationChannel(channel)
  }

  private fun buildNotification(): Notification {
    val openIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val openPendingIntent = PendingIntent.getActivity(
      this,
      REQUEST_OPEN_APP,
      openIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val disconnectIntent = Intent(this, MirroringService::class.java).apply {
      action = ACTION_DISCONNECT
    }
    val disconnectPendingIntent = PendingIntent.getService(
      this,
      REQUEST_DISCONNECT,
      disconnectIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_monochrome)
      .setContentTitle(getString(R.string.notification_mirroring_title))
      .setContentText(getString(R.string.notification_mirroring_text))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openPendingIntent)
      .addAction(0, getString(R.string.notification_action_disconnect), disconnectPendingIntent)
      .build()
  }

  internal companion object {
    const val CHANNEL_ID = "mirroring_session"
    const val NOTIFICATION_ID = 1001
    const val ACTION_START = "ernest.ascrcpy.service.action.START"
    const val ACTION_DISCONNECT = "ernest.ascrcpy.service.action.DISCONNECT"
    private const val REQUEST_OPEN_APP = 101
    private const val REQUEST_DISCONNECT = 102

    fun start(context: Context) {
      val intent = Intent(context, MirroringService::class.java).apply {
        action = ACTION_START
      }
      ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, MirroringService::class.java))
    }
  }
}
