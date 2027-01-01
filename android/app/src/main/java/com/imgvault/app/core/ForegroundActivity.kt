package com.imgvault.app.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * The currently resumed Activity, if any.
 *
 * The rendered-page scrape (LinkMediaExtractor) must attach its
 * invisible WebView to a window decor view or the page never loads.
 * A fresh share runs with the Activity as context, so it worked;
 * the UploadWorker re-download path only has the application
 * context, the WebView stayed unattached, and Facebook photo posts
 * failed with a misleading "no extractor" error (user bug,
 * 2027-01-01). Work that needs a window asks here instead of
 * assuming its context is an Activity.
 */
object ForegroundActivity {
    @Volatile
    private var currentRef: WeakReference<Activity>? = null

    fun current(): Activity? =
        currentRef?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    fun register(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                currentRef = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (currentRef?.get() === activity) currentRef = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (currentRef?.get() === activity) currentRef = null
            }
        })
    }
}
