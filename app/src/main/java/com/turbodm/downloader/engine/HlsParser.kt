package com.turbodm.downloader.engine

import java.net.URI
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val resolution: String? = null,
    val label: String
)

data class HlsKey(
    val method: String,
    val uri: String? = null,
    val ivHex: String? = null
)

data class HlsMediaSegment(
    val index: Int,
    val sequenceNumber: Long,
    val url: String,
    val durationSec: Double,
    val key: HlsKey? = null,
    val byteRangeStart: Long? = null,
    val byteRangeEnd: Long? = null, // inclusive
    val initMapUrl: String? = null
)

sealed class HlsPlaylist {
    data class Master(val variants: List<HlsVariant>) : HlsPlaylist()
    data class Media(
        val segments: List<HlsMediaSegment>,
        val initMapUrl: String? = null,
        val mediaSequenceStart: Long = 0L,
        val isEncryptedUnsupported: Boolean = false
    ) : HlsPlaylist()
}

object HlsParser {

    fun parse(content: String, baseUrl: String): HlsPlaylist {
        val lines = content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (lines.any { it.startsWith("#EXT-X-STREAM-INF:") }) {
            return parseMaster(lines, baseUrl)
        }
        return parseMedia(lines, baseUrl)
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): HlsPlaylist.Master {
        val variants = mutableListOf<HlsVariant>()
        var pendingAttrs: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingAttrs = parseAttributes(line.substringAfter(":"))
            } else if (!line.startsWith("#") && pendingAttrs != null) {
                val attrs = pendingAttrs
                val url = resolveUrl(baseUrl, line)
                val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val resolution = attrs["RESOLUTION"]
                val name = attrs["NAME"]
                val label = buildString {
                    if (!resolution.isNullOrBlank()) {
                        val height = resolution.substringAfter('x', "")
                        append(if (height.isNotBlank()) "${height}p" else resolution)
                    } else if (!name.isNullOrBlank()) {
                        append(name)
                    } else {
                        append("Stream")
                    }
                    if (bandwidth > 0L) {
                        val kbps = bandwidth / 1000L
                        if (kbps >= 1000L) {
                            append(String.format(" (%.1f Mbps)", kbps / 1000.0))
                        } else {
                            append(" (${kbps} kbps)")
                        }
                    }
                }
                variants.add(
                    HlsVariant(
                        url = url,
                        bandwidth = bandwidth,
                        resolution = resolution,
                        label = label
                    )
                )
                pendingAttrs = null
            }
        }

        return HlsPlaylist.Master(
            variants = variants.distinctBy { it.url }.sortedByDescending { it.bandwidth }
        )
    }

    private fun parseMedia(lines: List<String>, baseUrl: String): HlsPlaylist.Media {
        val segments = mutableListOf<HlsMediaSegment>()
        var seqStart = 0L
        var seqOffset = 0L
        var pendingDuration = 0.0
        var hasExtInf = false
        var currentKey: HlsKey? = null
        var firstInitMapUrl: String? = null
        var currentInitMapUrl: String? = null
        var unsupportedEncryption = false
        var pendingByteRange: Pair<Long, Long?>? = null // length to explicit startOffset
        val lastByteRangeEndByUrl = mutableMapOf<String, Long>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    seqStart = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(":"))
                    attrs["URI"]?.let {
                        val resolved = resolveUrl(baseUrl, it)
                        if (firstInitMapUrl == null) firstInitMapUrl = resolved
                        currentInitMapUrl = resolved
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(":"))
                    val method = attrs["METHOD"]?.uppercase() ?: "NONE"
                    if (method == "NONE") {
                        currentKey = null
                    } else if (method == "AES-128") {
                        val keyUri = attrs["URI"]?.let { resolveUrl(baseUrl, it) }
                        currentKey = HlsKey(
                            method = method,
                            uri = keyUri,
                            ivHex = attrs["IV"]
                        )
                    } else {
                        unsupportedEncryption = true
                        currentKey = HlsKey(method = method)
                    }
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val raw = line.substringAfter(":").trim()
                    val length = raw.substringBefore('@').toLongOrNull()
                    val explicitOffset = if (raw.contains('@')) raw.substringAfter('@').toLongOrNull() else null
                    if (length != null && length > 0L) {
                        pendingByteRange = length to explicitOffset
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    val durStr = line.substringAfter(":").substringBefore(',').trim()
                    pendingDuration = durStr.toDoubleOrNull() ?: 0.0
                    hasExtInf = true
                }
                !line.startsWith("#") && hasExtInf -> {
                    val segUrl = resolveUrl(baseUrl, line)
                    var brStart: Long? = null
                    var brEnd: Long? = null
                    val br = pendingByteRange
                    if (br != null) {
                        val start = br.second ?: lastByteRangeEndByUrl[segUrl]?.plus(1L) ?: 0L
                        val end = start + br.first - 1L
                        brStart = start
                        brEnd = end
                        lastByteRangeEndByUrl[segUrl] = end
                    }
                    segments.add(
                        HlsMediaSegment(
                            index = segments.size,
                            sequenceNumber = seqStart + seqOffset,
                            url = segUrl,
                            durationSec = pendingDuration,
                            key = currentKey,
                            byteRangeStart = brStart,
                            byteRangeEnd = brEnd,
                            initMapUrl = currentInitMapUrl
                        )
                    )
                    seqOffset++
                    pendingDuration = 0.0
                    pendingByteRange = null
                    hasExtInf = false
                }
            }
        }

        return HlsPlaylist.Media(
            segments = segments,
            initMapUrl = firstInitMapUrl,
            mediaSequenceStart = seqStart,
            isEncryptedUnsupported = unsupportedEncryption
        )
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val trimmed = relativeOrAbsolute.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        return try {
            URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Exception) {
            trimmed
        }
    }

    fun parseAttributes(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val regex = Regex("([A-Za-z0-9-]+)=(\"([^\"]*)\"|[^,]*)")
        regex.findAll(raw).forEach { match ->
            val key = match.groupValues[1].uppercase()
            val quoted = match.groupValues[3]
            val full = match.groupValues[2]
            result[key] = if (full.startsWith("\"")) quoted else full.trim()
        }
        return result
    }

    fun decryptAes128(
        data: ByteArray,
        keyBytes: ByteArray,
        ivHex: String?,
        sequenceNumber: Long
    ): ByteArray {
        val iv = if (!ivHex.isNullOrBlank()) {
            hexToBytes16(ivHex)
        } else {
            ByteBuffer.allocate(16)
                .putLong(0L)
                .putLong(sequenceNumber)
                .array()
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            IvParameterSpec(iv)
        )
        return cipher.doFinal(data)
    }

    private fun hexToBytes16(rawHex: String): ByteArray {
        val clean = rawHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
        return ByteArray(16) { idx ->
            clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }
}

/**
 * Pure Kotlin container/packet sanitizer for downloaded HLS segments:
 * - Detects fragmented MP4 (`ftyp`/`styp`/`moof`/`moov`/`sidx`/`mdat`) so we never alter fMP4 data.
 * - Rejects non-media HTML/JSON/XML/`#EXTM3U` error responses returned with HTTP 200.
 * - Strips fake leading image/padding headers prepended before MPEG-TS `0x47` sync packets
 *   (verifying repeating 188-byte sync spacing so valid bytes are never clipped).
 */
object HlsSegmentSanitizer {
    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47
    private val MP4_BOX_TYPES = setOf("ftyp", "styp", "moof", "moov", "sidx", "mdat", "free")

    fun isMp4BoxStart(data: ByteArray): Boolean {
        if (data.size < 8) return false
        val boxType = String(data, 4, 4, Charsets.US_ASCII)
        return boxType in MP4_BOX_TYPES
    }

    fun isNonMediaErrorBody(data: ByteArray): Boolean {
        if (data.isEmpty()) return true
        if (data[0] == TS_SYNC_BYTE || isMp4BoxStart(data)) return false
        if (data.size > 64 * 1024) return false
        val sampleLen = minOf(data.size, 256)
        val head = String(data, 0, sampleLen, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase()
        return head.startsWith("<!doctype html") ||
            head.startsWith("<html") ||
            head.startsWith("<?xml") ||
            head.startsWith("#extm3u") ||
            (head.startsWith("{") && head.contains("error"))
    }

    fun findTsSyncOffset(data: ByteArray, maxScanBytes: Int = 4096): Int {
        if (data.isEmpty()) return -1
        if (data.size == 1 && data[0] == TS_SYNC_BYTE) return 0
        val limit = minOf(maxScanBytes, data.size - 1)
        for (i in 0..limit) {
            if (data[i] != TS_SYNC_BYTE) continue
            val hasSecond = i + TS_PACKET_SIZE < data.size && data[i + TS_PACKET_SIZE] == TS_SYNC_BYTE
            val hasThird = i + TS_PACKET_SIZE * 2 < data.size && data[i + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
            when {
                i + TS_PACKET_SIZE * 2 < data.size -> if (hasSecond && hasThird) return i
                i + TS_PACKET_SIZE < data.size -> if (hasSecond) return i
                i == 0 -> return 0
            }
        }
        return -1
    }

    fun stripNonTsPrefix(data: ByteArray): ByteArray {
        if (data.isEmpty() || data[0] == TS_SYNC_BYTE || isMp4BoxStart(data)) return data
        val offset = findTsSyncOffset(data)
        return if (offset > 0) data.copyOfRange(offset, data.size) else data
    }
}
