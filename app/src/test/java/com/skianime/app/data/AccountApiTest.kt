package com.skianime.app.data

import android.app.Application
import android.content.Context
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AccountApiTest {
    private val server = MockWebServer()
    private lateinit var accounts: AccountStore
    private lateinit var mal: MalApi
    private lateinit var anilist: AniListApi
    private val now = 10_000_000L

    @Before
    fun setUp() {
        server.start()
        val context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, "accounts.enc").delete()
        context.getSharedPreferences("skianime_settings", Context.MODE_PRIVATE).edit().clear().commit()
        accounts = testAccounts(context)
        val settings = SettingsStore(context, accounts)
        val client = OkHttpClient.Builder().callTimeout(4, TimeUnit.SECONDS).build()
        val tokens = MalTokenClient(client, server.url("/token").toString()) { now }
        mal = MalApi(client, settings, tokens, server.url("/v2/").toString()) { now }
        anilist = AniListApi(client, settings, server.url("/graphql").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun refreshesExpiredMalTokenAndPersistsRotatedTokens() = runBlocking {
        accounts.save(TrackService.MAL, AccountSession("old", "refresh", now - 1, "Bob"))
        server.enqueue(MockResponse().setBody(tokenResponse))
        server.enqueue(MockResponse().setBody("""{"name":"Bob"}"""))

        assertEquals("Bob", mal.viewerName())

        val refresh = server.takeRequest()
        val form = ("https://form.test/?" + refresh.body.readUtf8()).toHttpUrl()
        assertEquals("refresh_token", form.queryParameter("grant_type"))
        assertEquals("refresh", form.queryParameter("refresh_token"))
        assertNull(form.queryParameter("client_secret"))
        assertEquals("Bearer renewed", server.takeRequest().getHeader("Authorization"))
        assertEquals("rotated", accounts.session(TrackService.MAL)?.refreshToken)
        assertEquals("Bob", accounts.session(TrackService.MAL)?.userName)
        assertEquals(now + 3_600_000, accounts.session(TrackService.MAL)?.expiresAt)
    }

    @Test
    fun refreshesAfterUnauthorizedOnlyOnce() = runBlocking {
        accounts.save(TrackService.MAL, AccountSession("old", "refresh"))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(tokenResponse))
        server.enqueue(MockResponse().setResponseCode(401))

        val failure = runCatching { mal.viewerName() }.exceptionOrNull()

        assertTrue(failure is AccountHttpException)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun simultaneousRequestsShareOneRefresh() = runBlocking {
        accounts.save(TrackService.MAL, AccountSession("old", "refresh", now - 1))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (request.path == "/token") {
                MockResponse().setBody(tokenResponse)
            } else MockResponse().setBody("""{"name":"Bob"}""")
        }
        val first = async(Dispatchers.IO) { mal.viewerName() }
        val second = async(Dispatchers.IO) { mal.viewerName() }
        assertEquals("Bob", first.await())
        assertEquals("Bob", second.await())
        assertEquals(1, List(3) { server.takeRequest() }.count { it.path == "/token" })
    }

    @Test
    fun disconnectDuringRefreshDoesNotRecreateTheAccount() = runBlocking {
        accounts.save(TrackService.MAL, AccountSession("old", "refresh", now - 1))
        val requested = CountDownLatch(1)
        val finish = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested.countDown()
                return if (finish.await(3, TimeUnit.SECONDS)) MockResponse().setBody(tokenResponse)
                else MockResponse().setResponseCode(500)
            }
        }
        val request = async(Dispatchers.IO) { runCatching { mal.viewerName() } }
        assertTrue(requested.await(3, TimeUnit.SECONDS))
        accounts.save(TrackService.MAL, null)
        finish.countDown()

        assertTrue(request.await().isFailure)
        assertNull(accounts.session(TrackService.MAL))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun changingTrackingStatusOmitsProgressForBothServices() = runBlocking {
        accounts.save(TrackService.ANILIST, AccountSession("ani"))
        accounts.save(TrackService.MAL, AccountSession("mal"))
        server.enqueue(MockResponse().setBody("""{"data":{}}"""))
        server.enqueue(MockResponse().setBody("{}"))

        anilist.saveEntry(1, TrackStatus.PAUSED)
        mal.update(1, TrackStatus.PAUSED)

        val ani = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(ani.getJSONObject("variables").has("progress"))
        assertFalse(ani.getString("query").contains("progress:"))
        val form = ("https://form.test/?" + server.takeRequest().body.readUtf8()).toHttpUrl()
        assertNull(form.queryParameter("num_watched_episodes"))
        assertEquals("on_hold", form.queryParameter("status"))
        assertNull(trackingProgress(Anime(1, episodes = 24), TrackStatus.WATCHING))
        assertNull(trackingProgress(Anime(1), TrackStatus.COMPLETED))
        assertEquals(24, trackingProgress(Anime(1, episodes = 24), TrackStatus.COMPLETED))
    }

    @Test
    fun completingAKnownSeriesSendsItsEpisodeCount() = runBlocking {
        accounts.save(TrackService.ANILIST, AccountSession("ani"))
        accounts.save(TrackService.MAL, AccountSession("mal"))
        server.enqueue(MockResponse().setBody("""{"data":{}}"""))
        server.enqueue(MockResponse().setBody("{}"))
        anilist.saveEntry(1, TrackStatus.COMPLETED, 24)
        mal.update(1, TrackStatus.COMPLETED, 24)
        assertEquals(24, JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("variables").getInt("progress"))
        val form = ("https://form.test/?" + server.takeRequest().body.readUtf8()).toHttpUrl()
        assertEquals("24", form.queryParameter("num_watched_episodes"))
    }

    @Test
    fun publicBrowsingDoesNotSendAnExpiredAccountToken() = runBlocking {
        accounts.save(TrackService.ANILIST, AccountSession("expired-token", expiresAt = 1))
        server.enqueue(MockResponse().setBody("""{"data":{"Page":{"media":[]}}}"""))
        assertTrue(anilist.search("Test").isEmpty())
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    private val tokenResponse = """{"access_token":"renewed","refresh_token":"rotated","token_type":"Bearer","expires_in":3600}"""
}
