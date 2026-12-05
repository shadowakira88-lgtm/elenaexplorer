package com.elena.explorer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow

object UiBus {
    /** Bumped every time the app comes to the foreground, so screens re-check permissions. */
    val resume = MutableStateFlow(0)
}

object Perm {
    fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(App.instance, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun requestAllFiles(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) {
            var c: Context? = ctx
            while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
            (c as? android.app.Activity)?.requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1,
            )
            return
        }
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (x: Exception) {
                toast("Open Settings > Apps > Elena Explorer > Permissions > Files")
            }
        }
    }

    fun requestBatteryExemption(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (x: Exception) {
                toast("Open Settings > Battery and set Elena Explorer to Unrestricted")
            }
        }
    }
}

sealed class Screen {
    object Home : Screen()
    object Explorer : Screen()
    object Settings : Screen()
    object MyCode : Screen()
    object AddDevice : Screen()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1,
            )
        } else if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        if (Prefs.sharing.value) {
            try {
                ExplorerService.start(this)
            } catch (e: Exception) {
            }
        }
        setContent { ElenaTheme { Root() } }
    }

    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        val cap = KeyBus.capture
        if (cap != null) {
            if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) cap(e.keyCode)
            return true
        }
        if (e.action == android.view.KeyEvent.ACTION_DOWN && KeyBus.handle(e.keyCode)) return true
        return super.dispatchKeyEvent(e)
    }

    override fun onStart() {
        super.onStart()
        Nsd.startDiscovery()
    }

    override fun onStop() {
        super.onStop()
        Nsd.stopDiscovery()
    }

    override fun onResume() {
        super.onResume()
        UiBus.resume.value = UiBus.resume.value + 1
    }
}

@Composable
fun Root() {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val goHome = { screen = Screen.Home }
    androidx.compose.material3.Surface(
        modifier = androidx.compose.ui.Modifier.fillMaxSize(),
        color = androidx.compose.material3.MaterialTheme.colorScheme.background,
        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
    ) {
        when (screen) {
            is Screen.Home -> HomeScreen(go = { screen = it })
            is Screen.Explorer -> ExplorerScreen(onBack = goHome)
            is Screen.Settings -> SettingsScreen(onBack = goHome)
            is Screen.MyCode -> MyCodeScreen(onBack = goHome)
            is Screen.AddDevice -> AddDeviceScreen(onBack = goHome)
        }
    }
}
