package com.lucas.mobilemanager.maintenance

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import com.lucas.mobilemanager.domain.repository.StrictSessionRepository
import com.lucas.mobilemanager.domain.time.TimeProvider
import com.lucas.mobilemanager.lock.AppLock
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppMaintenance @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lock: AppLock,
    private val sessions: StrictSessionRepository,
    private val time: TimeProvider,
) {
    private data class Handoff(
        val component: ComponentName,
        val permissionScreen: Boolean,
        val expiresAt: Long,
        val windowId: Int? = null,
    )

    private var handoff: Handoff? = null

    suspend fun isAllowed(): Boolean = sessions.current()?.isRunning(time.now()) != true && lock.canMaintainAppNow()

    fun launch(intent: Intent, open: (Intent) -> Unit) {
        val resolved = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .firstOrNull { it.activityInfo.applicationInfo.flags and SYSTEM_APP_FLAGS != 0 }
            ?.activityInfo ?: throw ActivityNotFoundException("Android maintenance activity unavailable")
        val component = ComponentName(resolved.packageName, resolved.name)
        handoff = Handoff(component, intent.action == Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            SystemClock.elapsedRealtime() + HANDOFF_TIMEOUT_MS)
        try {
            open(intent.setComponent(component))
        } catch (error: RuntimeException) {
            clear()
            throw error
        }
    }

    fun onWindowStateChanged(packageName: String?, className: String?, windowId: Int) {
        val current = handoff ?: return
        if (current.permissionScreen && packageName == current.component.packageName && className == current.component.className) {
            handoff = current.copy(windowId = windowId)
        }
    }

    fun allowsWindow(packageName: String, windowId: Int): Boolean = handoff?.let {
        SystemClock.elapsedRealtime() < it.expiresAt && packageName == it.component.packageName &&
            (!it.permissionScreen || windowId == it.windowId)
    } == true

    fun clear() { handoff = null }

    private companion object {
        const val SYSTEM_APP_FLAGS = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        const val HANDOFF_TIMEOUT_MS = 120_000L
    }
}
