package de.cekay.mertenknx

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import de.cekay.mertenknx.ui.MertenKnxScreen

private val MertenKnxDarkColors = darkColorScheme(
    primary = Color(0xFF10B981),       // Merten / KNX Emerald Green
    onPrimary = Color(0xFF022C22),
    primaryContainer = Color(0xFF064E3B),
    onPrimaryContainer = Color(0xFFD1FAE5),
    secondary = Color(0xFF38BDF8),     // KNX IP Sky Blue
    onSecondary = Color(0xFF082F49),
    secondaryContainer = Color(0xFF0C4A6E),
    onSecondaryContainer = Color(0xFFE0F2FE),
    tertiary = Color(0xFFF59E0B),      // Bus / Prog Warning Amber
    background = Color(0xFF0B1320),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF152033),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF23324A),
    onSurfaceVariant = Color(0xFFCBD5E1),
    error = Color(0xFFF87171)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = MertenKnxDarkColors) {
                MertenKnxScreen(activity = this)
            }
        }
    }
}
