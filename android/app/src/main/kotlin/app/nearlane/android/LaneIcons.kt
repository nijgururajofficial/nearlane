package app.nearlane.android

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The line icons used across the app. The Mac app uses the matching system symbols. */
object LaneIcons {
    val Home = icon("M4 11l8 -7l8 7v9h-5v-6h-6v6h-5z")
    val Bell = icon("M6 16V11a6 6 0 0 1 12 0v5l2 2H4z", "M10 21h4")
    val File = icon("M6 2h8l5 5v15H6z", "M14 2v5h5")
    val Folder = icon("M3 6h6l2 3h10v11H3z")
    val Clipboard = icon(box(5f, 5f, 14f, 16f, 3f), "M9 3h6v4H9z", "M9 12h6M9 16h4")
    val Settings = icon("M4 8h8M17 8h3M4 16h3M12 16h8", circle(14.5f, 8f, 2.5f), circle(9.5f, 16f, 2.5f))
    val Send = icon("M21 3L3 10l7 3l3 8z", "M10 13l5 -5")
    val Shield = icon("M12 3l8 3v6c0 5 -4 8 -8 9c-4 -1 -8 -4 -8 -9V6z", "M9 12l2 2l4 -4")
    val Battery = icon(box(2f, 7f, 17f, 10f, 3f), "M22 11v2M6 11v2M9 11v2M12 11v2")
    val Mac = icon(box(5f, 4f, 14f, 11f, 2f), "M2 19h20")
    val Phone = icon(box(6f, 2f, 12f, 20f, 3f), "M11 18h2")
    val Link = icon("M10 14a4 4 0 0 0 6 0l3 -3a4 4 0 0 0 -6 -6l-1 1", "M14 10a4 4 0 0 0 -6 0l-3 3a4 4 0 0 0 6 6l1 -1")
    val Text = icon("M4 7h16M4 12h16M4 17h10")
    val Check = icon("M5 12l5 5l9 -10")
    val Back = icon("M19 12H5M11 6l-6 6l6 6")
    val Camera = icon("M3 7h4l2 -3h6l2 3h4v13H3z", circle(12f, 13f, 3.5f))

    val Mirror = icon(box(2f, 4f, 14f, 11f, 2f), box(14f, 10f, 8f, 11f, 2f))

    private fun icon(vararg paths: String) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .apply {
            paths.forEach {
                addPath(addPathNodes(it), stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            }
        }.build()

    private fun box(x: Float, y: Float, w: Float, h: Float, r: Float): String {
        val a = "a$r $r 0 0 1"
        return "M${x + r} ${y}h${w - 2 * r}$a $r ${r}v${h - 2 * r}$a ${-r} ${r}h${2 * r - w}$a ${-r} ${-r}v${2 * r - h}$a $r ${-r}z"
    }

    private fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"
}
