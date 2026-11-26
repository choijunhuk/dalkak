package app.dalkak.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

// docs/mockup/index.html의 24x24 선 아이콘(선 두께 2, 둥근 끝)을 그대로 옮겼다.
// material-icons-extended는 APK를 키우므로 쓰지 않는다. 색은 Icon의 tint가 정한다.

private fun circle(cx: Float, cy: Float, r: Float) =
    "M${cx - r},$cy a$r,$r 0 1,0 ${2 * r},0 a$r,$r 0 1,0 ${-2 * r},0"

private fun icon(name: String, stroke: String, fill: String? = null): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = addPathNodes(stroke),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        if (fill != null) addPath(pathData = addPathNodes(fill), fill = SolidColor(Color.Black))
    }.build()

object DalkakIcons {
    val Home by lazy { icon("Home", "M4 11.5L12 4l8 7.5V20h-5v-6H9v6H4z") }
    val List by lazy {
        icon("List", "M9 7h11M9 12h11M9 17h11M4.5 7h.01M4.5 12h.01M4.5 17h.01")
    }
    val Store by lazy {
        icon("Store", "M4 9l1.5-5h13L20 9M4 9h16M5 9v11h14V9M10 20v-5h4v5")
    }
    val Sliders by lazy {
        icon("Sliders", "M4 7h9M19 7h1M4 17h1M11 17h9 ${circle(16f, 7f, 2.5f)} ${circle(8f, 17f, 2.5f)}")
    }
    val Bolt by lazy { icon("Bolt", "M13 3L5 13.5h6L10 21l8-10.5h-6z") }
    val Funnel by lazy { icon("Funnel", "M4 5h16l-6 7.5V19l-4 2v-8.5z") }
    val Arrow by lazy { icon("Arrow", "M5 12h13M13 6l6 6-6 6") }
    val Plus by lazy { icon("Plus", "M12 5v14M5 12h14") }
    val Check by lazy { icon("Check", "M5 12l4 4L19 6") }
    val Failure by lazy { icon("Failure", "M7 7l10 10M17 7L7 17") }
    val Minus by lazy { icon("Minus", "M6 12h12") }
    val Chevron by lazy { icon("Chevron", "M9 6l6 6-6 6") }
    val Sun by lazy {
        icon(
            "Sun",
            "${circle(12f, 12f, 4f)} M12 3v2M12 19v2M3 12h2M19 12h2M5.6 5.6L7 7M17 17l1.4 1.4M5.6 18.4L7 17M17 7l1.4-1.4",
        )
    }
    val PlayCircle by lazy { icon("PlayCircle", circle(12f, 12f, 9f), fill = "M10 8.5v7l5.5-3.5z") }
    val Folder by lazy { icon("Folder", "M3 6.5h6l2 2h10V19H3z") }
    val Code by lazy { icon("Code", "M9 7l-5 5 5 5M15 7l5 5-5 5") }
    val User by lazy { icon("User", "${circle(12f, 8f, 4f)} M4 20a8 8 0 0 1 16 0") }
}
