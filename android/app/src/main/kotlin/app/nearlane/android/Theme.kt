package app.nearlane.android

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit

/** The Mac app's colours. Blue is something to tap, green is live, orange needs you. */
data class Palette(
    val window: Color, val bar: Color, val card: Color, val raised: Color, val line: Color, val ink: Color, val muted: Color,
    val blue: Color, val onBlue: Color, val blueTint: Color, val green: Color, val greenTint: Color,
    val orange: Color, val onOrange: Color, val orangeTint: Color,
)

private val Light = Palette(
    window = Color(0xFFFFFFFF), bar = Color(0xFFFAFAFA), card = Color(0xFFF7F7F7), raised = Color(0xFFFFFFFF), line = Color(0x17000000),
    ink = Color(0xFF171717), muted = Color(0xFF5F5F5F), blue = Color(0xFF2458D3), onBlue = Color(0xFFFFFFFF), blueTint = Color(0xFFE6EDFD),
    green = Color(0xFF197A43), greenTint = Color(0xFFE0F3E7), orange = Color(0xFFB0470F), onOrange = Color(0xFFFFFFFF), orangeTint = Color(0xFFFDEADE),
)
private val Dark = Palette(
    window = Color(0xFF1C1C1C), bar = Color(0xFF202020), card = Color(0xFF262626), raised = Color(0xFF333333), line = Color(0x1CFFFFFF),
    ink = Color(0xFFF5F5F5), muted = Color(0xFFABABAB), blue = Color(0xFF8AB0FF), onBlue = Color(0xFF0D1F4A), blueTint = Color(0xFF26345A),
    green = Color(0xFF6FD79A), greenTint = Color(0xFF213D2C), orange = Color(0xFFFFB27D), onOrange = Color(0xFF431B04), orangeTint = Color(0xFF4A3020),
)
private val LocalPalette = staticCompositionLocalOf { Light }
val palette: Palette @Composable get() = LocalPalette.current

enum class Appearance(val label: String) {
    SYSTEM("System"), LIGHT("Light"), DARK("Dark");

    fun save(context: Context) = context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit { putString("appearance", name) }

    companion object {
        fun saved(context: Context): Appearance {
            val name = context.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("appearance", null)
            return entries.firstOrNull { it.name == name } ?: SYSTEM
        }
    }
}

@Composable
fun NearlaneTheme(appearance: Appearance, content: @Composable () -> Unit) {
    val dark = if (appearance == Appearance.SYSTEM) isSystemInDarkTheme() else appearance == Appearance.DARK
    val c = if (dark) Dark else Light
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val colors = base.copy(
        primary = c.blue, onPrimary = c.onBlue, primaryContainer = c.blueTint, onPrimaryContainer = c.ink,
        secondaryContainer = c.blueTint, onSecondaryContainer = c.blue, background = c.window, onBackground = c.ink,
        surface = c.window, onSurface = c.ink, surfaceVariant = c.card, onSurfaceVariant = c.muted, surfaceTint = Color.Transparent,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.raised, outline = c.muted, outlineVariant = c.line, error = c.orange, onError = c.onOrange,
    )
    // Keeps the clock and battery readable when the app's theme differs from the phone's.
    val activity = LocalActivity.current as? ComponentActivity
    LaunchedEffect(activity, dark) {
        val style = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
        activity?.enableEdgeToEdge(style, style)
    }
    val type = Typography()
    val typography = type.copy(bodyLarge = type.bodyLarge.copy(letterSpacing = 0.sp))
    MaterialTheme(colorScheme = colors, typography = typography) { CompositionLocalProvider(LocalPalette provides c, LocalContentColor provides c.ink, content = content) }
}

// Building blocks

@Composable
fun LaneCard(modifier: Modifier = Modifier, padding: Dp = 16.dp, spacing: Dp = 10.dp, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.fillMaxWidth().clip(CardShape).background(palette.card).border(1.dp, palette.line, CardShape).padding(padding),
    Arrangement.spacedBy(spacing), content = content,
)

val CardShape = RoundedCornerShape(22.dp)

@Composable
fun Title(text: String, modifier: Modifier = Modifier, align: TextAlign? = null) = Text(
    text, modifier.semantics { heading() }, textAlign = align,
    style = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
)

@Composable
fun CardTitle(text: String, icon: ImageVector? = null) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    icon?.let { Icon(it, null, Modifier.size(20.dp)) }
    Text(text, Modifier.semantics { heading() }, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold)
}

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier, align: TextAlign? = null) =
    Text(text, modifier, color = palette.muted, fontSize = 14.sp, lineHeight = 20.sp, textAlign = align)

enum class Tone { BLUE, GREEN, ORANGE, NEUTRAL }

@Composable
fun IconBadge(icon: ImageVector, tone: Tone = Tone.BLUE, size: Dp = 40.dp, shape: Shape = RoundedCornerShape(size * 0.3f)) {
    val (front, back) = when (tone) {
        Tone.BLUE -> palette.blue to palette.blueTint
        Tone.GREEN -> palette.green to palette.greenTint
        Tone.ORANGE -> palette.orange to palette.orangeTint
        Tone.NEUTRAL -> palette.muted to palette.raised
    }
    Box(Modifier.size(size).background(back, shape), Alignment.Center) { Icon(icon, null, Modifier.size(size * 0.5f), front) }
}

@Composable
fun Chip(text: String, tone: Tone) {
    val (front, back) = if (tone == Tone.GREEN) palette.green to palette.greenTint else palette.orange to palette.orangeTint
    Text(text, Modifier.background(back, CircleShape).padding(horizontal = 12.dp, vertical = 4.dp), front, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

enum class Kind { PRIMARY, PLAIN, WARNING }

@Composable
fun Pill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, kind: Kind = Kind.PLAIN, enabled: Boolean = true) {
    val (front, back) = when (kind) {
        Kind.PRIMARY -> palette.onBlue to palette.blue
        Kind.PLAIN -> palette.ink to palette.raised
        Kind.WARNING -> palette.onOrange to palette.orange
    }
    Button(
        onClick, modifier.heightIn(min = 44.dp), enabled, CircleShape,
        ButtonDefaults.buttonColors(back, front, back.copy(alpha = back.alpha * 0.45f), front.copy(alpha = 0.55f)),
        border = if (kind == Kind.PLAIN) BorderStroke(1.dp, palette.line) else null,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
    ) { Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }
}

/** The whole row is the switch, so it is easy to hit and reads as one thing. */
@Composable
fun SwitchRow(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
    Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.SemiBold); Quiet(detail) }
    LaneSwitch(on)
}

@Composable
fun LaneSwitch(on: Boolean) = Switch(on, null, colors = SwitchDefaults.colors(
    checkedTrackColor = palette.green, checkedThumbColor = palette.window, checkedBorderColor = palette.green,
    uncheckedTrackColor = palette.raised, uncheckedThumbColor = palette.muted, uncheckedBorderColor = palette.muted,
))

/** The Mac and the phone joined by a dashed line. A dot travels along it while they are talking. */
@Composable
fun LaneLine(live: Boolean) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    val tone = if (live) Tone.BLUE else Tone.NEUTRAL
    val line = if (live) palette.blue else palette.muted
    val dot = palette.green
    IconBadge(LaneIcons.Mac, tone)
    val travel = if (live) rememberInfiniteTransition(label = "lane").animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "dot") else null
    Canvas(Modifier.weight(1f).height(12.dp)) {
        drawLine(line, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
        travel?.let { drawCircle(dot, 5.dp.toPx(), Offset(size.width * it.value, center.y)) }
    }
    IconBadge(LaneIcons.Phone, tone)
}

@Composable
fun LargeText(text: String) = Text(text, style = LocalTextStyle.current.copy(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold), textAlign = TextAlign.Center)
