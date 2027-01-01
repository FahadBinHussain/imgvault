package com.imgvault.app

import android.app.Application
import com.imgvault.app.core.ForegroundActivity
import com.imgvault.app.core.ServiceLocator

class ImgVaultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ForegroundActivity.register(this)
        ServiceLocator.init(this)
    }
}
