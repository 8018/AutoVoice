package com.autovoice.app.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.autovoice.app.R
import kotlin.math.PI
import kotlin.math.sin

internal object AutoVoiceColors {
    val XiaomaiMint = Color(0xFF78F8DC)
    val XiaomaiMintMuted = Color(0xFF48D4B7)
    val XiaomaiPine = Color(0xFF0A6B62)
    val XiaomaiPineDark = Color(0xFF064E48)
    val XiaomaiInk = Color(0xFF10252A)
    val XiaomaiStarGold = Color(0xFFF3C952)

    val CockpitDeep = Color(0xFF0B161C)
    val CockpitSurface = Color(0xFF112028)
    val CockpitElevated = Color(0xFF172A34)
    val CockpitBorder = Color(0xFF243E4A)

    val StatusActive = Color(0xFF10B981)
    val StatusListening = Color(0xFF34E8C1)
    val StatusThinking = Color(0xFFF3C952)
    val StatusWarning = Color(0xFFF59E0B)
    val StatusError = Color(0xFFEF4444)
    val StatusIdleLight = Color(0xFF7B9399)
    val StatusIdleDark = Color(0xFF6B858E)
}

private val LightColorScheme = lightColorScheme(
    primary = AutoVoiceColors.XiaomaiPine,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD2F5EC),
    onPrimaryContainer = Color(0xFF053B36),
    secondary = Color(0xFF2D6A6B),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEEEB),
    onSecondaryContainer = Color(0xFF123738),
    tertiary = Color(0xFF8A6814),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFCF0CE),
    onTertiaryContainer = Color(0xFF3A2A03),
    background = Color(0xFFF2F6F5),
    onBackground = AutoVoiceColors.XiaomaiInk,
    surface = Color(0xFFF2F6F5),
    onSurface = AutoVoiceColors.XiaomaiInk,
    surfaceVariant = Color(0xFFE3EEEC),
    onSurfaceVariant = Color(0xFF4C656B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEAF2F0),
    surfaceContainerHigh = Color(0xFFE0ECE9),
    surfaceContainerHighest = Color(0xFFD5E4E0),
    outline = Color(0xFF8AA2A7),
    outlineVariant = Color(0xFFD2E2DE),
    error = Color(0xFFC53929),
    onError = Color.White,
    errorContainer = Color(0xFFFCE8E6),
    onErrorContainer = Color(0xFF5F140C),
)

private val DarkColorScheme = darkColorScheme(
    primary = AutoVoiceColors.XiaomaiMint,
    onPrimary = Color(0xFF042925),
    primaryContainer = Color(0xFF124640),
    onPrimaryContainer = Color(0xFFBDFCEC),
    secondary = Color(0xFF8BD3C7),
    onSecondary = Color(0xFF0A2E2B),
    secondaryContainer = Color(0xFF193C3F),
    onSecondaryContainer = Color(0xFFCDEEE8),
    tertiary = AutoVoiceColors.XiaomaiStarGold,
    onTertiary = Color(0xFF2B2002),
    tertiaryContainer = Color(0xFF45350B),
    onTertiaryContainer = Color(0xFFFCE8A6),
    background = AutoVoiceColors.CockpitDeep,
    onBackground = Color(0xFFEDF6F4),
    surface = AutoVoiceColors.CockpitDeep,
    onSurface = Color(0xFFEDF6F4),
    surfaceVariant = AutoVoiceColors.CockpitElevated,
    onSurfaceVariant = Color(0xFF93AEB5),
    surfaceContainerLowest = Color(0xFF0D1A21),
    surfaceContainerLow = AutoVoiceColors.CockpitSurface,
    surfaceContainer = AutoVoiceColors.CockpitElevated,
    surfaceContainerHigh = Color(0xFF1E3642),
    surfaceContainerHighest = Color(0xFF264250),
    outline = Color(0xFF4A6873),
    outlineVariant = AutoVoiceColors.CockpitBorder,
    error = Color(0xFFF87171),
    onError = Color(0xFF3E0808),
    errorContainer = Color(0xFF4B1618),
    onErrorContainer = Color(0xFFFECACA),
)

private val AutoVoiceShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val AutoVoiceTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
internal fun AutoVoiceTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        shapes = AutoVoiceShapes,
        typography = AutoVoiceTypography,
        content = content,
    )
}

@Composable
internal fun CockpitCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
    shape: RoundedCornerShape = RoundedCornerShape(22.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
internal fun StatusPill(
    label: String,
    dotColor: Color,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = containerColor,
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.25f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
            )
        }
    }
}

@Composable
internal fun XiaomaiAvatar(
    size: Dp = 42.dp,
    active: Boolean = false,
    accentColor: Color = AutoVoiceColors.XiaomaiMint,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "xiaomai_aura")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )

    Box(
        modifier = modifier
            .size(size)
            .drawBehind {
                if (active) {
                    val baseRadius = this.size.minDimension / 2f
                    val ringRadius = baseRadius + (pulse * 6.dp.toPx())
                    val alpha = (1f - pulse) * 0.55f
                    drawCircle(
                        color = accentColor.copy(alpha = alpha),
                        radius = ringRadius,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.xiaomai),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .border(
                    width = if (active) 2.dp else 1.5.dp,
                    color = if (active) accentColor else AutoVoiceColors.XiaomaiMint.copy(alpha = 0.5f),
                    shape = CircleShape,
                ),
        )
    }
}

@Composable
internal fun VoiceWaveIndicator(
    active: Boolean,
    thinking: Boolean = false,
    color: Color = AutoVoiceColors.XiaomaiMint,
    modifier: Modifier = Modifier.size(width = 24.dp, height = 16.dp),
) {
    val transition = rememberInfiniteTransition(label = "voice_wave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (thinking) 1300 else 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "wave_phase",
    )

    Canvas(modifier = modifier) {
        val barCount = 4
        val gap = size.width * 0.12f
        val barWidth = (size.width - gap * (barCount - 1)) / barCount
        val centerY = size.height / 2f
        val offsets = floatArrayOf(0f, 1.1f, 2.2f, 3.3f)

        for (i in 0 until barCount) {
            val fraction = when {
                active -> 0.30f + 0.70f * ((sin(phase + offsets[i]) + 1f) / 2f)
                thinking -> 0.25f + 0.35f * ((sin(phase + offsets[i] * 0.8f) + 1f) / 2f)
                else -> 0.24f
            }
            val barHeight = (size.height * fraction).coerceAtLeast(barWidth)
            val left = i * (barWidth + gap)
            drawRoundRect(
                color = if (active || thinking) color else color.copy(alpha = 0.45f),
                topLeft = Offset(left, centerY - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}
