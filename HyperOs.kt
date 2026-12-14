package com.apple.siri.clean

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** Открывалки системных настроек для Xiaomi HyperOS / MIUI, у каждой есть безопасный запасной вариант. */
object HyperOs {
    private fun start(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (e: Exception) { false }

    fun appDetails(ctx: Context): Boolean =
        start(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))

    /** «Другие разрешения»: всплывающие окна в фоне, показ на экране блокировки, запуск из фона. */
    fun otherPermissions(ctx: Context): Boolean =
        start(ctx, Intent("miui.intent.action.APP_PERM_EDITOR")
            .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
            .putExtra("extra_pkgname", ctx.packageName)) ||
        start(ctx, Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", ctx.packageName)) ||
        appDetails(ctx)

    fun autostart(ctx: Context): Boolean =
        start(ctx, Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))) ||
        appDetails(ctx)

    /** Экономия энергии → «Без ограничений». */
    fun battery(ctx: Context): Boolean =
        start(ctx, Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
            .putExtra("package_name", ctx.packageName).putExtra("package_label", "Siri")) ||
        start(ctx, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))) ||
        start(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) ||
        appDetails(ctx)

    fun overlayPermission(ctx: Context): Boolean =
        start(ctx, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))) || appDetails(ctx)

    fun safe(ctx: Context, i: Intent): Boolean = start(ctx, i)
}
