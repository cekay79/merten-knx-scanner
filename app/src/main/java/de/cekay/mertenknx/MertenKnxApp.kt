package de.cekay.mertenknx

import android.app.Application
import com.google.firebase.FirebaseApp
import de.cekay.mertenknx.logging.RemoteDebugLogger

class MertenKnxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FirebaseApp.initializeApp(this)
        RemoteDebugLogger.init(this)
    }
}
