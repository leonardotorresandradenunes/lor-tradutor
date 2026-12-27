package com.lortradutor.app

import android.app.Application
import com.google.android.material.color.DynamicColors

class LorTradutorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
