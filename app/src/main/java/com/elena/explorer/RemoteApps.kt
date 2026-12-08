package com.elena.explorer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * What another paired device may ask this phone to do with apps: list them, install an APK it sends,
 * and open an app. Used by the Apps screen of the other device.
 */
object RemoteApps {
    private const val CH = "remote_install"
    const val ACTION = "com.elena.explorer.REMOTE_INSTALL_RESULT"

    class Status(val state: String, val msg: String)

    private val status = ConcurrentHashMap<String, Status>()
    private val pkgRe = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    fun statusOf(pkg: String): JSONObject {
        val s = status[pkg]
        return JSONObject().put("state", s?.state ?: "idle").put("msg", s?.msg ?: "")
    }

    fun setStatus(pkg: String, state: String, msg: String = "") {
        status[pkg] = Status(state, msg)
    }

    /** Every installed app: n = name, p = package, v = version name, c = version code, s = system app. */
    fun list(ctx: Context): JSONArray {
        val pm = ctx.packageManager
        val arr = JSONArray()
        @Suppress("DEPRECATION")
        val pkgs = pm.getInstalledPackages(0)
        for (pi in pkgs) {
            val ai = pi.applicationInfo ?: continue
            val sys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            val name = try {
                pm.getApplicationLabel(ai).toString()
            } catch (e: Exception) {
                pi.packageName
            }
            val code = if (Build.VERSION.SDK_INT >= 28) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            arr.put(
                JSONObject().put("n", name).put("p", pi.packageName).put("v", pi.versionName ?: "")
                    .put("c", code).put("s", sys),
            )
        }
        return arr
    }

    private fun openUnknownSources(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
        }
    }

    /** Saves the APK that the other device sends and hands it to the system installer. */
    fun receive(ctx: Context, pkg: String, len: Long, input: InputStream) {
        if (Prefs.readOnly) throw SourceException("That phone is in read-only mode", 403)
        if (!pkgRe.matches(pkg)) throw SourceException("Bad package name", 400)
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            openUnknownSources(ctx)
            throw SourceException(
                "On that phone, allow \"Install unknown apps\" for Shadow Explorer (its settings page was opened), then try again",
                403,
            )
        }
        val dir = File(ctx.cacheDir, "remote").apply { mkdirs() }
        val f = File(dir, "$pkg.apk")
        f.delete()
        f.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        if (f.length() != len) throw SourceException("Upload interrupted", 400)
        setStatus(pkg, "installing")
        try {
            install(ctx, f, pkg)
        } catch (e: Exception) {
            setStatus(pkg, "failed", e.message ?: "install failed")
            throw SourceException(e.message ?: "install failed", 500)
        }
    }

    private fun install(ctx: Context, apk: File, pkg: String) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { i ->
                s.openWrite("app.apk", 0, apk.length()).use { o ->
                    i.copyTo(o)
                    s.fsync(o)
                }
            }
            val intent = Intent(ctx, RemoteInstallReceiver::class.java).setAction(ACTION).putExtra("pkg", pkg)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    private fun notifyTap(ctx: Context, id: Int, title: String, text: String, target: Intent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Requests from paired devices", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, id, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        try {
            nm.notify(id, n)
        } catch (e: Exception) {
        }
    }

    /** The system wants the owner of this phone to confirm: open its screen, and leave a notification to tap. */
    fun askUser(ctx: Context, pkg: String, confirm: Intent) {
        setStatus(pkg, "confirm")
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(confirm)
        } catch (e: Exception) {
        }
        val label = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
        notifyTap(ctx, pkg.hashCode(), "Install request", "Tap to confirm installing $label", confirm)
    }

    /** Opens an app on this phone (the system may block this while the screen is off or Shadow Explorer is in the background). */
    fun launch(ctx: Context, pkg: String) {
        if (!pkgRe.matches(pkg)) throw SourceException("Bad package name", 400)
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw SourceException("That app is not installed or has no screen to open", 404)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
        }
        notifyTap(ctx, pkg.hashCode() + 1, "Open request", "Tap to open the app", i)
    }
}

/** Result of the install session started by [RemoteApps.install]. */
class RemoteInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) RemoteApps.askUser(context, pkg, confirm)
                else RemoteApps.setStatus(pkg, "failed", "the system did not show an install screen")
            }
            PackageInstaller.STATUS_SUCCESS -> {
                RemoteApps.setStatus(pkg, "success")
                File(context.cacheDir, "remote/$pkg.apk").delete()
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "install failed"
                val hint = if (msg.contains("INCOMPATIBLE", true) || msg.contains("signature", true)) {
                    "$msg. The installed copy was signed with another key: uninstall it on that phone once, then install again"
                } else {
                    msg
                }
                RemoteApps.setStatus(pkg, "failed", hint)
            }
        }
    }
}
