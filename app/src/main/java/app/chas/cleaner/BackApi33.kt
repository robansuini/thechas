package app.chas.cleaner

import android.annotation.TargetApi
import android.app.Activity
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Predictive back (Android 13+). Kept in its own object so the newer classes it uses
 * are only loaded on devices that have them. It keeps no state: the activity holds the
 * callback (typed as Any) and unregisters it, at the latest in onDestroy.
 */
@TargetApi(33)
object BackApi33 {
    fun register(activity: Activity, onBack: () -> Unit): Any {
        val cb = OnBackInvokedCallback { onBack() }
        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        return cb
    }

    fun unregister(activity: Activity, cb: Any) {
        activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb as OnBackInvokedCallback)
    }
}
