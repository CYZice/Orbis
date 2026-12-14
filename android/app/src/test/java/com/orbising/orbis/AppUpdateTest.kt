package com.orbising.orbis

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppUpdateTest {
    private val checksum = "a".repeat(64)
    private val metadata = """{"version":"0.1.73","versionCode":74,"sha256":"$checksum"}"""

    @Test fun followsLatestAssetRedirectAndPinsApkToTheCheckedVersion() = withServer { server, http ->
        server.enqueue(MockResponse().setResponseCode(302)
            .addHeader("Location", "/CYZice/Orbis/releases/download/v0.1.73/orbis.apk.version.json"))
        server.enqueue(MockResponse().setBody(metadata))

        val candidate = checkNotNull(fetchPersonalReleaseCandidate(73, http))

        assertEquals("v0.1.73", candidate.versionTag)
        assertEquals("https://github.com/CYZice/Orbis/releases/download/v0.1.73/orbis.apk", candidate.downloadUrl)
        assertEquals(checksum, candidate.expectedSha256)
        val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/1464207972/1471195b-5c35-49e2-8cb5-10ec5c0b2ba6?sig=test"
        assertEquals(true, candidate.acceptsDownloadResponse(asset))
        assertEquals(false, isAllowedUpdateDownloadUrl(asset))
        assertEquals(false, candidate.acceptsDownloadResponse(asset.replace("1464207972", "123")))
        assertEquals(false, candidate.acceptsDownloadResponse(asset.replace("https:", "http:")))
        assertEquals(false, candidate.acceptsDownloadResponse(asset.replace(".com/", ".com.example.org/")))
        assertEquals(false, candidate.copy(expectedSha256 = null).acceptsDownloadResponse(asset))
        val request = server.takeRequest()
        assertEquals("/CYZice/Orbis/releases/latest/download/orbis.apk.version.json", request.path)
        assertEquals("no-cache", request.getHeader("Cache-Control"))
        assertEquals("/CYZice/Orbis/releases/download/v0.1.73/orbis.apk.version.json", server.takeRequest().path)
    }

    @Test fun sameOrOlderVersionCodeDoesNotOfferAnUpdate() = withServer { server, http ->
        server.enqueue(MockResponse().setBody(metadata))
        server.enqueue(MockResponse().setBody(metadata))
        assertNull(fetchPersonalReleaseCandidate(74, http))
        assertNull(fetchPersonalReleaseCandidate(75, http))
    }

    @Test fun unavailableOrInvalidMetadataFailsAndCanBeRetried() = withServer { server, http ->
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody(metadata.replace("0.1.73", "0.1.73-preview")))
        server.enqueue(MockResponse().setBody(metadata.replace(checksum, "bad")))
        server.enqueue(MockResponse().setBody(metadata))

        repeat(3) { assertThrows(IOException::class.java) { fetchPersonalReleaseCandidate(73, http) } }
        assertEquals("0.1.73", fetchPersonalReleaseCandidate(73, http)?.version)
    }

    private fun withServer(test: (MockWebServer, OkHttpClient) -> Unit) {
        MockWebServer().use { server ->
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            test(server, http)
        }
    }
}
