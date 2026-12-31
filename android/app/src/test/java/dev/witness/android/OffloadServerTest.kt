package dev.witness.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipInputStream

class OffloadServerTest {
    @get:Rule val temp = TemporaryFolder()

    private data class RawResponse(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun rawHttp(port: Int, request: String): RawResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 8_000
            val out = socket.getOutputStream()
            out.write(request.toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()
            val raw = socket.getInputStream().readBytes()
            val sep = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
            val idx = indexOfSubArray(raw, sep)
            assertTrue("Missing HTTP header terminator", idx >= 0)
            val headText = String(raw, 0, idx, StandardCharsets.ISO_8859_1)
            val bodyRaw = raw.copyOfRange(idx + 4, raw.size)
            val lines = headText.split("\r\n")
            val status = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                }
            }
            val body = if (headers["transfer-encoding"]?.equals("chunked", ignoreCase = true) == true) {
                decodeChunked(bodyRaw)
            } else {
                bodyRaw
            }
            return RawResponse(status, headers, body)
        }
    }

    private fun indexOfSubArray(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < data.size) {
            var lineEnd = -1
            for (i in pos until data.size - 1) {
                if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte()) {
                    lineEnd = i
                    break
                }
            }
            assertTrue("Malformed chunk size line at $pos", lineEnd >= pos)
            val sizeHex = String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII).substringBefore(';').trim()
            val chunkSize = sizeHex.toInt(16)
            pos = lineEnd + 2
            if (chunkSize == 0) {
                assertTrue("Missing trailing CRLF after zero chunk", pos + 2 <= data.size)
                break
            }
            assertTrue("Truncated chunk data", pos + chunkSize + 2 <= data.size)
            out.write(data, pos, chunkSize)
            pos += chunkSize + 2
        }
        return out.toByteArray()
    }

    @Test fun endToEndZipRangeAuthAndSecurity() {
        val outside = temp.newFile("secret.txt").apply { writeText("TOP_SECRET") }
        val libRoot = temp.newFolder("lib")
        val bundleName = "2026-12-23 17.00.00.witness"
        val bundle = File(libRoot, bundleName).apply { File(this, "take").mkdirs() }
        bundle.writeJson(
            "info.json",
            JSONObject()
                .put("format", "witness")
                .put("version", 2)
                .put("title", "Take · SC01-A T1")
                .put("health", "CLEAN")
                .put("date", "2026-12-23T17:00:00Z"),
        )
        // 600 KB payload exercises multi-chunk 256 KB streaming on both /files and /bundle.zip.
        val payload = ByteArray(600_000) { (it % 251).toByte() }
        File(bundle, "take/sample.bin").writeBytes(payload)
        File(bundle, "take/partial.part").writeText("ignored")
        File(bundle, ".DS_Store").writeText("ignored")
        bundle.writeManifest()
        Files.createSymbolicLink(File(bundle, "evil_link").toPath(), outside.toPath())

        val server = OffloadServer(
            rootsProvider = { listOf(libRoot) },
            hostProvider = { "127.0.0.1" },
        )
        val started = server.start(port = 0, requirePin = true, pin = "424242")
        try {
            assertTrue(started.isRunning)
            assertTrue(started.port > 0)
            assertEquals("http://127.0.0.1:${started.port}", started.urlString)
            val encodedId = "2026-12-23%2017.00.00.witness"

            // 1. Missing PIN -> 401
            val unauthApi = rawHttp(started.port, "GET /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            assertEquals(401, unauthApi.status)
            val unauthHome = rawHttp(started.port, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            assertEquals(401, unauthHome.status)
            assertTrue(String(unauthHome.body).contains("Enter the 6-digit PIN"))

            // 2. Query PIN on / sets HttpOnly cookie and renders index with Download .zip
            val home = rawHttp(started.port, "GET /?pin=424242 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            assertEquals(200, home.status)
            val setCookie = home.headers["set-cookie"] ?: ""
            assertTrue("Expected witness_pin cookie, got: $setCookie", setCookie.startsWith("witness_pin=424242;"))
            val html = String(home.body, StandardCharsets.UTF_8)
            assertTrue(html.contains("/api/takes/$encodedId/bundle.zip"))
            assertTrue(html.contains("Download .zip"))
            assertFalse("HTML should not advertise .witness.zip", html.contains(".witness.zip"))

            // 3. Valid PIN via Cookie -> /api/takes 200
            val list = rawHttp(
                started.port,
                "GET /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nCookie: witness_pin=424242\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, list.status)
            val arr = JSONArray(String(list.body, StandardCharsets.UTF_8))
            assertEquals(1, arr.length())
            val first = arr.getJSONObject(0)
            assertEquals(bundleName, first.getString("id"))
            assertEquals("2026-12-23 17.00.00.zip", first.getString("download_name"))
            assertEquals("/api/takes/$encodedId/bundle.zip", first.getString("download_path"))

            // 4. Range -> 206 Partial Content
            val range = rawHttp(
                started.port,
                "GET /api/takes/$encodedId/files/take/sample.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nRange: bytes=100-199\r\nConnection: close\r\n\r\n",
            )
            assertEquals(206, range.status)
            assertEquals("bytes 100-199/600000", range.headers["content-range"])
            assertArrayEquals(payload.copyOfRange(100, 200), range.body)

            // 4b. Full multi-chunk 600 KB file download via Bearer token
            val full = rawHttp(
                started.port,
                "GET /api/takes/$encodedId/files/take/sample.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer 424242\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, full.status)
            assertArrayEquals(payload, full.body)

            // 4c. Out-of-bounds range -> 416
            val badRange = rawHttp(
                started.port,
                "GET /api/takes/$encodedId/files/take/sample.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nRange: bytes=999999-\r\nConnection: close\r\n\r\n",
            )
            assertEquals(416, badRange.status)

            // 4d. Manifest endpoint
            val manifest = rawHttp(
                started.port,
                "GET /api/takes/$encodedId/manifest HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, manifest.status)
            assertEquals(1, JSONObject(String(manifest.body, StandardCharsets.UTF_8)).getInt("schema"))

            // 5. Path traversal and symlink blocked
            for (badPath in listOf(
                "/api/takes/$encodedId/files/../../secret.txt",
                "/api/takes/$encodedId/files/%2e%2e/%2e%2e/secret.txt",
                "/api/takes/$encodedId/files/%252e%252e/secret.txt",
                "/api/takes/$encodedId/files/evil_link",
            )) {
                val res = rawHttp(
                    started.port,
                    "GET $badPath HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nConnection: close\r\n\r\n",
                )
                assertTrue("Expected 400/403/404 for $badPath, got ${res.status}", res.status in setOf(400, 403, 404))
                assertFalse(String(res.body, StandardCharsets.UTF_8).contains("TOP_SECRET"))
            }

            // 6. Streaming bundle.zip: filename is .zip (NOT .witness.zip), valid ZIP containing one .witness root
            val zipHead = rawHttp(
                started.port,
                "HEAD /api/takes/$encodedId/bundle.zip HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, zipHead.status)
            assertEquals("application/zip", zipHead.headers["content-type"])
            assertEquals("attachment; filename=\"2026-12-23 17.00.00.zip\"", zipHead.headers["content-disposition"])
            assertEquals(0, zipHead.body.size)

            val zipResp = rawHttp(
                started.port,
                "GET /api/takes/$encodedId/bundle.zip HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, zipResp.status)
            assertEquals("application/zip", zipResp.headers["content-type"])
            assertEquals("attachment; filename=\"2026-12-23 17.00.00.zip\"", zipResp.headers["content-disposition"])
            assertEquals("chunked", zipResp.headers["transfer-encoding"])

            val zipEntries = LinkedHashMap<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipResp.body)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    zipEntries[entry.name] = zis.readBytes()
                }
            }
            assertEquals(
                setOf(
                    "$bundleName/info.json",
                    "$bundleName/manifest.sha256.json",
                    "$bundleName/take/sample.bin",
                ),
                zipEntries.keys,
            )
            assertArrayEquals(payload, zipEntries["$bundleName/take/sample.bin"])
            assertFalse(zipEntries.keys.any { it.contains("evil_link") || it.contains(".DS_Store") || it.endsWith(".part") })

            // 7. Disallowed method -> 405
            val post = rawHttp(
                started.port,
                "POST /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 424242\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )
            assertEquals(405, post.status)
            assertEquals("GET, HEAD", post.headers["allow"])
        } finally {
            server.stop()
        }
        assertFalse(server.status.isRunning)
    }

    @Test fun activeRecordingIsExcludedAndRejectedAndPinRateLimits() {
        val libRoot = temp.newFolder("lib")
        val active = File(libRoot, "2026-12-23 18.00.00.witness").apply { mkdirs() }
        active.writeJson("info.json", JSONObject().put("format", "witness").put("version", 2))

        val server = OffloadServer(
            rootsProvider = { listOf(libRoot) },
            activeBundleProvider = { active },
            hostProvider = { "127.0.0.1" },
        )
        val started = server.start(port = 0, requirePin = true, pin = "112233")
        try {
            val list = rawHttp(
                started.port,
                "GET /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 112233\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, list.status)
            assertEquals(0, JSONArray(String(list.body, StandardCharsets.UTF_8)).length())

            val conflict = rawHttp(
                started.port,
                "GET /api/takes/2026-12-23%2018.00.00.witness/bundle.zip HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 112233\r\nConnection: close\r\n\r\n",
            )
            assertEquals(409, conflict.status)

            // 3 wrong attempts trigger exponential backoff -> 4th attempt returns 429
            repeat(3) {
                val wrong = rawHttp(
                    started.port,
                    "GET /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 999999\r\nConnection: close\r\n\r\n",
                )
                assertEquals(401, wrong.status)
            }
            val limited = rawHttp(
                started.port,
                "GET /api/takes HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Witness-PIN: 999999\r\nConnection: close\r\n\r\n",
            )
            assertEquals(429, limited.status)
            assertTrue((limited.headers["retry-after"]?.toIntOrNull() ?: 0) >= 1)
        } finally {
            server.stop()
        }
    }

    @Test fun openModeWithoutPinAndByteRangeEdgeCases() {
        val libRoot = temp.newFolder("lib")
        val bundle = File(libRoot, "take.witness").apply { mkdirs() }
        bundle.writeJson("info.json", JSONObject().put("format", "witness").put("version", 2))
        bundle.writeManifest()

        val server = OffloadServer(rootsProvider = { listOf(libRoot) }, hostProvider = { "127.0.0.1" })
        val started = server.start(port = 0, requirePin = false)
        try {
            assertFalse(started.requirePin)
            assertEquals("", started.pin)
            val resp = rawHttp(started.port, "GET /api/takes/take.witness/bundle.zip HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals(200, resp.status)
            assertNull(resp.headers["transfer-encoding"])
            assertEquals("attachment; filename=\"take.zip\"", resp.headers["content-disposition"])
            ZipInputStream(ByteArrayInputStream(resp.body)).use { zis ->
                val names = mutableListOf<String>()
                while (true) {
                    val e = zis.nextEntry ?: break
                    names += e.name
                }
                assertTrue("take.witness/info.json" in names)
            }
        } finally {
            server.stop()
        }

        assertEquals(0L to 9L, OffloadServer.parseByteRange("bytes=0-9", 100))
        assertEquals(90L to 99L, OffloadServer.parseByteRange("bytes=90-", 100))
        assertEquals(90L to 99L, OffloadServer.parseByteRange("bytes=-10", 100))
        assertEquals(0L to 99L, OffloadServer.parseByteRange("bytes=-500", 100))
        assertEquals(50L to 99L, OffloadServer.parseByteRange("bytes=50-500", 100))
        assertNull(OffloadServer.parseByteRange("bytes=100-101", 100))
        assertNull(OffloadServer.parseByteRange("bytes=10-5", 100))
        assertNull(OffloadServer.parseByteRange("bytes=0-1,2-3", 100))
        assertNull(OffloadServer.parseByteRange("items=0-5", 100))
        assertNull(OffloadServer.parseByteRange("bytes=0-0", 0))
    }
}
