package eu.kanade.translation.engines.translator.fumeto

import io.kotest.matchers.shouldBe
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class FumetoModelDownloaderTest {

    @Test
    fun `downloadVerified follows HTTP 307 relative redirect and verifies sha256`(@TempDir tempDir: File) {
        val payload = "fumeto-307-redirect-test-payload".toByteArray(Charsets.UTF_8)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        ServerSocket(0).use { server ->
            val port = server.localPort
            val serverThread = thread(start = true) {
                repeat(2) {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        val requestLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val out = sock.getOutputStream()
                        if (requestLine.startsWith("GET /initial ")) {
                            val resp = "HTTP/1.1 307 Temporary Redirect\r\n" +
                                "Location: /resolved/file.bin\r\n" +
                                "Content-Length: 0\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(resp.toByteArray(Charsets.US_ASCII))
                        } else {
                            val header = "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.US_ASCII))
                            out.write(payload)
                        }
                        out.flush()
                    }
                }
            }

            val target = File(tempDir, "file.bin")
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

            FumetoModelDownloader.downloadVerified(
                url = "http://127.0.0.1:$port/initial",
                target = target,
                expectedSize = payload.size.toLong(),
                expectedSha256 = expectedSha,
                client = client,
            )

            serverThread.join(5_000)
            target.isFile shouldBe true
            target.readBytes().contentEquals(payload) shouldBe true
        }
    }

    @Test
    fun `downloadFromMirrors falls back to second mirror when first fails`(@TempDir tempDir: File) {
        val payload = "fumeto-mirror-fallback-payload".toByteArray(Charsets.UTF_8)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        ServerSocket(0).use { fallbackServer ->
            val fallbackPort = fallbackServer.localPort
            val serverThread = thread(start = true) {
                fallbackServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(payload)
                    out.flush()
                }
            }

            // Pick a closed port to simulate ConnectException on the primary mirror
            val closedPort = ServerSocket(0).use { it.localPort }
            val target = File(tempDir, "model.bin")
            val client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()

            FumetoModelDownloader.downloadFromMirrors(
                relativePath = "model.bin",
                target = target,
                expectedSize = payload.size.toLong(),
                expectedSha256 = expectedSha,
                baseUrls = listOf("http://127.0.0.1:$closedPort", "http://127.0.0.1:$fallbackPort"),
                client = client,
                maxAttemptsPerHost = 2,
                initialBackoffMs = 10L,
            )

            serverThread.join(5_000)
            target.isFile shouldBe true
            target.readBytes().contentEquals(payload) shouldBe true
        }
    }
}
