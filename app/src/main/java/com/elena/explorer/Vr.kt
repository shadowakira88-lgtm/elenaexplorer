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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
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
    val layer = rememberGraphicsLayer()
    val outer = LocalDensity.current
    val baseConfig = LocalConfiguration.current
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val wPx = constraints.maxWidth.toFloat()
        val hPx = constraints.maxHeight.toFloat()
        val land = VideoFs.on
        val panelH0 = hPx * cfg.size / 100f
        val panelW = if (land) minOf(panelH0 * 16f / 9f, wPx / 2f - 2f) else minOf(panelH0 * cfg.width / 100f, wPx / 2f - 2f)
        val panelH = if (land) panelW * 9f / 16f else panelH0
        val shift = with(outer) { cfg.eye.dp.toPx() }
        val offY = with(outer) { cfg.y.dp.toPx() }
        val top = ((hPx - panelH) / 2f + offY).roundToInt()
        val offX = with(outer) { cfg.x.dp.toPx() }
        val rightX = (wPx * 0.75f - shift + offX - panelW / 2f).roundToInt()
        val leftX = (wPx * 0.25f + shift + offX - panelW / 2f).roundToInt()
        val wDp = with(outer) { panelW.toDp() }
        val hDp = with(outer) { panelH.toDp() }
        // Lay the app out as a normal ~360dp wide phone screen, then shrink it to the view (times zoom).
        val k = panelW / (outer.density * (if (land) 640f else 360f)) * cfg.zoom / 100f
        val inner = Density(outer.density * k, outer.fontScale)
        val portrait = remember(baseConfig, land) {
            Configuration(baseConfig).apply { orientation = if (land) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT }
        }

        // Right: the live app.
        Box(
            Modifier
                .offset { IntOffset(rightX, top) }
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
                .offset { IntOffset(leftX, top) }
                .size(wDp, hDp)
                .clipToBounds()
                .drawBehind { drawLayer(layer) },
        )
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

/** VR settings (also reachable from the VR switch on the Home screen). */
@Composable
fun VrSettingsCard() {
    val c by Prefs.vr.collectAsState()
    SectionCard("VR settings") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("VR mode", fontWeight = FontWeight.Bold)
                Text(
                    "ON: the screen turns horizontal and the app is shown twice side by side (left mirrors right) for VR goggles.",
                    fontSize = 13.sp,
                )
            }
            Switch(checked = c.on, onCheckedChange = { Prefs.setVr(c.copy(on = it)) })
        }
        Stepper("View size", "${c.size}% of screen height", { Prefs.setVr(c.copy(size = step(c.size, -5, 40, 100))) }, { Prefs.setVr(c.copy(size = step(c.size, 5, 40, 100))) })
        Stepper("View width", "${c.width}% (56 = normal phone shape)", { Prefs.setVr(c.copy(width = step(c.width, -4, 40, 80))) }, { Prefs.setVr(c.copy(width = step(c.width, 4, 40, 80))) })
        Stepper("Content zoom", "${c.zoom}%", { Prefs.setVr(c.copy(zoom = step(c.zoom, -10, 50, 200))) }, { Prefs.setVr(c.copy(zoom = step(c.zoom, 10, 50, 200))) })
        Stepper("Eye distance", "${c.eye} (+ = views closer to the middle)", { Prefs.setVr(c.copy(eye = step(c.eye, -1, -120, 120))) }, { Prefs.setVr(c.copy(eye = step(c.eye, 1, -120, 120))) })
        Stepper("Left / right position", "${c.x} (+ = right)", { Prefs.setVr(c.copy(x = step(c.x, -1, -200, 200))) }, { Prefs.setVr(c.copy(x = step(c.x, 1, -200, 200))) })
        Stepper("Up / down position", "${c.y} (+ = lower)", { Prefs.setVr(c.copy(y = step(c.y, -1, -120, 120))) }, { Prefs.setVr(c.copy(y = step(c.y, 1, -120, 120))) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("Frame around each view", fontSize = 15.sp) }
            Switch(checked = c.border, onCheckedChange = { Prefs.setVr(c.copy(border = it)) })
        }
        OutlinedButton(onClick = { Prefs.setVr(VrCfg(on = c.on)) }, modifier = Modifier.fillMaxWidth()) {
            Text("Reset VR view")
        }
    }
}
