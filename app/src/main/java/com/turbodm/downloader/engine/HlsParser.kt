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
    val key: HlsKey? = null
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
        var initMapUrl: String? = null
        var unsupportedEncryption = false

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    seqStart = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(":"))
                    attrs["URI"]?.let { initMapUrl = resolveUrl(baseUrl, it) }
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
                line.startsWith("#EXTINF:") -> {
                    val durStr = line.substringAfter(":").substringBefore(',').trim()
                    pendingDuration = durStr.toDoubleOrNull() ?: 0.0
                    hasExtInf = true
                }
                !line.startsWith("#") && hasExtInf -> {
                    val segUrl = resolveUrl(baseUrl, line)
                    segments.add(
                        HlsMediaSegment(
                            index = segments.size,
                            sequenceNumber = seqStart + seqOffset,
                            url = segUrl,
                            durationSec = pendingDuration,
                            key = currentKey
                        )
                    )
                    seqOffset++
                    pendingDuration = 0.0
                    hasExtInf = false
                }
            }
        }

        return HlsPlaylist.Media(
            segments = segments,
            initMapUrl = initMapUrl,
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
        val regex = Regex("([A-Z0-9-]+)=(\"([^\"]*)\"|[^,]*)")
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
