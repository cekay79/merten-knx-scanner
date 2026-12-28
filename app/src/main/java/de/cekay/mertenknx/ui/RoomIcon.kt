package de.cekay.mertenknx.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import de.cekay.mertenknx.control.HomeRoom

@Composable
internal fun RoomIcon(room: HomeRoom, tint: Color, modifier: Modifier = Modifier) {
    val outline = when (room) {
        HomeRoom.KITCHEN ->
            "M5 9 V17 Q5 20 8 20 H16 Q19 20 19 17 V9 M2 12 H5 M19 12 H22 " +
                "M3 9 H21 M5 9 Q6 5 12 5 Q18 5 19 9 M12 5 V3 M10 3 H14"
        HomeRoom.LIVING ->
            "M5 10 V8 Q5 5 8 5 H16 Q19 5 19 8 V10 M6 20 V18 M18 20 V18 " +
                "M7 14 V12 C7 9 2.5 9 2.5 12 V16 Q2.5 18 5 18 H19 Q21.5 18 21.5 16 " +
                "V12 C21.5 9 17 9 17 12 V14 Z"
        HomeRoom.GUEST_WC ->
            "M4 4 H9 V12 H4 Z M3 4 H10 M9 12 H21 Q21 17 15 18 L16 21 H7 L8 17 Q4 16 4 12 M8 15 H20"
        HomeRoom.BATH ->
            "M2 12 H22 M3.5 12 L5 17 Q5.5 19 8 19 H16 Q18.5 19 19 17 L20.5 12 " +
                "M7 19 L6 21 M17 19 L18 21 M5 12 V6 C5 2 10 2 10 6 M8.5 6 H11.5"
        HomeRoom.BEDROOM ->
            "M3 20 V7 Q3 5 5 5 H19 Q21 5 21 7 V20 M3 17 H21 M3 12 H21 " +
                "M6 12 V10 Q6 9 7 9 H10 Q12 9 12 11 V12 M12 11 Q12 9 14 9 H17 Q18 9 18 10 V12"
        HomeRoom.OFFICE ->
            "M5 4 H19 Q21 4 21 6 V14 Q21 16 19 16 H5 Q3 16 3 14 V6 Q3 4 5 4 Z M12 16 V20 M8 20 H16"
        HomeRoom.HALL_1 -> "M3 21 H21 M6 21 V3 H18 V21 M6 3 L14 6 V21 M11 13 H11.5"
        HomeRoom.HALL_2 -> "M3 21 H21 M6 21 V3 H18 V21 M18 3 L10 6 V21 M13 13 H12.5"
    }
    LineIcon(outline, tint, modifier.size(22.dp))
}

@Composable
internal fun BulbIcon(tint: Color, modifier: Modifier = Modifier) {
    LineIcon(
        "M9 16 C9 13 5.5 13 5.5 9 C5.5 0.4 18.5 0.4 18.5 9 C18.5 13 15 13 15 16 Z " +
            "M9.5 19 H14.5 M11 22 H13",
        tint, modifier.size(20.dp)
    )
}

@Composable
private fun LineIcon(outline: String, tint: Color, modifier: Modifier) {
    val path = remember(outline) { PathParser().parsePathString(outline).toPath() }
    val stroke = remember { Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    Canvas(modifier) {
        val side = size.minDimension
        val factor = side / 24f
        withTransform({
            translate((size.width - side) / 2f, (size.height - side) / 2f)
            scale(factor, factor, pivot = Offset.Zero)
        }) {
            drawPath(path, tint, style = stroke)
        }
    }
}
