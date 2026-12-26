package com.fc.zippicviewer

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import com.fc.zippicviewer.data.PrivateSpaceSession
import com.fc.zippicviewer.ui.MainActivity

class ZipPicViewerApp : Application(), Application.ActivityLifecycleCallbacks {

    private var startedActivityCount = 0
    private var isChangingConfigurations = false

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        if (!isChangingConfigurations && startedActivityCount == 0) {
            PrivateSpaceSession.onAppForegrounded(SystemClock.elapsedRealtime())
        }
        startedActivityCount++
    }

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        isChangingConfigurations = activity.isChangingConfigurations
        startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
        if (!isChangingConfigurations && startedActivityCount == 0) {
            if (activity is MainActivity && activity.isFinishing) {
                // User explicitly exited the root activity of the app -> lock immediately
                PrivateSpaceSession.lock()
            } else {
                // App moved to background -> start 20s grace period timer
                PrivateSpaceSession.onAppBackgrounded(SystemClock.elapsedRealtime())
            }
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
