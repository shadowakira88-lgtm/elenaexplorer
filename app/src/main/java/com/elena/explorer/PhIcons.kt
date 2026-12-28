package com.elena.explorer

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Phosphor Icons (Regular) as vector drawables: the soft second layer keeps its 20% opacity, so the icon stays two-tone. */
val PhBlue = Color(0xFFA8A8A3) // the quiet icon colour (name kept from the old blue)
val PhGreen = Color(0xFF7EE2A0)

@Composable
fun PhIcon(@DrawableRes id: Int, modifier: Modifier = Modifier, size: Dp = 24.dp, tint: Color = PhBlue) {
    Image(painterResource(id), null, modifier.size(size), colorFilter = ColorFilter.tint(tint))
}

/** Icon for a paired device, guessed from its name (the pairing code does not carry a device type). */
@DrawableRes
fun deviceIconRes(name: String): Int {
    val n = name.lowercase()
    fun has(vararg k: String) = k.any { n.contains(it) }
    return when {
        Regex("(^|[^a-z])nas([^a-z]|$)").containsMatchIn(n) || has("synology", "server") -> R.drawable.ph_hard_drives
        has(" tv", "tv ", "television", "bravia", "panasonic", "smarttv", "android box", "tvbox", "tv box", "skyworth") || n == "tv" -> R.drawable.ph_television
        has("windows", "desktop", "laptop", " pc", "pc ", "computer") || n == "pc" -> R.drawable.ph_desktop
        has("tablet", "tab ", " tab", "pad", "sm-t", "sm-x", "ipad") -> R.drawable.ph_device_tablet
        else -> R.drawable.ph_device_mobile
    }
}
