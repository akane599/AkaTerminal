package com.ivarna.akassh

import android.app.Application
import com.ivarna.akassh.core.runtime.AppRuntime

class AkaSshApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRuntime.initialize(this, MainActivity::class.java)
    }
}
