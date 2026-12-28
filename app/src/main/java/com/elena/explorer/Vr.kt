package com.elena.explorer

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * VR goggles view. The phone is turned to landscape and the app is drawn twice, side by side, each
 * copy a "vertical" (portrait) screen. The right copy is the real, touchable one; the left copy is
 * an exact mirror of it, so both eyes see the same thing.
 */
@Composable
fun VrFrame(content: @Composable () -> Unit) {
    val cfg by Prefs.vr.collectAsState()
    val guide by VrGuide.on.collectAsState()
    val layer = rememberGraphicsLayer()
    val outer = LocalDensity.current
    val baseConfig = LocalConfiguration.current
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val wPx = constraints.maxWidth.toFloat()
        val hPx = constraints.maxHeight.toFloat()
        val land = VideoFs.on
        val eyeW = wPx / 2f
        // Frame (visible window) of each eye as fractions of its half of the screen.
        val bw = cfg.boxW / 100f
        val bh = cfg.boxH / 100f
        var fl = (1f - bw) / 2f + cfg.cutL / 100f
        var fr = (1f + bw) / 2f - cfg.cutR / 100f
        var ft = (1f - bh) / 2f + cfg.cutT / 100f
        var fb = (1f + bh) / 2f - cfg.cutB / 100f
        if (fr - fl < 0.2f) { val m = (fl + fr) / 2f; fl = m - 0.1f; fr = m + 0.1f }
        if (fb - ft < 0.2f) { val m = (ft + fb) / 2f; ft = m - 0.1f; fb = m + 0.1f }
        val frameW = (fr - fl) * eyeW
        val frameH = (fb - ft) * hPx
        // The app view (phone shape, or 16:9 for full-screen video) is fitted inside the frame.
        val aspect = if (land) 16f / 9f else cfg.width / 100f
        var panelW = frameH * aspect
        var panelH = frameH
        if (panelW > frameW - 2f) {
            panelW = (frameW - 2f).coerceAtLeast(1f)
            panelH = panelW / aspect
        }
        // Centre of each frame, with eye distance, shifts and per-eye calibration (left +eye, right -eye).
        val midX = (fl + fr) / 2f * eyeW
        val midY = (ft + fb) / 2f * hPx
        val lcx = midX + cfg.eye + cfg.h + cfg.lx
        val rcx = eyeW + midX - cfg.eye + cfg.h + cfg.rx
        val lcy = midY + cfg.v + cfg.ly
        val rcy = midY + cfg.v + cfg.ry
        val rightX = (rcx - panelW / 2f).roundToInt()
        val rightY = (rcy - panelH / 2f).roundToInt()
        val leftX = (lcx - panelW / 2f).roundToInt()
        val leftY = (lcy - panelH / 2f).roundToInt()
        val wDp = with(outer) { panelW.toDp() }
        val hDp = with(outer) { panelH.toDp() }
        // Lay the app out as a normal ~360dp wide phone screen, then shrink it to the view (times UI size and system zoom).
        val k = panelW / (outer.density * (if (land) 640f else 360f)) * cfg.ui / 100f * cfg.sys / 100f
        val inner = Density(outer.density * k, outer.fontScale)
        val portrait = remember(baseConfig, land) {
            Configuration(baseConfig).apply { orientation = if (land) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT }
        }

        // Right: the live app.
        Box(
            Modifier
                .offset { IntOffset(rightX, rightY) }
                .size(wDp, hDp)
                .clipToBounds()
                .drawWithContent {
                    layer.record { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                }
                .then(if (cfg.border) Modifier.border(1.dp, Color(0xFF3C5270)) else Modifier),
        ) {
            CompositionLocalProvider(LocalDensity provides inner, LocalConfiguration provides portrait) {
                content()
            }
        }
        // Left: mirror of the right one (declared after it, so it is drawn after it).
        Box(
            Modifier
                .offset { IntOffset(leftX, leftY) }
                .size(wDp, hDp)
                .clipToBounds()
                .drawBehind { drawLayer(layer) },
        )
        // VR settings open: outline the frame of each eye (+ centre cross) to match the goggles' lens frame.
        if (guide) {
            val gw = with(outer) { frameW.toDp() }
            val gh = with(outer) { frameH.toDp() }
            for (eye in 0..1) {
                val gx = (if (eye == 0) lcx else rcx) - frameW / 2f
                val gy = (if (eye == 0) lcy else rcy) - frameH / 2f
                Box(
                    Modifier
                        .offset { IntOffset(gx.roundToInt(), gy.roundToInt()) }
                        .size(gw, gh)
                        .border(2.dp, Color.Yellow)
                        .drawBehind {
                            val c = Offset(size.width / 2f, size.height / 2f)
                            drawLine(Color.Yellow, Offset(c.x - 24f, c.y), Offset(c.x + 24f, c.y), strokeWidth = 3f)
                            drawLine(Color.Yellow, Offset(c.x, c.y - 24f), Offset(c.x, c.y + 24f), strokeWidth = 3f)
                        },
                )
            }
        }
    }
}

@Composable
private fun Stepper(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 15.sp)
            Text(value, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = onMinus) { Text("-") }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onPlus) { Text("+") }
    }
}

private fun step(v: Int, d: Int, lo: Int, hi: Int) = (v + d).coerceIn(lo, hi)

@Composable
private fun VrNum(
    c: VrCfg, label: String, unit: String, value: Int, d: Int, lo: Int, hi: Int, hint: String = "",
    put: VrCfg.(Int) -> VrCfg,
) {
    Stepper(label, "$value$unit$hint", { Prefs.setVr(c.put(step(value, -d, lo, hi))) }, { Prefs.setVr(c.put(step(value, d, lo, hi))) })
}

/** VR settings (also reachable from the VR switch on the Home screen). Same list and order as the other Elena apps. */
@Composable
fun VrSettingsCard() {
    val c by Prefs.vr.collectAsState()
    DisposableEffect(Unit) {
        VrGuide.on.value = true
        onDispose { VrGuide.on.value = false }
    }
    SectionCard("VR settings") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("VR mode", fontWeight = FontWeight.Medium)
                Text(
                    "ON: the screen turns horizontal and the app is shown twice side by side (left mirrors right) for VR goggles. A yellow frame shows the view of each eye: match it to the lens frame of your goggles.",
                    fontSize = 13.sp,
                )
            }
            Switch(checked = c.on, onCheckedChange = { Prefs.setVr(c.copy(on = it)) })
        }
        VrNum(c, "Eye distance", " px", c.eye, 5, -300, 300, " (+ = views closer to the middle)") { copy(eye = it) }
        VrNum(c, "Vertical shift", " px", c.v, 5, -200, 200, " (+ = lower)") { copy(v = it) }
        VrNum(c, "Horizontal shift", " px", c.h, 5, -300, 300, " (+ = right)") { copy(h = it) }
        VrNum(c, "UI size", "%", c.ui, 5, 30, 150) { copy(ui = it) }
        VrNum(c, "System zoom (both eyes)", "%", c.sys, 5, 50, 150) { copy(sys = it) }
        VrNum(c, "System view resize horizontal: both", "%", c.boxW, 5, 30, 100) { copy(boxW = it) }
        VrNum(c, "System view resize horizontal: right", "%", c.cutR, 5, 0, 60, " trimmed from the right") { copy(cutR = it) }
        VrNum(c, "System view resize horizontal: left", "%", c.cutL, 5, 0, 60, " trimmed from the left") { copy(cutL = it) }
        VrNum(c, "System view resize vertical: both", "%", c.boxH, 5, 30, 100) { copy(boxH = it) }
        VrNum(c, "System view resize vertical: up", "%", c.cutT, 5, 0, 60, " trimmed from the top") { copy(cutT = it) }
        VrNum(c, "System view resize vertical: down", "%", c.cutB, 5, 0, 60, " trimmed from the bottom") { copy(cutB = it) }
        VrNum(c, "Left eye: vertical", " px", c.ly, 1, -150, 150) { copy(ly = it) }
        VrNum(c, "Right eye: vertical", " px", c.ry, 1, -150, 150) { copy(ry = it) }
        VrNum(c, "Left eye: horizontal", " px", c.lx, 1, -150, 150) { copy(lx = it) }
        VrNum(c, "Right eye: horizontal", " px", c.rx, 1, -150, 150) { copy(rx = it) }
        OutlinedButton(
            onClick = { Prefs.setVr(VrCfg(on = c.on, width = c.width, border = c.border)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Reset calibration")
        }
        // Explorer extras (below Reset calibration)
        VrNum(c, "View width", "%", c.width, 4, 40, 80, " (56 = normal phone shape)") { copy(width = it) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("Frame around each view", fontSize = 15.sp) }
            Switch(checked = c.border, onCheckedChange = { Prefs.setVr(c.copy(border = it)) })
        }
    }
}
