package hk.uwu.reareye.lyrics

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import hk.uwu.reareye.hook.support.ReloadableReceiverRegistration
import hk.uwu.reareye.hook.support.YLog
import io.github.proify.lyricon.central.BridgeCentral

/** Only SystemUI can host the bridge: the SDK targets its registration broadcasts there. */
internal class LyriconCentralFallback(
    private val enabled: () -> Boolean,
    private val start: (Context) -> Unit = { context ->
        BridgeCentral.initialize(context)
        BridgeCentral.sendBootCompleted()
    },
) : BroadcastReceiver() {
    private val registration = ReloadableReceiverRegistration("Lyricon Central fallback") { message, error ->
        YLog.error(message, error)
    }
    private var started = false

    fun listen(context: Context) = registration.register(context) {
        it.registerReceiver(this, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
    }

    fun close() = registration.unregister { it.unregisterReceiver(this) }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || !registration.isRegistered()) return
        handle(context, sentFromPackage)
    }

    // Requests run on SystemUI's main thread. Never trust a package name supplied as an extra.
    internal fun handle(context: Context, sender: String?) {
        if (sender != "com.xiaomi.subscreencenter" || started || !enabled()) return
        runCatching { start(context) }
            .onSuccess {
                started = true
                YLog.info("Lyricon handshake timed out; started bundled Central")
            }
            .onFailure { YLog.error("Cannot start bundled Lyricon Central", it) }
    }

    companion object {
        private const val ACTION = "hk.uwu.reareye.action.REQUEST_LYRICON_CENTRAL"

        fun request(context: Context) {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            context.sendBroadcast(Intent(ACTION).setPackage("com.android.systemui"), null, options.toBundle())
        }
    }
}
