package com.beamdrop.android

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

// ---------------- Internal Vector Icons (self-contained) ----------------

private fun motionIcon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

private object MotionIcons {
    val Check = motionIcon(
        "motion_check",
        "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z",
    )
    val ChevronDown = motionIcon(
        "motion_chevron_down",
        "M7.41,8.59L12,13.17l4.59,-4.58L18,10l-6,6 -6,-6 1.41,-1.41z",
    )
    val ChevronUp = motionIcon(
        "motion_chevron_up",
        "M7.41,15.41L12,10.83l4.59,4.58L18,14l-6,-6 -6,6z",
    )
    val ErrorCircle = motionIcon(
        "motion_error",
        "M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM13,17h-2v-2h2v2zM13,13h-2V7h2v6z",
    )
    val WifiOff = motionIcon(
        "motion_wifi_off",
        "M22.99,9C19.15,5.16 13.8,3.76 8.84,4.78l2.52,2.52c3.47,-0.17 6.99,1.05 9.63,3.7l2,-2zM18.99,13c-1.29,-1.29 -2.84,-2.13 -4.49,-2.56l3.53,3.53 0.96,-0.97zM2,4.27l3.11,3.11C3.29,8.12 1.88,9.16 1,10.04l2,2c0.99,-0.99 2.38,-1.84 3.96,-2.31l2.06,2.06C7.17,12.23 5.56,13.09 4.28,14.37l2,2c1.19,-1.19 2.7,-1.92 4.35,-2.12l2.14,2.14c-0.96,0.23 -1.87,0.7 -2.62,1.45L12,19.7l1.86,-1.86 4.87,4.87 1.27,-1.27L3.27,3 2,4.27z",
    )
}

// ---------------- Motion & Reduced Motion ----------------

/**
 * Returns true when the user has disabled system animations (ANIMATOR_DURATION_SCALE == 0f).
 * Respecting this collapses springs, pulses, and staggered entrances to instant/static states.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
}

/**
 * Returns true on compact screens (<360dp) or enlarged accessibility fonts (fontScale >= 1.3f),
 * signaling dual-button rows to stack vertically so labels never truncate or clip.
 */
@Composable
fun rememberCompactOrLargeFont(): Boolean {
    val config = LocalConfiguration.current
    return config.fontScale >= 1.3f || config.screenWidthDp < 360
}

object BeamMotion {
    const val StandardDurationMs = 220
    const val QuickDurationMs = 150

    fun <T> springSpec(reducedMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else spring(dampingRatio = 0.8f, stiffness = 420f)

    fun <T> tweenSpec(
        reducedMotion: Boolean = false,
        durationMillis: Int = StandardDurationMs,
    ): FiniteAnimationSpec<T> =
        if (reducedMotion) snap() else tween(durationMillis = durationMillis, easing = FastOutSlowInEasing)

    fun enterTransition(reducedMotion: Boolean = false): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = snap())
        } else {
            fadeIn(animationSpec = tween(StandardDurationMs, easing = FastOutSlowInEasing)) +
                expandVertically(
                    animationSpec = spring(dampingRatio = 0.8f, stiffness = 420f),
                    expandFrom = Alignment.Top,
                )
        }

    fun exitTransition(reducedMotion: Boolean = false): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = snap())
        } else {
            fadeOut(animationSpec = tween(180, easing = FastOutSlowInEasing)) +
                shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.8f, stiffness = 420f),
                    shrinkTowards = Alignment.Top,
                )
        }

    fun cardEnterTransition(
        reducedMotion: Boolean = false,
        index: Int = 0,
    ): EnterTransition {
        if (reducedMotion) return fadeIn(animationSpec = snap())
        val delay = (index.coerceIn(0, 6)) * 28
        return fadeIn(
            animationSpec = tween(
                durationMillis = StandardDurationMs,
                delayMillis = delay,
                easing = FastOutSlowInEasing,
            ),
        ) + slideInVertically(
            animationSpec = tween(
                durationMillis = StandardDurationMs,
                delayMillis = delay,
                easing = FastOutSlowInEasing,
            ),
            initialOffsetY = { fullHeight -> (fullHeight / 8).coerceIn(8, 28) },
        )
    }
}

// ---------------- Haptics ----------------

/**
 * Lightweight haptic feedback helper wrapping Compose's [HapticFeedback] and Android [View]
 * constants for crisp confirmation, subtle tap, and error feedback.
 */
class BeamHaptics(
    private val haptic: HapticFeedback,
    private val view: View? = null,
) {
    fun tap() {
        val performed = view?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) == true
        if (!performed) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun confirm() {
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        val performed = view?.performHapticFeedback(constant) == true
        if (!performed) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    fun error() {
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        val performed = view?.performHapticFeedback(constant) == true
        if (!performed) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    companion object {
        fun tap(haptic: HapticFeedback) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }

        fun confirm(haptic: HapticFeedback) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }

        fun error(haptic: HapticFeedback) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
}

@Composable
fun rememberBeamHaptics(): BeamHaptics {
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    return remember(haptic, view) { BeamHaptics(haptic, view) }
}

// ---------------- Live Status & Progress Visuals ----------------

/**
 * Status indicator dot with a subtle breathing halo when [pulsing] is true.
 * Automatically stays static when reduced motion is enabled.
 */
@Composable
fun PulsingStatusDot(
    color: Color,
    pulsing: Boolean,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    dotSize: Dp = 8.dp,
) {
    val reducedMotion = rememberReducedMotion()
    val containerSize = dotSize * 2.25f

    val semanticModifier = if (contentDescription != null) {
        modifier.semantics { this.contentDescription = contentDescription }
    } else {
        modifier
    }

    Box(
        modifier = semanticModifier.size(containerSize),
        contentAlignment = Alignment.Center,
    ) {
        if (pulsing && !reducedMotion) {
            val infinite = rememberInfiniteTransition(label = "status_pulse")
            val haloScale by infinite.animateFloat(
                initialValue = 0.9f,
                targetValue = 2.15f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "halo_scale",
            )
            val haloAlpha by infinite.animateFloat(
                initialValue = 0.48f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "halo_alpha",
            )
            Box(
                modifier = Modifier
                    .size(dotSize)
                    .scale(haloScale)
                    .background(color.copy(alpha = haloAlpha), CircleShape),
            )
        } else if (pulsing) {
            // Static halo cue when reduced motion is enabled so active/connecting state remains visible.
            Box(
                modifier = Modifier
                    .size(dotSize * 1.65f)
                    .background(color.copy(alpha = 0.24f), CircleShape),
            )
        }

        Box(
            modifier = Modifier
                .size(dotSize)
                .background(color, CircleShape),
        )
    }
}

/**
 * Smooth animated circular progress ring with tabular percentage label.
 * Pass a negative [progress] (e.g. -1f) for an indeterminate ring.
 */
@Composable
fun TransferProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    strokeWidth: Dp = 3.5.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    showPercentage: Boolean = true,
) {
    val reducedMotion = rememberReducedMotion()
    val fontScale = LocalConfiguration.current.fontScale
    val effectiveSize = size * fontScale.coerceIn(1f, 1.35f)
    val isIndeterminate = progress < 0f
    val clamped = progress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = clamped,
        animationSpec = BeamMotion.tweenSpec(reducedMotion = reducedMotion, durationMillis = 180),
        label = "transfer_ring_progress",
    )

    val indeterminateStartAngle = if (isIndeterminate && !reducedMotion) {
        val infinite = rememberInfiniteTransition(label = "ring_spin")
        val angle by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "ring_angle",
        )
        angle
    } else {
        -90f
    }

    val pct = (clamped * 100f).roundToInt()
    val a11yDescription = if (isIndeterminate) {
        "Aktarım hazırlanıyor"
    } else {
        "Aktarım ilerlemesi yüzde $pct"
    }

    Box(
        modifier = modifier
            .size(effectiveSize)
            .semantics(mergeDescendants = true) {
                contentDescription = a11yDescription
                progressBarRangeInfo = if (isIndeterminate) {
                    ProgressBarRangeInfo.Indeterminate
                } else {
                    ProgressBarRangeInfo(current = clamped, range = 0f..1f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(effectiveSize)) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            val topLeft = Offset(inset, inset)

            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )

            if (isIndeterminate) {
                drawArc(
                    color = color,
                    startAngle = indeterminateStartAngle,
                    sweepAngle = 95f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            } else {
                val sweep = (animatedProgress * 360f).coerceAtLeast(if (clamped > 0f) 6f else 0f)
                if (sweep > 0f) {
                    drawArc(
                        color = color,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                }
            }
        }

        if (showPercentage && !isIndeterminate && effectiveSize >= 38.dp) {
            val baseSp = if (effectiveSize >= 48.dp) 11f else 10f
            val cappedSp = (baseSp * fontScale.coerceIn(1f, 1.3f) / fontScale.coerceAtLeast(1f)).sp
            Text(
                text = "%$pct",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                    fontSize = cappedSp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

// ---------------- Reusable State Views (5 States) ----------------

/**
 * State 1 — Empty: Centered empty state with heading semantics and optional >=48dp tonal CTA.
 */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(c.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = c.onSurfaceVariant,
                modifier = Modifier.size(26.dp),
            )
        }

        Spacer(Modifier.height(2.dp))

        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = c.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )

        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = c.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(6.dp))
            FilledTonalButton(
                onClick = {
                    haptics.tap()
                    onAction()
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = actionLabel,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * State 2 — Disconnected: Polite live-region banner with collapsible technical detail
 * and responsive Yeniden dene / QR okut actions.
 */
@Composable
fun DisconnectedBanner(
    title: String,
    subtitle: String,
    detail: String? = null,
    authFailed: Boolean = false,
    onRetry: () -> Unit,
    onRepair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val stackVertically = rememberCompactOrLargeFont()

    val accent = if (authFailed) c.error else warningColor
    val containerColor = if (authFailed) c.errorContainer.copy(alpha = 0.65f) else c.surfaceContainerHigh
    val titleColor = if (authFailed) c.onErrorContainer else c.onSurface
    val bodyColor = if (authFailed) c.onErrorContainer.copy(alpha = 0.85f) else c.onSurfaceVariant

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.42f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (authFailed) MotionIcons.ErrorCircle else MotionIcons.WifiOff,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = bodyColor,
                    )
                }
            }

            if (!detail.isNullOrBlank()) {
                CollapsibleDetailToggle(
                    detail = detail,
                    labelColor = titleColor,
                )
            }

            ResponsiveActionPair(
                stackVertically = stackVertically,
                primary = { mod ->
                    if (authFailed) {
                        Button(
                            onClick = {
                                haptics.tap()
                                onRepair()
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = mod.heightIn(min = 48.dp),
                        ) {
                            Text("QR okut", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = {
                                haptics.tap()
                                onRetry()
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = mod.heightIn(min = 48.dp),
                        ) {
                            Text("Yeniden dene", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                secondary = { mod ->
                    OutlinedButton(
                        onClick = {
                            haptics.tap()
                            if (authFailed) onRetry() else onRepair()
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = mod.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = if (authFailed) "Yeniden dene" else "QR okut",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
            )
        }
    }
}

/**
 * State 3 — Transferring: Compact animated banner summarizing active uploads/downloads.
 */
@Composable
fun TransferringHeaderStrip(
    activeCount: Int,
    overallProgress: Float,
    modifier: Modifier = Modifier,
    label: String = "Aktif Aktarımlar ($activeCount)",
) {
    val c = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val isIndeterminate = overallProgress < 0f
    val clamped = overallProgress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = clamped,
        animationSpec = BeamMotion.tweenSpec(reducedMotion = reducedMotion, durationMillis = 180),
        label = "strip_progress",
    )
    val pct = (clamped * 100f).roundToInt()

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                heading()
                contentDescription = if (isIndeterminate) {
                    "$label, hazırlanıyor"
                } else {
                    "$label, yüzde $pct"
                }
            },
        shape = RoundedCornerShape(18.dp),
        color = c.primaryContainer.copy(alpha = 0.52f),
        border = BorderStroke(1.dp, c.primary.copy(alpha = 0.32f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PulsingStatusDot(
                    color = c.primary,
                    pulsing = true,
                    dotSize = 8.dp,
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = c.onPrimaryContainer,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isIndeterminate) {
                    Text(
                        text = "%$pct",
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = c.primary,
                        maxLines = 1,
                    )
                }
            }

            if (isIndeterminate) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = c.primary,
                    trackColor = c.surfaceContainerHighest,
                )
            } else {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = c.primary,
                    trackColor = c.surfaceContainerHighest,
                )
            }
        }
    }
}

/**
 * State 4 — Completed: Animated check-in-circle pill badge for finished transfers.
 */
@Composable
fun CompletedBadge(
    label: String = "Tamamlandı",
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    var appeared by remember { mutableStateOf(reducedMotion) }
    LaunchedEffect(Unit) { appeared = true }

    val scale by animateFloatAsState(
        targetValue = if (appeared) 1f else 0.86f,
        animationSpec = BeamMotion.springSpec(reducedMotion),
        label = "completed_badge_scale",
    )

    val tint = successColor
    Surface(
        modifier = modifier
            .scale(scale)
            .semantics(mergeDescendants = true) {
                contentDescription = label
            },
        shape = RoundedCornerShape(999.dp),
        color = tint.copy(alpha = 0.14f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = MotionIcons.Check,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * State 5 — Error: Assertive live-region error card with collapsible "Teknik detay" /
 * "Teknik detayı gizle" (>=48dp touch target) and responsive action buttons.
 */
@Composable
fun ErrorStateCard(
    title: String,
    summary: String,
    detail: String? = null,
    primaryActionLabel: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val stackVertically = rememberCompactOrLargeFont()

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Assertive },
        shape = RoundedCornerShape(20.dp),
        color = c.errorContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, c.error.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.error.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MotionIcons.ErrorCircle,
                        contentDescription = null,
                        tint = c.error,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = c.onErrorContainer,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = c.onErrorContainer.copy(alpha = 0.88f),
                    )
                }
            }

            if (!detail.isNullOrBlank()) {
                CollapsibleDetailToggle(
                    detail = detail,
                    labelColor = c.onErrorContainer,
                )
            }

            val hasPrimary = !primaryActionLabel.isNullOrBlank() && onPrimaryAction != null
            val hasSecondary = !secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null

            if (hasPrimary && hasSecondary) {
                ResponsiveActionPair(
                    stackVertically = stackVertically,
                    primary = { mod ->
                        Button(
                            onClick = {
                                haptics.tap()
                                onPrimaryAction!!()
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = c.error,
                                contentColor = c.onError,
                            ),
                            modifier = mod.heightIn(min = 48.dp),
                        ) {
                            Text(primaryActionLabel!!, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    secondary = { mod ->
                        OutlinedButton(
                            onClick = {
                                haptics.tap()
                                onSecondaryAction!!()
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = mod.heightIn(min = 48.dp),
                        ) {
                            Text(secondaryActionLabel!!, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    },
                )
            } else if (hasPrimary) {
                Button(
                    onClick = {
                        haptics.tap()
                        onPrimaryAction!!()
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.error,
                        contentColor = c.onError,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(primaryActionLabel!!, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            } else if (hasSecondary) {
                OutlinedButton(
                    onClick = {
                        haptics.tap()
                        onSecondaryAction!!()
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(secondaryActionLabel!!, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * Reusable collapsible "Teknik detay" / "Teknik detayı gizle" control with >=48dp touch target
 * and monospaced detail block. Safe for inline use in transfer cards, error cards, and banners.
 */
@Composable
fun CollapsibleDetailToggle(
    detail: String,
    modifier: Modifier = Modifier,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val c = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberBeamHaptics()
    var expanded by rememberSaveable(detail) { mutableStateOf(false) }
    val label = if (expanded) "Teknik detayı gizle" else "Teknik detay"

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(
                    role = Role.Button,
                    onClickLabel = label,
                ) {
                    haptics.tap()
                    expanded = !expanded
                }
                .semantics {
                    stateDescription = if (expanded) "Açık" else "Kapalı"
                }
                .padding(horizontal = 4.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (expanded) MotionIcons.ChevronUp else MotionIcons.ChevronDown,
                contentDescription = null,
                tint = labelColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = labelColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = BeamMotion.enterTransition(reducedMotion),
            exit = BeamMotion.exitTransition(reducedMotion),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                shape = RoundedCornerShape(12.dp),
                color = c.surfaceContainerLowest.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, c.outlineVariant),
            ) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = c.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }
}

@Composable
private fun ResponsiveActionPair(
    stackVertically: Boolean,
    primary: @Composable (Modifier) -> Unit,
    secondary: @Composable (Modifier) -> Unit,
) {
    if (stackVertically) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            primary(Modifier.fillMaxWidth())
            secondary(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            primary(Modifier.weight(1f))
            secondary(Modifier.weight(1f))
        }
    }
}
