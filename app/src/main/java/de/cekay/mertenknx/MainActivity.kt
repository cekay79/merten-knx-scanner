package de.cekay.mertenknx

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import de.cekay.mertenknx.ui.MertenKnxScreen

internal val MertenKnxLightColors = lightColorScheme(
    primary = Color(0xFF00665D),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDF5EF),
    onPrimaryContainer = Color(0xFF064E46),
    inversePrimary = Color(0xFF80D6C8),
    secondary = Color(0xFF185780),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE2F1FC),
    onSecondaryContainer = Color(0xFF113E5C),
    tertiary = Color(0xFF854A00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFF1D8),
    onTertiaryContainer = Color(0xFF673800),
    background = Color.White,
    onBackground = Color(0xFF14232D),
    surface = Color.White,
    onSurface = Color(0xFF14232D),
    surfaceVariant = Color(0xFFF0F4F7),
    onSurfaceVariant = Color(0xFF495B68),
    surfaceTint = Color.White,
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFDFE5E9),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8FAFB),
    surfaceContainer = Color(0xFFF3F6F8),
    surfaceContainerHigh = Color(0xFFEDF2F5),
    surfaceContainerHighest = Color(0xFFE6ECEF),
    inverseSurface = Color(0xFF20333E),
    inverseOnSurface = Color.White,
    outline = Color(0xFF6D7F8B),
    outlineVariant = Color(0xFFDCE4E9),
    error = Color(0xFFAD2832),
    onError = Color.White,
    errorContainer = Color(0xFFFFE9E9),
    onErrorContainer = Color(0xFF831722)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The dashboard stays white even when the phone uses its dark theme.
        val lightBars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK)
        enableEdgeToEdge(statusBarStyle = lightBars, navigationBarStyle = lightBars)
        setContent {
            MaterialTheme(colorScheme = MertenKnxLightColors) {
                MertenKnxScreen(activity = this)
            }
        }
    }
}
