package com.bydmate.app.cluster

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.helper.DisplayWindow
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * End of a projection whose app came out of another launcher's window on DiLink 3.0: Home
 * puts the app back into it, and the 18 -> 0 power-down is skipped only when that launcher's
 * activity is confirmed visible on the cluster. Every other case keeps the power-down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ClusterProjectionHandBackTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences(
        ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
    private val launcherShown = DisplayWindow(LAUNCHER, 10066, activity = true, visible = true)

    @Before
    fun setUp() {
        resetManagerState()
        prefs.edit().clear()
            .putBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, true)
            .putString(ClusterProjectionManager.KEY_TARGET_PACKAGE, APP)
            .commit()
    }

    @After
    fun tearDown() {
        resetManagerState()
        prefs.edit().clear().commit()
    }

    @Test fun `launcher back on the cluster - Home sent, no power-down, marker cleared`() {
        val helper = helper(origin = EMBED, windows = listOf(launcherShown))

        project(helper, SURFACE)

        coVerifyOrder { helper.pressHome(); helper.listDisplayWindows(CLUSTER) }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
        assertEquals(false, marker())
    }

    @Test fun `launcher that needs a moment is waited for`() {
        val helper = helper(origin = EMBED, windows = emptyList())
        coEvery { helper.listDisplayWindows(CLUSTER) } returnsMany listOf(
            listOf(launcherShown.copy(visible = false)), listOf(launcherShown))

        project(helper, SURFACE)

        coVerify(exactly = 2) { helper.listDisplayWindows(CLUSTER) }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
    }

    @Test fun `nobody else visible on the cluster - power-down as before`() {
        val notForeign = listOf(
            launcherShown.copy(visible = false),
            DisplayWindow(APP, 10062, activity = true, visible = true),
            DisplayWindow("com.bydmate.app", 10100, activity = true, visible = true),
            DisplayWindow("android", 1000, activity = true, visible = true),
            DisplayWindow("other", 10070, activity = false, visible = true),
        )
        listOf(notForeign, emptyList(), null).forEach { windows ->
            setUp()
            val helper = helper(origin = EMBED, windows = windows)
            project(helper, SURFACE)
            coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
            assertEquals(false, marker())
        }
    }

    @Test fun `app from the main screen or another firmware - no Home, power-down as before`() {
        listOf(0 to SURFACE, CLUSTER to SURFACE, EMBED to "fission_bg_XDJAScreenProjection_1")
            .forEach { (origin, surface) ->
                setUp()
                val helper = helper(origin = origin, windows = listOf(launcherShown))
                project(helper, surface)
                coVerify(exactly = 0) { helper.pressHome() }
                coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
            }
    }

    @Test @Config(sdk = [31]) fun `Android 12 - no Home, power-down as before`() {
        val helper = helper(origin = EMBED, windows = listOf(launcherShown))
        project(helper, SURFACE)
        coVerify(exactly = 0) { helper.pressHome() }
        coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
    }

    @Test fun `failed Home press keeps the power-down`() {
        val helper = helper(origin = EMBED, windows = listOf(launcherShown))
        coEvery { helper.pressHome() } returns false
        project(helper, SURFACE)
        coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
    }

    @Test fun `auto-container off - Home only, the cluster is not even queried`() {
        prefs.edit().putBoolean(ClusterProjectionManager.KEY_AUTO_CONTAINER, false).commit()
        val helper = helper(origin = EMBED, windows = listOf(launcherShown))
        project(helper, SURFACE)
        coVerify(exactly = 1) { helper.pressHome() }
        coVerify(exactly = 0) { helper.listDisplayWindows(any()) }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
    }

    @Test fun `split takeover never presses Home`() {
        val helper = helper(origin = EMBED, windows = listOf(launcherShown))
        begin(helper, SURFACE)
        var ended = false
        val job = CoroutineScope(Dispatchers.Main).launch {
            ended = ClusterProjectionManager.endProjectionForPkg(APP, context, helper, mockk(relaxed = true))
        }
        await { job.isCompleted }
        assertEquals(true, ended)
        coVerify(exactly = 0) { helper.pressHome() }
        coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
    }

    // --- helpers ---

    private fun helper(origin: Int, windows: List<DisplayWindow>?): HelperClient = mockk(relaxed = true) {
        coEvery { setClusterContainerMode(any()) } returns true
        coEvery { getTaskState(APP) } returns SplitTaskState(20, 1, 0, 0, 897, 515, displayId = origin)
        coEvery { pressHome() } returns true
        coEvery { listDisplayWindows(any()) } returns windows
    }

    /** The start of a projection as [ClusterProjectionManager] records it, without a real one. */
    private fun begin(helper: HelperClient, surface: String) {
        val handBack = field("handBack").get(ClusterProjectionManager) as ClusterHandBack
        runBlocking { handBack.begin(helper, CLUSTER, surface, APP) }
        field("projectedPackage").set(ClusterProjectionManager, APP)
        field("currentMode").set(ClusterProjectionManager, ClusterMode.FULLSCREEN)
    }

    private fun project(helper: HelperClient, surface: String) {
        begin(helper, surface)
        ClusterProjectionManager.setMode(
            context, ClusterMode.OFF, helper, mockk<HelperBootstrap>(relaxed = true))
        await {
            ClusterProjectionManager.currentMode == ClusterMode.OFF &&
                !(field("mutex").get(ClusterProjectionManager) as Mutex).isLocked
        }
    }

    private fun await(done: () -> Boolean) {
        val shadow = shadowOf(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            shadow.idleFor(Duration.ofMillis(100))
            if (done()) return
            Thread.sleep(5)
        }
        throw AssertionError("not finished (currentMode=${ClusterProjectionManager.currentMode})")
    }

    private fun marker() = prefs.getBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, true)

    private fun resetManagerState() {
        field("directDeathWatchJob").let { f ->
            (f.get(ClusterProjectionManager) as? Job)?.cancel()
            f.set(ClusterProjectionManager, null)
        }
        (field("handBack").get(ClusterProjectionManager) as ClusterHandBack).clear()
        field("currentMode").set(ClusterProjectionManager, ClusterMode.OFF)
        field("projectedPackage").set(ClusterProjectionManager, null)
        field("directDisplayId").set(ClusterProjectionManager, -1)
        field("remoteDisplayId").set(ClusterProjectionManager, -1)
        field("overlayView").set(ClusterProjectionManager, null)
        field("placementAttempted").setBoolean(ClusterProjectionManager, false)
        field("journal").set(ClusterProjectionManager, null)
        field("frame").set(ClusterProjectionManager, null)
        ClusterJournal::class.java.getDeclaredField("instance")
            .apply { isAccessible = true }
            .set(null, null)
    }

    private fun field(name: String) =
        ClusterProjectionManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private companion object {
        const val APP = "com.example.projected"
        const val LAUNCHER = "com.example.launcher"
        const val SURFACE = "fission_bg_xdjaVirtualSurface"
        const val CLUSTER = 3
        const val EMBED = 6
    }
}
