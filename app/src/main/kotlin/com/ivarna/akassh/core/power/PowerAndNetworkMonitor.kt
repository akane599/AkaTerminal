package com.ivarna.akassh.core.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.utils.MoshBackgroundMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What connections may do, given whether somebody is looking at the app. */
object PowerPolicy {

    /** A visible app behind a dark screen counts as background: nobody sees it. */
    fun isEffectivelyInBackground(isAppForeground: Boolean, isScreenOn: Boolean): Boolean =
        !(isAppForeground && isScreenOn)

    /** A held wake lock beats [backgroundMode]: the user asked for output to keep arriving. */
    fun effectiveMoshPowerState(
        isAppForeground: Boolean,
        isScreenOn: Boolean,
        backgroundMode: MoshBackgroundMode,
        isWakeLockHeld: Boolean,
    ): MoshPowerState = when {
        !isEffectivelyInBackground(isAppForeground, isScreenOn) -> MoshPowerState.FOREGROUND
        isWakeLockHeld -> MoshPowerState.BACKGROUND_ALWAYS
        else -> when (backgroundMode) {
            MoshBackgroundMode.ECO -> MoshPowerState.BACKGROUND_ECO
            MoshBackgroundMode.NAT_KEEPALIVE_60S -> MoshPowerState.BACKGROUND_NAT_60S
            MoshBackgroundMode.ALWAYS_ACTIVE -> MoshPowerState.BACKGROUND_ALWAYS
        }
    }
}

/**
 * Tells real changes of the default network from the callbacks that only describe the current one: the
 * first network is the baseline, and the first addresses of any network belong to its arrival.
 *
 * The methods return whether connections have to adapt.
 */
internal class DefaultNetworkTracker {
    private var hasBaseline = false
    private var current: Any? = null
    private var link: Any? = null

    fun onAvailable(network: Any): Boolean {
        if (network == current) return false
        current = network
        link = null
        return hasBaseline.also { hasBaseline = true }
    }

    /** @param newLink the interface and its addresses, comparable by value */
    fun onLinkChanged(network: Any, newLink: Any): Boolean {
        if (network != current || newLink == link) return false
        return (link != null).also { link = newLink }
    }

    fun onLost(network: Any): Boolean {
        if (network != current) return false
        current = null
        link = null
        return true
    }
}

/**
 * Watches app visibility, the screen and the default network, and passes on what matters to open
 * connections. Lives as long as the process. Everything happens on the main thread.
 */
@MainThread
class PowerAndNetworkMonitor internal constructor(
    private val backgroundMode: () -> MoshBackgroundMode,
    private val isWakeLockHeld: () -> Boolean,
    private val listener: Listener,
) {
    constructor(context: Context, isWakeLockHeld: () -> Boolean, listener: Listener) :
        this({ BatteryPreferences.getMoshBackgroundMode(context) }, isWakeLockHeld, listener)

    interface Listener {
        /** Apply this policy to every connection; also sent when only the preferences or the wake lock changed. */
        fun onPolicyChanged(isInBackground: Boolean, moshPowerState: MoshPowerState)

        /** The user is looking again; follows [onPolicyChanged]. */
        fun onForegroundReturn()

        /** Another default network, or other addresses on the same one. */
        fun onNetworkChanged()

        /** There is no default network any more. */
        fun onNetworkLost()
    }

    private var isAppForeground = false
    private var isScreenOn = true
    private var appliedMoshState: MoshPowerState? = null
    private val networks = DefaultNetworkTracker()
    private var screenReceiver: BroadcastReceiver? = null
    private var lifecycleObserver: DefaultLifecycleObserver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _isEffectivelyForeground = MutableStateFlow(false)

    /** Whether the app is visible on a screen that is on. */
    val isEffectivelyForeground: StateFlow<Boolean> = _isEffectivelyForeground.asStateFlow()

    /** Call once. */
    fun start(context: Context) {
        if (screenReceiver != null) return
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> setScreenOn(true)
                    Intent.ACTION_SCREEN_OFF -> setScreenOn(false)
                }
            }
        }
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        screenReceiver = receiver
        // After registering, so that no change gets lost in between. Also applies the initial policy.
        setScreenOn(app.getSystemService(PowerManager::class.java)?.isInteractive != false)

        // Reports ON_START at once if the app is visible already.
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = setAppForeground(true)
            override fun onStop(owner: LifecycleOwner) = setAppForeground(false)
        }
        lifecycleObserver = observer
        ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
        watchNetwork(app)
    }

    /** Unregisters receivers and observers; safe to call multiple times. */
    fun stop(context: Context) {
        val app = context.applicationContext
        screenReceiver?.let { receiver ->
            runCatching { app.unregisterReceiver(receiver) }
        }
        screenReceiver = null
        lifecycleObserver?.let { observer ->
            ProcessLifecycleOwner.get().lifecycle.removeObserver(observer)
        }
        lifecycleObserver = null
        networkCallback?.let { callback ->
            runCatching {
                app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
    }

    /** Call when the battery preferences or the wake lock changed, so that open connections follow at once. */
    fun reapplyPreferences() = applyPolicy(isForced = true)

    internal fun setAppForeground(isForeground: Boolean) {
        isAppForeground = isForeground
        applyPolicy(isForced = false)
    }

    internal fun setScreenOn(isOn: Boolean) {
        isScreenOn = isOn
        applyPolicy(isForced = false)
    }

    private fun applyPolicy(isForced: Boolean) {
        val isForeground = !PowerPolicy.isEffectivelyInBackground(isAppForeground, isScreenOn)
        val moshState = PowerPolicy.effectiveMoshPowerState(
            isAppForeground, isScreenOn, backgroundMode(), isWakeLockHeld(),
        )
        val isReturn = isForeground && !_isEffectivelyForeground.value
        // The Mosh state differs whenever the visibility does.
        if (!isForced && moshState == appliedMoshState) return
        appliedMoshState = moshState
        _isEffectivelyForeground.value = isForeground
        listener.onPolicyChanged(!isForeground, moshState)
        if (isReturn) listener.onForegroundReturn()
    }

    private fun watchNetwork(app: Context) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (networks.onAvailable(network)) listener.onNetworkChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (networks.onLinkChanged(network, linkOf(properties))) listener.onNetworkChanged()
            }

            override fun onLost(network: Network) {
                if (networks.onLost(network)) listener.onNetworkLost()
            }
        }
        try {
            app.getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            networkCallback = callback
        } catch (e: RuntimeException) {
            // Some Android 11 builds throw a SecurityException here. Mosh then notices by the silence.
            Log.w(TAG, "Couldn't watch the network", e)
        }
    }

    private companion object {
        const val TAG = "PowerNetworkMonitor"

        /** As text: LinkAddress also compares lifetimes, which every router advertisement renews. */
        fun linkOf(properties: LinkProperties): Pair<String?, Set<String?>> =
            properties.interfaceName to properties.linkAddresses.mapTo(HashSet()) { it.address.hostAddress }
    }
}
