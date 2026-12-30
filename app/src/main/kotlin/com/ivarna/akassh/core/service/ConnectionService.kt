package com.ivarna.akassh.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.ivarna.akassh.R

/** Supplies live connection counts, wakelock actions, and launcher intent so [ConnectionService] stays acyclic. */
interface ConnectionServiceHost {
    fun liveSessionCount(): Int
    fun liveTunnelCount(): Int
    fun liveTransferCount(): Int
    fun isWakeLockHeld(): Boolean
    fun toggleWakeLock(context: Context)
    fun releaseWakeLock()
    fun createLaunchIntent(context: Context): Intent?
}

/**
 * Keeps terminal sessions, tunnels and file transfers alive behind a notification while the app is in the background.
 * What a start command does is up to [ConnectionServiceCommands].
 */
class ConnectionService : Service() {

    private var stoppedAtSeq: Long? = null

    private inner class PlatformActions(private val startId: Int) : ConnectionServiceCommands.Actions {
        override fun liveSessionCount(): Int = host?.liveSessionCount() ?: 0
        override fun liveTunnelCount(): Int = host?.liveTunnelCount() ?: 0
        override fun liveTransferCount(): Int = host?.liveTransferCount() ?: 0
        override fun exitAll() = AppExit.exitAll(this@ConnectionService)
        override fun toggleWakeLock() {
            host?.toggleWakeLock(this@ConnectionService)
        }
        override fun releaseWakeLock() {
            host?.releaseWakeLock()
        }

        override fun stop() {
            if (state.consumePendingForegroundStart()) {
                startAsForeground(createNotification(0, 0, 0))
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            // Does nothing if another command is on its way. Stopping regardless would crash the app
            // if that one came through startForegroundService().
            val stopped = state.stop { stopSelfResult(startId) }
            if (stopped != null) stoppedAtSeq = stopped
        }

        override fun showForeground(sessions: Int, tunnels: Int, transfers: Int) {
            val stillNeeded = state.prepareForeground(
                isStillNeeded = { liveSessionCount() + liveTunnelCount() + liveTransferCount() > 0 },
                releaseWakeLock = ::releaseWakeLock,
            )
            if (stillNeeded) {
                startAsForeground(createNotification(sessions, tunnels, transfers))
            } else {
                stop()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ConnectionServiceCommands.onStartCommand(
            action = intent?.action,
            sessionsExtra = intent?.getIntExtra(EXTRA_SESSION_COUNT, 0) ?: 0,
            tunnelsExtra = intent?.getIntExtra(EXTRA_TUNNEL_COUNT, 0) ?: 0,
            transfersExtra = intent?.getIntExtra(EXTRA_TRANSFER_COUNT, 0) ?: 0,
            actions = PlatformActions(startId),
        )
        // The connections live in this process and die with it.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        state.onDestroy(stoppedAtSeq) { host?.releaseWakeLock() }
        super.onDestroy()
    }

    private fun startAsForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: RuntimeException) {
            // Refused in the background. The next update from the foreground tries again.
            Log.e(TAG, "startForeground failed", e)
        }
    }

    private fun createNotification(sessions: Int, tunnels: Int, transfers: Int): Notification {
        val isHeld = host?.isWakeLockHeld() == true
        val summary = ConnectionServiceCommands.summary(sessions, tunnels, transfers)
        val open = buildLaunchIntent(this, host, sessions, transfers)
        val contentIntent = open?.let { PendingIntent.getActivity(this, 0, it, PENDING_INTENT_FLAGS) }
        return configureNotification(
            builder = NotificationCompat.Builder(this, CHANNEL_ID),
            title = getString(R.string.terminal_notification_title),
            text = if (isHeld) getString(R.string.terminal_notification_wakelock_held, summary) else summary,
            contentIntent = contentIntent,
            exitLabel = getString(R.string.terminal_notification_exit),
            exitIntent = commandIntent(ACTION_EXIT),
            wakeLockLabel = getString(if (isHeld) R.string.terminal_wakelock_release else R.string.terminal_wakelock_hold),
            wakeLockIntent = commandIntent(ACTION_TOGGLE_WAKELOCK),
        ).build()
    }

    private fun commandIntent(action: String): PendingIntent =
        PendingIntent.getService(this, 0, intent(this).setAction(action), PENDING_INTENT_FLAGS)

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.terminal_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.terminal_notification_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_EXIT = "com.ivarna.akassh.action.EXIT"
        const val ACTION_TOGGLE_WAKELOCK = "com.ivarna.akassh.action.TOGGLE_WAKELOCK"
        const val EXTRA_SESSION_COUNT = "com.ivarna.akassh.extra.SESSION_COUNT"
        const val EXTRA_TUNNEL_COUNT = "com.ivarna.akassh.extra.TUNNEL_COUNT"
        const val EXTRA_TRANSFER_COUNT = "com.ivarna.akassh.extra.TRANSFER_COUNT"

        private const val TAG = "ConnectionService"
        private const val CHANNEL_ID = "connections"
        private const val NOTIFICATION_ID = 1001
        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        private val state = ConnectionServiceState()

        @Volatile
        private var host: ConnectionServiceHost? = null

        fun registerHost(host: ConnectionServiceHost) {
            this.host = host
        }

        internal fun resetHostForTest() {
            host = null
            state.resetForTest()
        }

        internal fun buildLaunchIntent(
            context: Context,
            host: ConnectionServiceHost?,
            sessions: Int,
            transfers: Int,
        ): Intent? {
            val open = (host?.createLaunchIntent(context)
                ?: context.packageManager?.getLaunchIntentForPackage(context.packageName))
                ?: return null
            open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            // Going anywhere else would close the file browser, and end the transfer with it.
            if (transfers == 0) {
                val page = if (sessions > 0) LaunchTargets.PAGE_TERMINAL else LaunchTargets.PAGE_TUNNELS
                open.putExtra(LaunchTargets.EXTRA_TARGET_PAGE, page)
            }
            return open
        }

        /** Starts, updates or stops the service for that many open connections. */
        fun sync(ctx: Context, sessions: Int, tunnels: Int, transfers: Int = 0) {
            val update = intent(ctx).apply {
                putExtra(EXTRA_SESSION_COUNT, sessions)
                putExtra(EXTRA_TUNNEL_COUNT, tunnels)
                putExtra(EXTRA_TRANSFER_COUNT, transfers)
            }
            val isNeeded = sessions + tunnels + transfers > 0
            try {
                state.sync(
                    isNeeded = isNeeded,
                    releaseWakeLock = { host?.releaseWakeLock() },
                    startService = { ctx.startService(update) },
                    startForegroundService = { ctx.startForegroundService(update) },
                    stopService = { ctx.stopService(update) },
                )
            } catch (e: RuntimeException) {
                // Refused in the background. The connections go on without protection until the next call.
                Log.w(TAG, "Couldn't update the service", e)
            }
        }

        /** Holds or releases the wakelock and updates the notification. Call from the foreground. */
        fun toggleWakeLock(ctx: Context) {
            try {
                ctx.startService(intent(ctx).setAction(ACTION_TOGGLE_WAKELOCK))
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't toggle the wakelock", e)
            }
        }

        internal fun configureNotification(
            builder: NotificationCompat.Builder,
            title: CharSequence,
            text: CharSequence,
            contentIntent: PendingIntent?,
            exitLabel: CharSequence,
            exitIntent: PendingIntent?,
            wakeLockLabel: CharSequence,
            wakeLockIntent: PendingIntent?,
        ): NotificationCompat.Builder = builder
            .setSmallIcon(R.drawable.ic_stat_flux)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .addAction(authRequiredAction(exitLabel, exitIntent))
            .addAction(authRequiredAction(wakeLockLabel, wakeLockIntent))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        private fun authRequiredAction(
            title: CharSequence,
            intent: PendingIntent?,
        ): NotificationCompat.Action = NotificationCompat.Action.Builder(0, title, intent)
            .setAuthenticationRequired(true)
            .build()

        private fun intent(ctx: Context) = Intent(ctx, ConnectionService::class.java)
    }
}

/** What [ConnectionService] does with a start command, with the side effects behind [Actions]. */
internal object ConnectionServiceCommands {

    interface Actions {
        /** What is open right now, whatever the last update said. */
        fun liveSessionCount(): Int
        fun liveTunnelCount(): Int
        fun liveTransferCount(): Int
        fun exitAll()
        fun toggleWakeLock()
        fun releaseWakeLock()

        /** Leaves the foreground and stops the service. */
        fun stop()

        /** Enters the foreground, or updates the notification. */
        fun showForeground(sessions: Int, tunnels: Int, transfers: Int)
    }

    fun onStartCommand(
        action: String?,
        sessionsExtra: Int,
        tunnelsExtra: Int,
        transfersExtra: Int = 0,
        actions: Actions,
    ) {
        when (action) {
            ConnectionService.ACTION_EXIT -> {
                actions.exitAll()
                actions.releaseWakeLock()
                actions.stop()
            }
            ConnectionService.ACTION_TOGGLE_WAKELOCK -> {
                // The live counts: if the start was refused in the background, connections are open
                // without the service, and the toggle is what starts it.
                if (actions.liveSessionCount() + actions.liveTunnelCount() + actions.liveTransferCount() > 0) {
                    actions.toggleWakeLock()
                }
                // Re-read after toggling: the last connection may have closed concurrently.
                showLive(actions)
            }
            else -> showLive(actions)
        }
    }

    private fun showLive(actions: Actions) = show(
        actions.liveSessionCount(),
        actions.liveTunnelCount(),
        actions.liveTransferCount(),
        actions,
    )

    private fun show(sessions: Int, tunnels: Int, transfers: Int, actions: Actions) {
        if (sessions + tunnels + transfers > 0) {
            actions.showForeground(sessions, tunnels, transfers)
        } else {
            // The wakelock never outlives the connections.
            actions.releaseWakeLock()
            actions.stop()
        }
    }

    /** "2 sessions · 1 tunnel · 1 transfer", without what there is none of. */
    fun summary(sessions: Int, tunnels: Int, transfers: Int = 0): String = listOfNotNull(
        count(sessions, "session"),
        count(tunnels, "tunnel"),
        count(transfers, "transfer"),
    ).joinToString(" · ")

    private fun count(count: Int, noun: String): String? = when {
        count <= 0 -> null
        count == 1 -> "1 $noun"
        else -> "$count ${noun}s"
    }
}

/**
 * Synchronizes [ConnectionService.sync] (worker/UI threads) with service lifecycle callbacks
 * (main thread) so `isStarted` and foreground-start tracking cannot race across stop/start/destroy.
 */
internal class ConnectionServiceState {
    private val lock = Any()
    private var isStarted = false
    private var startSeq = 0L
    private var pendingForegroundStart = false

    fun sync(
        isNeeded: Boolean,
        releaseWakeLock: () -> Unit,
        startService: () -> Unit,
        startForegroundService: () -> Unit,
        stopService: () -> Unit,
    ) {
        synchronized(lock) {
            // Not only once the service gets to it.
            if (!isNeeded) releaseWakeLock()
            try {
                when {
                    // Also allowed in the background, which startForegroundService() isn't.
                    isStarted -> {
                        startSeq++
                        startService()
                    }
                    isNeeded -> {
                        isStarted = true
                        startSeq++
                        pendingForegroundStart = true
                        startForegroundService()
                    }
                }
            } catch (e: RuntimeException) {
                isStarted = false
                pendingForegroundStart = false
                if (!isNeeded) runCatching { stopService() }
                throw e
            }
        }
    }

    /**
     * Marks the service as started under [lock] only if connections are still open.
     * If connections dropped to 0 concurrently while `isStarted` was false, releases the wake
     * lock and returns `false` so the caller stops instead of leaking the service and wake lock.
     */
    fun prepareForeground(
        isStillNeeded: () -> Boolean,
        releaseWakeLock: () -> Unit,
    ): Boolean = synchronized(lock) {
        if (!isStillNeeded()) {
            releaseWakeLock()
            false
        } else {
            isStarted = true
            pendingForegroundStart = false
            true
        }
    }

    fun consumePendingForegroundStart(): Boolean = synchronized(lock) {
        val pending = pendingForegroundStart
        pendingForegroundStart = false
        pending
    }

    /**
     * Runs [stopSelf] under [lock]. Returns the current dispatch sequence if the service actually
     * stopped, or `null` if newer commands are already pending.
     */
    fun stop(stopSelf: () -> Boolean): Long? = synchronized(lock) {
        if (stopSelf()) {
            isStarted = false
            startSeq
        } else {
            null
        }
    }

    /**
     * Called from `Service.onDestroy()`. Clears `isStarted` unless a newer start command was
     * dispatched after this service instance stopped itself.
     */
    fun onDestroy(stoppedAtSeq: Long?, releaseWakeLock: () -> Unit) {
        synchronized(lock) {
            val newerStartDispatched = stoppedAtSeq != null && startSeq != stoppedAtSeq
            if (!newerStartDispatched) {
                isStarted = false
                pendingForegroundStart = false
                releaseWakeLock()
            }
        }
    }

    internal fun resetForTest() = synchronized(lock) {
        isStarted = false
        startSeq = 0L
        pendingForegroundStart = false
    }

    internal val isStartedForTest: Boolean
        get() = synchronized(lock) { isStarted }
}
