package party.enzomtp.pawsitive.watch.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Restrained native Wear OS dark-mode color tokens (pure OLED black canvas,
 * neutral tonal surfaces, subtle physiological coral accent).
 */
object WatchColors {
    val Background = Color(0xFF000000)
    val Surface = Color(0xFF1C1D20)
    val SurfaceElevated = Color(0xFF282A2E)
    val TextPrimary = Color(0xFFF3F4F6)
    val TextSecondary = Color(0xFFA0A4AB)
    val TextMuted = Color(0xFF6B7078)
    val AmbientText = Color(0xFFB5B8BE)

    val HeartAccent = Color(0xFFFF5C72)
    val LiveGreen = Color(0xFF6DD58C)
    val WarningAmber = Color(0xFFF6C15C)

    val ActionPrimaryBg = Color(0xFFE8EAED)
    val ActionPrimaryContent = Color(0xFF111214)

    val ActionStopBg = Color(0xFF3A1D22)
    val ActionStopContent = Color(0xFFFF9AA8)
}

@Composable
fun HeartVectorIcon(
    tint: Color,
    size: Dp = 18.dp,
    outlined: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val path = Path().apply {
                    moveTo(w * 0.50f, h * 0.86f)
                    cubicTo(w * 0.14f, h * 0.62f, w * 0.06f, h * 0.36f, w * 0.19f, h * 0.21f)
                    cubicTo(w * 0.29f, h * 0.10f, w * 0.44f, h * 0.14f, w * 0.50f, h * 0.27f)
                    cubicTo(w * 0.56f, h * 0.14f, w * 0.71f, h * 0.10f, w * 0.81f, h * 0.21f)
                    cubicTo(w * 0.94f, h * 0.36f, w * 0.86f, h * 0.62f, w * 0.50f, h * 0.86f)
                    close()
                }
                val stroke = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                onDrawBehind {
                    if (outlined) {
                        drawPath(path = path, color = tint, style = stroke)
                    } else {
                        drawPath(path = path, color = tint)
                    }
                }
            }
    )
}

@Composable
fun PlayVectorIcon(
    tint: Color,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val path = Path().apply {
                    moveTo(w * 0.30f, h * 0.18f)
                    lineTo(w * 0.82f, h * 0.50f)
                    lineTo(w * 0.30f, h * 0.82f)
                    close()
                }
                onDrawBehind {
                    drawPath(path = path, color = tint)
                }
            }
    )
}

@Composable
fun StopVectorIcon(
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val inset = this.size.width * 0.20f
                val side = this.size.width - inset * 2f
                val radius = side * 0.22f
                val topLeft = Offset(inset, inset)
                val rectSize = Size(side, side)
                val corner = CornerRadius(radius, radius)
                onDrawBehind {
                    drawRoundRect(
                        color = tint,
                        topLeft = topLeft,
                        size = rectSize,
                        cornerRadius = corner,
                    )
                }
            }
    )
}

@Composable
fun LinkVectorIcon(
    tint: Color,
    size: Dp = 18.dp,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val strokeWidth = w * 0.11f
                val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val left = Path().apply {
                    moveTo(w * 0.42f, h * 0.30f)
                    lineTo(w * 0.30f, h * 0.30f)
                    cubicTo(w * 0.12f, h * 0.30f, w * 0.12f, h * 0.70f, w * 0.30f, h * 0.70f)
                    lineTo(w * 0.42f, h * 0.70f)
                }
                val right = Path().apply {
                    moveTo(w * 0.58f, h * 0.30f)
                    lineTo(w * 0.70f, h * 0.30f)
                    cubicTo(w * 0.88f, h * 0.30f, w * 0.88f, h * 0.70f, w * 0.70f, h * 0.70f)
                    lineTo(w * 0.58f, h * 0.70f)
                }
                val start = Offset(w * 0.34f, h * 0.50f)
                val end = Offset(w * 0.66f, h * 0.50f)
                onDrawBehind {
                    drawPath(left, color = tint, style = stroke)
                    drawPath(right, color = tint, style = stroke)
                    drawLine(
                        color = tint,
                        start = start,
                        end = end,
                        strokeWidth = strokeWidth,
                        cap = StrokeCap.Round,
                    )
                }
            }
    )
}

@Composable
fun CheckVectorIcon(
    tint: Color,
    size: Dp = 16.dp,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val path = Path().apply {
                    moveTo(w * 0.18f, h * 0.52f)
                    lineTo(w * 0.41f, h * 0.75f)
                    lineTo(w * 0.82f, h * 0.27f)
                }
                val stroke = Stroke(width = w * 0.13f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                onDrawBehind {
                    drawPath(path = path, color = tint, style = stroke)
                }
            }
    )
}
