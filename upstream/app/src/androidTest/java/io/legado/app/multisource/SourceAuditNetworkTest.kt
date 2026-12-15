package io.legado.app.multisource

import android.app.job.JobScheduler
import android.content.Context
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.iki.elonen.NanoHTTPD
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.source.BookSourceCleanup
import io.legado.app.help.source.EndpointResult
import io.legado.app.help.source.SourceAuditGate
import io.legado.app.help.source.SourceCheckPlan
import io.legado.app.help.source.SourceEndpointCheck
import io.legado.app.service.SourceAuditJobService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SourceAuditNetworkTest {
    @Test fun onlyEligiblePowerAndNetworkStatesCanRun() {
        for (flags in 0..63) {
            val bits = (0..5).map { flags and (1 shl it) != 0 }
            assertEquals("flags $flags", flags == 15, SourceAuditJobService.permitted(
                bits[0], bits[1], bits[2], bits[3], bits[4], bits[5]))
        }
    }

    @Test fun schedulerRegistersOnePersistentWifiJobAndRestoringCancelsIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(Build.VERSION.SDK_INT >= 28 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(appDb.bookSourceDao.allCount() == 0 && appDb.bookDao.allBookCount == 0)
        val prefs = context.getSharedPreferences("source-cleanup", Context.MODE_PRIVATE)
        check(LocalConfig.privacyPolicyOk && !prefs.contains("enabled"))
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val owner = Any()
        SourceAuditGate.enter(owner)
        try {
            repeat(2) { SourceAuditJobService.reconcile() }
            val info = scheduler.allPendingJobs.single { it.id == SourceAuditJobService.ID }
            assertTrue(info.isPeriodic && info.isPersisted && info.isRequireCharging)
            assertEquals(900_000L, info.intervalMillis)
            assertTrue(info.requiredNetwork!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            assertTrue(info.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            BookSourceCleanup.configure(enable = false, restore = true)
            assertFalse(SourceAuditJobService.scheduled())
            BookSourceCleanup.configure(enable = true)
            assertTrue(SourceAuditJobService.scheduled())
        } finally {
            scheduler.cancel(SourceAuditJobService.ID)
            SourceAuditGate.leave(owner)
            check(prefs.edit().remove("enabled").commit())
        }
    }

    @Test fun plainRulesUseOnlyPublicSameOriginGetWithoutCredentials() {
        val rule = BookSource(bookSourceUrl = "https://reader.example.org/#alias",
            searchUrl = "/search?key={{key}}&page={{page}}", exploreUrl = "分类::/list\n更多::/more")
        val plan = requireNotNull(SourceCheckPlan.from(rule))
        assertEquals(listOf("https://reader.example.org/search?key=book&page=1",
            "https://reader.example.org/list", "https://reader.example.org/more",
            "https://reader.example.org/"), plan.urls.map { it.toString() })
        assertTrue(plan.canDisable)
        for (menu in listOf("first::/gone&&second::@js:throw 1", "1::/a&&2::/b&&3::/c&&4::/d",
            "@js:throw 1", "first::/gone&&second::https://other.example.org/more")) {
            val partial = requireNotNull(SourceCheckPlan.from(rule.copy(exploreUrl = menu)))
            assertFalse(partial.canDisable)
            assertEquals(listOf("https://reader.example.org/"), partial.urls.map { it.toString() })
        }
        for (entry in listOf("https://user:pass@invalid.example.org", "http://localhost",
            "https://private.local", "https://reader.example.org/?access_token=secret", "http://127.0.0.1",
            "https://reader.example.org:1234", "file:///missing")) {
            assertNull(SourceCheckPlan.from(rule.copy(bookSourceUrl = entry)))
        }
        for (raw in listOf("@js:throw 1", "https://other.example.org/", "/search,{\"method\":\"POST\"}",
            "/user?token=x", "/logout", "/action?delete=all", "//user:pass@reader.example.org/")) {
            val skipped = requireNotNull(SourceCheckPlan.from(rule.copy(searchUrl = raw, exploreUrl = null)))
            assertFalse(skipped.canDisable)
            assertEquals(listOf("https://reader.example.org/"), skipped.urls.map { it.toString() })
        }
        for (address in listOf("127.0.0.1", "10.0.0.1", "192.168.5.1", "169.254.169.254",
            "172.19.0.2", "100.64.1.1", "0.0.0.0", "::1", "fc00::4", "fe80::1")) {
            assertFalse(SourceEndpointCheck.publicAddress(InetAddress.getByName(address)))
        }
    }

    @Test(timeout = 20_000) fun onlyUnambiguousPublicMissingResponsesCountAndForegroundCancelsSlowCall() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.method != Method.GET || "cookie" in session.headers || "authorization" in session.headers)
                    return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "not allowed")
                paths.add(session.uri)
                fun missing(body: String) = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", body)
                return when (session.uri) {
                    "/absent" -> missing("not found")
                    "/gone" -> newFixedLengthResponse(Response.Status.GONE, "text/plain", "removed")
                    "/restricted" -> missing("captcha")
                    "/blocked" -> missing("Access denied")
                    "/subscription" -> missing("Subscription required")
                    "/challenge" -> missing("not found").apply { addHeader("WWW-Authenticate", "Basic") }
                    "/redirect" -> missing("not found").apply { addHeader("Location", "/should-not-follow") }
                    "/broken" -> newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "later")
                    "/slow" -> {
                        started.complete(Unit)
                        release.await(8, TimeUnit.SECONDS)
                        missing("not found")
                    }
                    else -> newFixedLengthResponse("available").apply { addHeader("Set-Cookie", "test=value") }
                }
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val owner = Any()
        val speech = Any()
        try {
            val base = "http://127.0.0.1:" + server.listeningPort
            SourceEndpointCheck(SourceEndpointCheck.builder().build()).use { endpoint ->
                assertEquals(EndpointResult.REACHABLE, endpoint.check("$base/ok".toHttpUrl()))
                assertEquals(EndpointResult.MISSING, endpoint.check("$base/absent".toHttpUrl()))
                assertEquals(EndpointResult.MISSING, endpoint.check("$base/gone".toHttpUrl()))
                for (path in listOf("restricted", "blocked", "subscription", "challenge", "redirect", "broken"))
                    assertEquals(path, EndpointResult.UNKNOWN, endpoint.check("$base/$path".toHttpUrl()))
                assertEquals(9, paths.size)
                val running = launch(start = CoroutineStart.LAZY) { endpoint.check("$base/slow".toHttpUrl()) }
                assertTrue(SourceAuditGate.claim(running))
                try {
                    running.start()
                    withTimeout(5_000) { started.await() }
                    SourceAuditGate.enter(owner)
                    withTimeout(1_500) { running.join() }
                    assertTrue(running.isCancelled)
                } finally {
                    running.cancel()
                    SourceAuditGate.release(running)
                }
                SourceAuditGate.enter(speech)
                SourceAuditGate.leave(owner)
                val later = Job()
                try {
                    assertFalse(SourceAuditGate.claim(later))
                    SourceAuditGate.leave(speech)
                    assertTrue(SourceAuditGate.claim(later))
                } finally {
                    later.cancel()
                    SourceAuditGate.release(later)
                }
            }
        } finally {
            SourceAuditGate.leave(owner)
            SourceAuditGate.leave(speech)
            release.countDown()
            server.stop()
        }
    }
}
