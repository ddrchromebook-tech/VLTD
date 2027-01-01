package com.vltd.automation

import android.app.Application
import com.vltd.automation.util.CrashGuard

class VltdApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(this)
    }
}
