package io.github.kev1nweng.nothingkit

import android.app.Application
import io.github.kev1nweng.nothingkit.ui.FrameworkState

class NothingKitApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FrameworkState.init()
    }
}
