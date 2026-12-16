package com.bydmate.app.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.AppStrings
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UpdateCheckerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val requestedUrls = mutableListOf<String>()

    private fun check(installed: String, released: String): UpdateChecker.UpdateInfo? {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        packageInfo.versionName = installed
        shadowOf(context.packageManager).installPackage(packageInfo)
        val body = """
            {"tag_name":"v$released","body":"notes","assets":[
              {"name":"BYDMate-v$released.apk","browser_download_url":"https://example.com/$released.apk"}
            ]}
        """.trimIndent()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requestedUrls += chain.request().url.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return runBlocking { UpdateChecker(client, AppStrings(context)).checkForUpdate(context, forceCheck = true) }
    }

    @Test
    fun `updates come from the fork releases`() {
        check(installed = "5.0.1.1", released = "5.0.1.2")
        assertEquals(listOf("https://api.github.com/repos/BlaCatRUz/BYDMate/releases/latest"), requestedUrls)
    }

    @Test
    fun `next fork build and next upstream base are offered`() {
        assertEquals("5.0.1.2", check(installed = "5.0.1.1", released = "5.0.1.2")?.version)
        assertEquals("5.0.2.1", check(installed = "5.0.1.1", released = "5.0.2.1")?.version)
        assertEquals("5.0.2", check(installed = "5.0.1.1", released = "5.0.2")?.version)
    }

    @Test
    fun `same build and its upstream base are not offered`() {
        assertNull(check(installed = "5.0.1.1", released = "5.0.1.1"))
        assertNull(check(installed = "5.0.1.1", released = "5.0.1"))
    }
}
