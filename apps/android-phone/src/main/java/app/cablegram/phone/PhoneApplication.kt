package app.cablegram.phone

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.cablegram.phone.diagnostics.PhoneDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow

class PhoneApplication : Application() {
    internal val foreground = MutableStateFlow(false)

    override fun onCreate() {
        super.onCreate()
        PhoneLanguageOverride.init(this)
        PhoneDiagnostics.init(this)
        // Before any Telegram client starts: it must connect through the owner's proxy from the first attempt (issue #242).
        app.cablegram.telegram.TelegramProxies.load(this)
        // Remember a switch to api-direct across restarts, so a cold start during a Cloudflare block doesn't wait.
        getSharedPreferences("cablegram_network", MODE_PRIVATE).let { prefs ->
            DirectFallback.shared.restore(prefs.getLong("direct_until", 0L))
            DirectFallback.shared.persist = {
                prefs.edit().putLong("direct_until", it).apply()
                PairLog.i(if (it > 0) "Server: ${DirectFallback.PRIMARY_HOST} unreachable, using ${DirectFallback.DIRECT_HOST}" else "Server: back to ${DirectFallback.PRIMARY_HOST}")
            }
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0) {
                    foreground.value = true
                    if (PairingStore(this@PhoneApplication).tvs.isNotEmpty()) LanLibraryService.start(this@PhoneApplication)
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (--started == 0) foreground.value = false
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Spec 008 FR-013: catch up when the app opens and after new posts in auto-add chats.
        PhoneAutoAdd.startLive(this)
    }
}
