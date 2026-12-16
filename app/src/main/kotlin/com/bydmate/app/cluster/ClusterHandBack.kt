package com.bydmate.app.cluster

import android.os.Build
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.ClusterActivation
import com.bydmate.app.helper.DisplayWindow
import com.bydmate.app.helper.HelperBinderProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Gives the DiLink 3.0 cluster back to the launcher the projected app was taken from. The app is
 * whatever the user picked for the cluster; a navigator is only the usual choice.
 *
 * A third-party launcher can host an app in a window of its own (a virtual display on the main
 * screen) and at the same time draw its own activity on the cluster display. Projecting the app
 * covers that activity, and the ordinary end of a projection loses it twice: the app comes back
 * fullscreen on display 0 while the cluster keeps its last frame, and the 18 -> 0 power-down then
 * hides the cluster display altogether. Verified on a BYD Han EV 2023 with a navigator: without
 * the power-down, one Home press restores both the launcher's window with the app in it and the
 * launcher's cluster activity, which was alive under the app all along.
 *
 * So a projection that started from such a window ends with that Home press, and the power-down is
 * skipped once the other app's activity is confirmed visible on the cluster. Everything else —
 * another firmware, an app taken from the main screen, no answer from the daemon — keeps the
 * ordinary power-down.
 *
 * Not thread-safe: every call runs under the projection mutex.
 */
internal class ClusterHandBack(private val log: (String) -> Unit) {

    /** Cluster display of a projection whose app came out of another app's window; else -1. */
    private var clusterDisplayId = NONE

    /** Remembers where [pkg] is before a projection moves it. One task read, DiLink 3.0 only. */
    suspend fun begin(helper: HelperClient, displayId: Int, displayName: String, pkg: String) {
        clear()
        if (Build.VERSION.SDK_INT != ClusterActivation.SUPPORTED_SDK) return
        if (!displayName.contains(CLUSTER_SURFACE, ignoreCase = true)) return
        val state = guarded { helper.getTaskState(pkg) } ?: return
        if (state.taskId <= 0 || state.displayId == MAIN_DISPLAY || state.displayId == displayId) return
        clusterDisplayId = displayId
        log("hand-back: $pkg taken from a window on display ${state.displayId}")
    }

    fun clear() {
        clusterDisplayId = NONE
    }

    /**
     * Call with the projected app already back on the main display. True = another app's activity is
     * visible on the cluster again, so the cluster must not be powered down. With [checkCluster]
     * false (no power-down is due) only the Home press is sent.
     */
    suspend fun finish(helper: HelperClient, pkg: String, checkCluster: Boolean): Boolean {
        val displayId = clusterDisplayId
        clear()
        if (displayId == NONE) return false
        // Let the task settle on the main display before the launcher picks it up.
        delay(HOME_DELAY_MS)
        val home = guarded { helper.pressHome() } == true
        log("hand-back: home ok=$home")
        return home && checkCluster && awaitForeignActivity(helper, displayId, pkg)
    }

    private suspend fun awaitForeignActivity(helper: HelperClient, displayId: Int, pkg: String): Boolean {
        var foreign: List<DisplayWindow>? = null
        var left = CHECKS
        while (left-- > 0) {
            delay(CHECK_INTERVAL_MS)
            foreign = guarded { helper.listDisplayWindows(displayId) }
                ?.let { foreignActivities(it, pkg) }
            // No answer or nobody there: waiting longer would only prolong a stale cluster.
            if (foreign.isNullOrEmpty() || foreign.any { it.visible }) break
        }
        val keep = foreign?.any { it.visible } == true
        val seen = foreign?.joinToString { "${it.pkg}(${it.uid}) visible=${it.visible}" } ?: "no answer"
        log("hand-back: display=$displayId others=[$seen] -> ${if (keep) "cluster kept" else "power-down"}")
        return keep
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? =
        runCatching { block() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    internal companion object {
        private const val NONE = -1
        private const val MAIN_DISPLAY = 0
        private const val CLUSTER_SURFACE = "fission_bg_xdjaVirtualSurface"
        private const val HOME_DELAY_MS = 700L
        private const val CHECK_INTERVAL_MS = 500L
        private const val CHECKS = 6

        /** android.os.Process.SHELL_UID: shell-started helpers of other apps count as apps. */
        private const val SHELL_UID = 2000
        private const val UIDS_PER_USER = 100_000

        /** Activities that are neither ours, nor the projected app's, nor the system's. */
        fun foreignActivities(windows: List<DisplayWindow>, projectedPkg: String): List<DisplayWindow> =
            windows.filter {
                it.activity && it.uid % UIDS_PER_USER >= SHELL_UID &&
                    it.pkg != projectedPkg && it.pkg != HelperBinderProtocol.APP_PACKAGE
            }
    }
}
