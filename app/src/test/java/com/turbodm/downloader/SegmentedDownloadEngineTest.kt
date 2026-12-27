package com.turbodm.downloader

import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.SegmentStatus
import com.turbodm.downloader.data.TaskRepository
import com.turbodm.downloader.engine.HlsDownloadEngine
import com.turbodm.downloader.engine.SegmentCoordinator
import com.turbodm.downloader.engine.SegmentPlanner
import com.turbodm.downloader.engine.SegmentedDownloadEngine
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SegmentedDownloadEngineTest {

    private lateinit var server: MiniHttpServer
    private lateinit var payload: ByteArray
    private lateinit var tempDir: File
    private val rangeRequestCount = AtomicInteger(0)
    private val hlsKey = ByteArray(16) { (it * 3 + 1).toByte() }
    private lateinit var hlsChunks: List<ByteArray>
    private lateinit var hlsExpected: ByteArray
    private var port = 0

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("turbodm_test").toFile()
        payload = ByteArray(2_400_000) // ~2.4 MB deterministic payload
        Random(12345L).nextBytes(payload)

        hlsChunks = (0 until 4).map { idx ->
            ByteArray(64 * 1024).also { Random(999L + idx).nextBytes(it) }
        }
        hlsExpected = hlsChunks.reduce { a, b -> a + b }

        server = MiniHttpServer { method, path, headers ->
            when {
                path == "/ranged/video.bin" -> {
                    val baseHeaders = mutableMapOf(
                        "Accept-Ranges" to "bytes",
                        "ETag" to "\"etag-v1\"",
                        "Content-Type" to "video/mp4",
                        "Content-Disposition" to "attachment; filename=\"test_video.mp4\""
                    )
                    if (method == "HEAD") {
                        baseHeaders["Content-Length"] = payload.size.toString()
                        MiniResponse(200, "OK", baseHeaders, ByteArray(0))
                    } else {
                        val range = headers["range"]
                        if (range != null && range.startsWith("bytes=")) {
                            rangeRequestCount.incrementAndGet()
                            val spec = range.removePrefix("bytes=").split("-")
                            val start = spec[0].toInt()
                            val end = if (spec.size > 1 && spec[1].isNotBlank()) {
                                spec[1].toInt().coerceAtMost(payload.lastIndex)
                            } else {
                                payload.lastIndex
                            }
                            val slice = payload.copyOfRange(start, end + 1)
                            baseHeaders["Content-Range"] = "bytes $start-$end/${payload.size}"
                            MiniResponse(206, "Partial Content", baseHeaders, slice)
                        } else {
                            MiniResponse(200, "OK", baseHeaders, payload)
                        }
                    }
                }
                path == "/noranges/file.bin" -> {
                    val baseHeaders = mutableMapOf("Content-Type" to "application/octet-stream")
                    if (method == "HEAD") {
                        baseHeaders["Content-Length"] = payload.size.toString()
                        MiniResponse(200, "OK", baseHeaders, ByteArray(0))
                    } else {
                        MiniResponse(200, "OK", baseHeaders, payload)
                    }
                }
                path == "/hls/master.m3u8" -> {
                    val body = """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360
                        low.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
                        high.m3u8
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                    MiniResponse(200, "OK", mapOf("Content-Type" to "application/vnd.apple.mpegurl"), body)
                }
                path == "/hls/high.m3u8" -> {
                    val body = buildString {
                        appendLine("#EXTM3U")
                        appendLine("#EXT-X-TARGETDURATION:4")
                        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
                        appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"")
                        hlsChunks.indices.forEach { idx ->
                            appendLine("#EXTINF:4.0,")
                            appendLine("seg_$idx.ts")
                        }
                        appendLine("#EXT-X-ENDLIST")
                    }.toByteArray(Charsets.UTF_8)
                    MiniResponse(200, "OK", mapOf("Content-Type" to "application/vnd.apple.mpegurl"), body)
                }
                path == "/hls/key.bin" -> {
                    MiniResponse(200, "OK", mapOf("Content-Type" to "application/octet-stream"), hlsKey)
                }
                path.startsWith("/hls/seg_") && path.endsWith(".ts") -> {
                    val idx = path.removePrefix("/hls/seg_").removeSuffix(".ts").toInt()
                    val plain = hlsChunks[idx]
                    val iv = ByteBuffer.allocate(16).putLong(0L).putLong(idx.toLong()).array()
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hlsKey, "AES"), IvParameterSpec(iv))
                    val enc = cipher.doFinal(plain)
                    MiniResponse(200, "OK", mapOf("Content-Type" to "video/mp2t"), enc)
                }
                else -> MiniResponse(404, "Not Found", emptyMap(), ByteArray(0))
            }
        }
        port = server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun segmentedDownload_8Parts_matchesSha256ByteForByte() = runTest {
        val engine = SegmentedDownloadEngine(OkHttpClient())
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/ranged/video.bin",
            fileName = "download.bin",
            saveDir = tempDir.absolutePath,
            maxConnections = 8
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertTrue(result.resumable)
        assertEquals(payload.size.toLong(), result.totalBytes)
        assertTrue("Expected multiple HTTP Range requests, got ${rangeRequestCount.get()}", rangeRequestCount.get() >= 4)

        val outFile = File(result.saveDir, result.fileName)
        assertTrue(outFile.exists())
        assertEquals(sha256(payload), sha256(outFile.readBytes()))
    }

    @Test
    fun nonRangeServer_fallsBackToSingleStreamCleanly() = runTest {
        val engine = SegmentedDownloadEngine(OkHttpClient())
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/noranges/file.bin",
            fileName = "single.bin",
            saveDir = tempDir.absolutePath,
            maxConnections = 8
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        val outFile = File(result.saveDir, result.fileName)
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun segmentCoordinator_dynamicWorkStealingCoversAllBytesWithoutOverlap() {
        val total = 4L * 1024L * 1024L // 4 MB
        val initial = SegmentPlanner.planInitialSegments(total, maxConnections = 2, supportsRanges = true)
        val coordinator = SegmentCoordinator(initial)

        val stolen = coordinator.tryStealWork()
        assertNotNull(stolen)

        val all = coordinator.snapshot().sortedBy { it.startByte }
        assertEquals(3, all.size)
        assertEquals(0L, all.first().startByte)
        assertEquals(total - 1L, all.last().endByte)
        for (i in 1 until all.size) {
            assertEquals("Segments must be strictly contiguous", all[i - 1].endByte + 1L, all[i].startByte)
        }
    }

    @Test
    fun hlsEngine_downloadsAndDecryptsAes128SegmentsConcurrently() = runTest {
        val engine = HlsDownloadEngine(OkHttpClient())
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/hls/master.m3u8",
            fileName = "stream.m3u8",
            saveDir = tempDir.absolutePath,
            maxConnections = 4,
            isHls = true
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertTrue(result.fileName.endsWith(".ts"))
        val outFile = File(result.saveDir, result.fileName)
        assertTrue(outFile.exists())
        assertArrayEquals(hlsExpected, outFile.readBytes())
    }

    @Test
    fun hlsEngine_remuxesToMp4WhenRemuxerSucceeds() = runTest {
        val engine = HlsDownloadEngine(
            client = OkHttpClient(),
            remuxer = { input, outputMp4 ->
                // Simulate native MediaMuxer output producing a valid > 1 KB seek-indexed MP4.
                val bytes = input.readBytes()
                outputMp4.writeBytes(bytes)
                true
            }
        )
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/hls/master.m3u8",
            fileName = "movie_1080p.m3u8",
            saveDir = tempDir.absolutePath,
            maxConnections = 4,
            isHls = true
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertTrue(result.fileName.endsWith(".mp4"))
        assertEquals("video/mp4", result.mimeType)
        val outFile = File(result.saveDir, result.fileName)
        assertTrue(outFile.exists())
        assertArrayEquals(hlsExpected, outFile.readBytes())
    }

    @Test
    fun hlsEngine_fallbackNeverProducesDoubleMp4TsExtension() = runTest {
        val engine = HlsDownloadEngine(
            client = OkHttpClient(),
            remuxer = null,
            chunkRemuxer = { _, _, _, _, _ -> null }
        )
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/hls/master.m3u8",
            fileName = "movie_1080p.mp4",
            saveDir = tempDir.absolutePath,
            maxConnections = 4,
            isHls = true
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertEquals("movie_1080p.ts", result.fileName)
        assertEquals("video/mp2t", result.mimeType)
        assertTrue(!result.fileName.endsWith(".mp4.ts"))
        assertTrue(File(result.saveDir, result.fileName).exists())
    }

    @Test
    fun hlsEngine_rejectsTruncatedRemuxAndPreservesFullStream() = runTest {
        val engine = HlsDownloadEngine(
            client = OkHttpClient(),
            remuxer = null,
            chunkRemuxer = { _, dir, desiredMp4Name, _, _ ->
                // Simulate MediaExtractor stopping early and returning only ~10 KB out of 256 KB!
                val tiny = File(dir, desiredMp4Name).apply { writeBytes(ByteArray(10 * 1024)) }
                com.turbodm.downloader.engine.HlsRemuxResult(
                    fileName = tiny.name,
                    fileSize = tiny.length(),
                    mimeType = "video/mp4",
                    exportedUri = null
                )
            }
        )
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/hls/master.m3u8",
            fileName = "full_movie.mp4",
            saveDir = tempDir.absolutePath,
            maxConnections = 4,
            isHls = true
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        // Must reject the truncated 10 KB MP4 and save the FULL 256 KB .ts stream intact!
        assertEquals("full_movie.ts", result.fileName)
        assertEquals("video/mp2t", result.mimeType)
        assertEquals(hlsExpected.size.toLong(), result.totalBytes)
        assertEquals(hlsExpected.size.toLong(), result.downloadedBytes)
        assertArrayEquals(hlsExpected, File(result.saveDir, result.fileName).readBytes())
    }

    @Test
    fun hlsEngine_isValidExistingChunk_rejectsHtmlErrorPayloads() {
        val bad = File(tempDir, "bad_chunk.chunk").apply {
            writeBytes("<!DOCTYPE html><html>403 Forbidden</html>".toByteArray())
        }
        val good = File(tempDir, "good_chunk.chunk").apply {
            writeBytes(ByteArray(188 * 2) { idx -> if (idx % 188 == 0) 0x47 else 0x11 })
        }
        val empty = File(tempDir, "empty.chunk").apply { writeBytes(ByteArray(0)) }

        assertTrue(!HlsDownloadEngine.isValidExistingChunk(bad))
        assertTrue(!HlsDownloadEngine.isValidExistingChunk(empty))
        assertTrue(HlsDownloadEngine.isValidExistingChunk(good))
    }

    @Test
    fun segmentedDownload_runsPartsSimultaneouslyInParallel() = runTest {
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val slowServer = MiniHttpServer { method, _, headers ->
            val baseHeaders = mutableMapOf(
                "Accept-Ranges" to "bytes",
                "Content-Type" to "video/mp4"
            )
            if (method == "HEAD") {
                baseHeaders["Content-Length"] = payload.size.toString()
                MiniResponse(200, "OK", baseHeaders, ByteArray(0))
            } else {
                val active = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(active, Math::max)
                try {
                    Thread.sleep(150)
                    val range = headers["range"]
                    val spec = range!!.removePrefix("bytes=").split("-")
                    val start = spec[0].toInt()
                    val end = spec[1].toInt().coerceAtMost(payload.lastIndex)
                    baseHeaders["Content-Range"] = "bytes $start-$end/${payload.size}"
                    MiniResponse(206, "Partial Content", baseHeaders, payload.copyOfRange(start, end + 1))
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val slowPort = slowServer.start()
        try {
            val dispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 32
            }
            val parallelClient = OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .build()
            val engine = SegmentedDownloadEngine(parallelClient)
            val task = DownloadTask(
                url = "http://127.0.0.1:$slowPort/parallel.mp4",
                fileName = "parallel.mp4",
                saveDir = tempDir.absolutePath,
                maxConnections = 8
            )
            val result = engine.download(task) {}
            assertEquals(DownloadStatus.COMPLETED, result.status)
            assertTrue(
                "Expected >= 4 simultaneous parallel connections, got peak=${peakInFlight.get()}",
                peakInFlight.get() >= 4
            )
            assertEquals(sha256(payload), sha256(File(result.saveDir, result.fileName).readBytes()))
        } finally {
            slowServer.stop()
        }
    }

    @Test
    fun segmentedDownload_writesDirectlyToProviderWithInstantFinalize() = runTest {
        val publicFile = File(tempDir, "public_direct_movie.mp4")
        val fakeUri = "content://media/external/downloads/42"
        val preallocCalls = AtomicInteger(0)
        val finalizeCalls = AtomicInteger(0)
        val writeLock = Any()

        val provider = object : com.turbodm.downloader.engine.DirectOutputProvider {
            override fun exists(uriString: String): Boolean = uriString == fakeUri && publicFile.exists()

            override fun create(
                fileName: String,
                mimeType: String,
                totalBytes: Long
            ): com.turbodm.downloader.engine.DirectDownloadOutput {
                publicFile.writeBytes(ByteArray(0))
                return open(fakeUri, fileName)!!
            }

            override fun open(
                uriString: String,
                fileName: String
            ): com.turbodm.downloader.engine.DirectDownloadOutput? {
                if (uriString != fakeUri) return null
                val raf = java.io.RandomAccessFile(publicFile, "rw")
                return object : com.turbodm.downloader.engine.DirectDownloadOutput {
                    override val uriString: String = fakeUri
                    override val fileName: String = fileName

                    override fun preallocate(totalBytes: Long) {
                        preallocCalls.incrementAndGet()
                        synchronized(writeLock) { raf.setLength(totalBytes) }
                    }

                    override fun truncateToZero() {
                        synchronized(writeLock) { raf.setLength(0L) }
                    }

                    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
                        synchronized(writeLock) {
                            raf.seek(offset)
                            raf.write(buffer, 0, length)
                        }
                    }

                    override fun currentSize(): Long = synchronized(writeLock) { raf.length() }

                    override fun close() = raf.close()
                }
            }

            override fun finalize(uriString: String): Long {
                finalizeCalls.incrementAndGet()
                return publicFile.length()
            }

            override fun abort(uriString: String) {
                publicFile.delete()
            }
        }

        val engine = SegmentedDownloadEngine(
            client = OkHttpClient.Builder()
                .dispatcher(okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                })
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .build(),
            directOutputProvider = provider
        )
        val task = DownloadTask(
            url = "http://127.0.0.1:$port/ranged/video.bin",
            fileName = "direct_movie.mp4",
            saveDir = tempDir.absolutePath,
            maxConnections = 8
        )

        val result = engine.download(task) {}
        assertEquals(DownloadStatus.COMPLETED, result.status)
        assertEquals(fakeUri, result.exportedUri)
        assertEquals(1, preallocCalls.get())
        assertEquals(1, finalizeCalls.get())
        assertEquals(payload.size.toLong(), result.downloadedBytes)
        assertEquals(sha256(payload), sha256(publicFile.readBytes()))
        assertTrue(!File(tempDir, "direct_movie.mp4.turbodm.part").exists())
        assertTrue(!File(tempDir, "direct_movie.mp4").exists())
    }

    @Test
    fun taskRepository_persistsSegmentsAndNormalizesInFlightStatusToPaused() {
        val store = File(tempDir, "queue.json")
        val repo = TaskRepository(store)
        val initial = SegmentPlanner.planInitialSegments(2_000_000L, 4, true).map {
            it.copy(downloadedBytes = 100L, status = SegmentStatus.RECEIVING, statusMessage = "Receiving")
        }
        val task = DownloadTask(
            url = "https://example.com/big.zip",
            fileName = "big.zip",
            saveDir = tempDir.absolutePath,
            totalBytes = 2_000_000L,
            downloadedBytes = 400L,
            resumable = true,
            status = DownloadStatus.DOWNLOADING,
            segments = initial,
            headers = mapOf("Referer" to "https://example.com/")
        )
        repo.saveAll(listOf(task))

        val loaded = repo.loadAll()
        assertEquals(1, loaded.size)
        assertEquals(DownloadStatus.PAUSED, loaded[0].status)
        assertEquals(4, loaded[0].segments.size)
        assertEquals(100L, loaded[0].segments[0].downloadedBytes)
        assertEquals(SegmentStatus.PAUSED, loaded[0].segments[0].status)
        assertEquals("https://example.com/", loaded[0].headers["Referer"])
    }

    private fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private data class MiniResponse(
        val code: Int,
        val reason: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private class MiniHttpServer(
        private val handler: (method: String, path: String, headers: Map<String, String>) -> MiniResponse
    ) {
        private val running = AtomicBoolean(false)
        private val pool = Executors.newCachedThreadPool()
        private var socket: ServerSocket? = null

        fun start(): Int {
            val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            socket = ss
            running.set(true)
            pool.execute {
                while (running.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    pool.execute { handleClient(client) }
                }
            }
            return ss.localPort
        }

        fun stop() {
            running.set(false)
            runCatching { socket?.close() }
            pool.shutdownNow()
        }

        private fun handleClient(client: Socket) {
            client.use { s ->
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                val resp = handler(method, path, headers)
                val out = s.getOutputStream()
                val headerSb = StringBuilder()
                headerSb.append("HTTP/1.1 ${resp.code} ${resp.reason}\r\n")
                headerSb.append("Connection: close\r\n")
                val hasLen = resp.headers.keys.any { it.equals("Content-Length", ignoreCase = true) }
                resp.headers.forEach { (k, v) -> headerSb.append("$k: $v\r\n") }
                if (!hasLen) {
                    headerSb.append("Content-Length: ${resp.body.size}\r\n")
                }
                headerSb.append("\r\n")
                out.write(headerSb.toString().toByteArray(Charsets.ISO_8859_1))
                if (method != "HEAD" && resp.body.isNotEmpty()) {
                    out.write(resp.body)
                }
                out.flush()
            }
        }
    }
}
