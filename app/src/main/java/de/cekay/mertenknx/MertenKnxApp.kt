package de.cekay.mertenknx

import android.app.Application
import com.google.firebase.FirebaseApp
import de.cekay.mertenknx.logging.RemoteDebugLogger

class MertenKnxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.BUILD_TYPE != "preview") FirebaseApp.initializeApp(this)
        RemoteDebugLogger.init(this)
    }
}
