package de.cekay.mertenknx

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppIdentityTest {
    @Test
    fun applicationAndLauncherExposeTheNewNameOnTheExistingPackage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val expected = "Gerstmayr Residence Controller"
        assertEquals("de.cekay.mertenknx", context.packageName)
        assertEquals(expected, pm.getApplicationLabel(context.applicationInfo).toString())
        val launch = requireNotNull(pm.getLaunchIntentForPackage(context.packageName))
        assertEquals(expected, requireNotNull(launch.resolveActivityInfo(pm, 0)).loadLabel(pm).toString())
    }
}
