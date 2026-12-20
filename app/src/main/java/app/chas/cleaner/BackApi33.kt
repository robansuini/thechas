package app.chas.cleaner

import android.annotation.TargetApi
import android.app.Activity
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.WeakHashMap

/**
 * Predictive back (Android 13+). Kept in its own object so the newer classes it uses
 * are only loaded on devices that have them.
 */
@TargetApi(33)
object BackApi33 {
    private val registered = WeakHashMap<Activity, OnBackInvokedCallback>()

    /** Registers [onBack] while [intercept] is true; unregisters it otherwise. */
    fun set(activity: Activity, intercept: Boolean, onBack: () -> Unit) {
        val current = registered[activity]
        if (intercept && current == null) {
            val cb = OnBackInvokedCallback { onBack() }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
            )
            registered[activity] = cb
        } else if (!intercept && current != null) {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(current)
            registered.remove(activity)
        }
    }
}
