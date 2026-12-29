package de.cekay.mertenknx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MAX_AGE_MS = 30 * 60_000L
private val timeOnly = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY)
private val withDate = DateTimeFormatter.ofPattern("dd.MM. HH:mm", Locale.GERMANY)
private val withYear = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.GERMANY)

internal data class TemperatureStamp(val text: String, val stale: Boolean, val refreshInMs: Long)

internal fun temperatureStamp(receivedMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): TemperatureStamp {
    val received = Instant.ofEpochMilli(receivedMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val format = when {
        received.toLocalDate() == today -> timeOnly
        received.year == today.year -> withDate
        else -> withYear
    }
    // Elapsed time determines freshness, the local calendar determines the label.
    val age = nowMs - receivedMs
    val stale = age > MAX_AGE_MS
    val midnight = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val untilStale = if (stale) Long.MAX_VALUE else MAX_AGE_MS - age.coerceAtLeast(0L) + 1L
    // Also pick up manual clock and time zone changes while the screen stays open.
    val next = minOf(untilStale, midnight - nowMs, 60_000L)
    return TemperatureStamp("(Stand ${format.format(received)})", stale, next)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemperatureReading(
    value: String,
    receivedAtMs: Long?,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
    now: () -> Long = System::currentTimeMillis
) {
    if (receivedAtMs == null) {
        Text(value, modifier, style = style, color = color)
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var stamp by remember(receivedAtMs, now) { mutableStateOf(temperatureStamp(receivedAtMs, now())) }
    LaunchedEffect(lifecycle, receivedAtMs, now) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val current = temperatureStamp(receivedAtMs, now())
                stamp = current
                delay(current.refreshInMs)
            }
        }
    }
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    val tint = when {
        stamp.stale -> if (light) Color(0xFFA64300) else Color(0xFFFFB366)
        else -> if (light) Color(0xFF606367) else Color(0xFFC4C6CA)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, modifier.alignByBaseline(), style = style, color = color)
        Text(stamp.text, fontSize = 11.sp, lineHeight = 14.sp, color = tint,
            modifier = Modifier.alignByBaseline().semantics {
                if (stamp.stale) stateDescription = "Seit über 30 Minuten kein neuer Istwert"
            })
    }
}
