package de.cekay.mertenknx

import android.app.Application
import de.cekay.mertenknx.knx.DiscoveredKnxDevice
import de.cekay.mertenknx.knx.KnxDiagnosticClient
import de.cekay.mertenknx.learning.BusController
import com.google.firebase.FirebaseApp
import de.cekay.mertenknx.logging.RemoteDebugLogger

open class MertenKnxApp : Application() {
    val bus by lazy { BusController(this) }

    open fun observeBus(device: DiscoveredKnxDevice) =
        KnxDiagnosticClient.observeReadOnlyBusMonitor(this, device)

    override fun onCreate() {
        super.onCreate()
        FirebaseApp.initializeApp(this)
        RemoteDebugLogger.init(this)
    }
}
