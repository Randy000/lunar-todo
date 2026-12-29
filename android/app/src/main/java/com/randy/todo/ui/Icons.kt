package com.randy.todo.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** 图标就是网页 static/index.html 里那套 SVG，线条一样粗细（弧线的两个标志位要隔开写：Compose 的解析器不认挤在一起的） */
object Ic {
    private class P(val d: String, val w: Float)  // w = 0：填充
    private fun line(d: String, w: Float = 1.6f) = P(d, w)
    private fun dot(x: Float, y: Float, r: Float) = P(round(x, y, r), 0f)
    private fun round(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"
    private fun ring(x: Float, y: Float, r: Float, w: Float = 1.6f) = P(round(x, y, r), w)

    private fun make(vararg ps: P): ImageVector = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
        for (p in ps) addPath(addPathNodes(p.d), fill = if (p.w == 0f) SolidColor(Color.Black) else null, stroke = if (p.w > 0f) SolidColor(Color.Black) else null,
            strokeLineWidth = p.w, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    }.build()

    private const val STAR = "M12 3.2l2.6 5.5 6 .8 -4.4 4.1 1.1 5.9L12 16.6l-5.3 2.9 1.1 -5.9 -4.4 -4.1 6 -.8z"

    val sun = make(ring(12f, 12f, 4.2f, 1.7f), line("M12 2.5v2.2M12 19.3v2.2M4.6 4.6l1.6 1.6M17.8 17.8l1.6 1.6M2.5 12h2.2M19.3 12h2.2M4.6 19.4l1.6 -1.6M17.8 6.2l1.6 -1.6", 1.7f))
    val alert = make(ring(12f, 12f, 8.6f), line("M12 7.4v5.4", 1.8f), dot(12f, 16.3f, 1.1f))
    val star = make(line(STAR))
    val starF = make(P(STAR, 0f), line(STAR))
    val cal = make(line("M6 5h12a2.5 2.5 0 0 1 2.5 2.5v10.5a2.5 2.5 0 0 1 -2.5 2.5h-12a2.5 2.5 0 0 1 -2.5 -2.5v-10.5a2.5 2.5 0 0 1 2.5 -2.5zM3.5 9.5h17M8 3v4M16 3v4"))
    val home = make(line("M4 10.5L12 4l8 6.5V20a1 1 0 0 1 -1 1h-4.5v-6h-5v6H5a1 1 0 0 1 -1 -1z"))
    val list = make(line("M9 6.5h11M9 12h11M9 17.5h11", 1.7f), dot(4.8f, 6.5f, 1.2f), dot(4.8f, 12f, 1.2f), dot(4.8f, 17.5f, 1.2f))
    val bell = make(line("M6 16.5V11a6 6 0 0 1 12 0v5.5l1.5 2H4.5zM10 20.5a2 2 0 0 0 4 0"))
    val repeat = make(line("M4 11V9.5A3.5 3.5 0 0 1 7.5 6H19m0 0l-3 -3m3 3l-3 3M20 13v1.5a3.5 3.5 0 0 1 -3.5 3.5H5m0 0l3 3m-3 -3l3 -3"))
    val note = make(line("M6 3.5h8.5L19 8v12.5H6zM9 12h7M9 15.5h5"))
    val plus = make(line("M12 5v14M5 12h14", 1.8f))
    val minus = make(line("M5 12h14", 1.8f))
    val x = make(line("M6.5 6.5l11 11M17.5 6.5l-11 11", 1.7f))
    val trash = make(line("M4.5 7h15M9.5 7V4.5h5V7M6.5 7l1 13h9l1 -13M10 11v6M14 11v6"))
    val search = make(ring(10.5f, 10.5f, 6f, 1.7f), line("M15 15l5 5", 1.7f))
    val gear = make(ring(12f, 12.8f, 3f), line("M12 3.6l1.6 2.3 2.7 -.6 .6 2.7 2.3 1.6 -1.2 2.5 1.2 2.4 -2.3 1.6 -.6 2.7 -2.7 -.6L12 20.4l-1.6 -2.3 -2.7 .6 -.6 -2.7 -2.3 -1.6 1.2 -2.4 -1.2 -2.5 2.3 -1.6 .6 -2.7 2.7 .6z", 1.4f))
    val more = make(dot(5.5f, 12f, 1.6f), dot(12f, 12f, 1.6f), dot(18.5f, 12f, 1.6f))
    val sort = make(line("M8 5v14m0 0l-3 -3m3 3l3 -3M16 19V5m0 0l-3 3m3 -3l3 3"))
    val back = make(line("M15 5l-7 7 7 7", 1.9f))
    val chev = make(line("M9 5l7 7 -7 7", 1.9f))
    val down = make(line("M6 9.5l6 6 6 -6", 1.7f))
    val check = make(line("M5 12.5l4.5 4.5L19 7.5", 2.2f))
    val checks = make(line("M3 7.5l2.5 2.5L10 5.5M3 15.5l2.5 2.5L10 13.5M13.5 8H21M13.5 16H21", 1.7f))
    val bulb = make(line("M9 18h6M10 21h4M12 3a6 6 0 0 0 -3.5 10.9c.6 .5 1 1.2 1 2V16h5v-.1c0 -.8 .4 -1.5 1 -2A6 6 0 0 0 12 3z"))
    val grip = make(*listOf(6.5f, 12f, 17.5f).flatMap { listOf(dot(9f, it, 1.4f), dot(15f, it, 1.4f)) }.toTypedArray())
    val later = make(line("M4 12h11m0 0l-4 -4m4 4l-4 4M19.5 5v14", 1.7f))
    val clock = make(ring(12f, 12f, 8.6f), line("M12 7.2V12l3.2 2"))
    val moon = make(line("M19.5 14.5A8 8 0 0 1 9.5 4.5a8 8 0 1 0 10 10z"))
    val send = make(line("M12 19V5.5m0 0l-6 6m6 -6l6 6", 2f))
    val cloudOff = make(line("M7.5 18.5h9.5a3.8 3.8 0 0 0 2.6 -6.6M16.9 10.6a5.2 5.2 0 0 0 -8 -3.4M6.9 9.6a4.5 4.5 0 0 0 .6 8.9M4.5 4.5l15 15"))
}
