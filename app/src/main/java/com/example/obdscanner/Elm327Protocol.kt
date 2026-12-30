package com.example.obdscanner

/** Pure ELM327/SAE J1979 response decoding; independent of Android and transport. */
object Elm327Protocol {
    data class PidValue(val value: Double, val unit: String)

    fun compactHex(response: String, command: String? = null): String {
        val expected = command?.filter { it.isLetterOrDigit() }?.uppercase()
        return response.lineSequence()
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("SEARCHING") || it.startsWith("BUS INIT") }
            .filterNot { expected != null && it.filter(Char::isLetterOrDigit) == expected }
            .filterNot { line -> listOf("NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "STOPPED", "?").any { line.startsWith(it) } }
            .joinToString("") { line -> line.filter { it in '0'..'9' || it in 'A'..'F' } }
    }

    fun decodePid(response: String, pid: Int): PidValue? {
        val hex = compactHex(response)
        if (hex.length < 6 || hex.length % 2 != 0) return null
        val bytes = hex.chunked(2).mapNotNull { it.toIntOrNull(16) }
        if (bytes.size < 3 || bytes[0] != 0x41 || bytes[1] != pid) return null
        val a = bytes[2]
        val b = bytes.getOrNull(3) ?: 0
        val c = bytes.getOrNull(4) ?: 0
        val d = bytes.getOrNull(5) ?: 0
        val word = (a shl 8) or b
        return when (pid) {
            0x04, 0x11, 0x2F -> PidValue(a * 100.0 / 255.0, "%")
            0x05, 0x0F, 0x46 -> PidValue((a - 40).toDouble(), "°C")
            0x06, 0x07, 0x08, 0x09 -> PidValue((a - 128) * 100.0 / 128.0, "%")
            0x0A -> PidValue(a * 3.0, "kPa")
            0x0B, 0x33 -> PidValue(a.toDouble(), "kPa")
            0x0C -> if (bytes.size >= 4) PidValue(word / 4.0, "RPM") else null
            0x0D -> PidValue(a.toDouble(), "km/h")
            0x0E -> PidValue(a / 2.0 - 64.0, "°")
            0x10 -> if (bytes.size >= 4) PidValue(word / 100.0, "g/s") else null
            0x1F -> if (bytes.size >= 4) PidValue(word.toDouble(), "s") else null
            0x21 -> if (bytes.size >= 4) PidValue(word.toDouble(), "km") else null
            0x22 -> if (bytes.size >= 4) PidValue(word * 0.079, "kPa") else null
            0x23 -> if (bytes.size >= 4) PidValue(word * 10.0, "kPa") else null
            0x2C, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x52, 0x5B ->
                PidValue(a * 100.0 / 255.0, "%")
            0x33 -> PidValue(a.toDouble(), "kPa")
            0x3C, 0x3D, 0x3E, 0x3F -> if (bytes.size >= 4) PidValue(word / 10.0 - 40.0, "°C") else null
            0x42 -> if (bytes.size >= 4) PidValue(word / 1000.0, "V") else null
            0x43 -> if (bytes.size >= 4) PidValue(word * 100.0 / 65535.0, "%") else null
            0x44 -> if (bytes.size >= 4) PidValue(word / 32768.0, "ratio") else null
            0x45 -> PidValue(a * 100.0 / 255.0, "%")
            0x4D, 0x4E -> if (bytes.size >= 4) PidValue(word.toDouble(), "min") else null
            0x50 -> if (bytes.size >= 4) PidValue(word.toDouble(), "g/s") else null
            0x5C -> PidValue((a - 40).toDouble(), "°C")
            0x5D -> if (bytes.size >= 4) PidValue(word / 128.0 - 210.0, "°") else null
            0x5E -> if (bytes.size >= 4) PidValue(word * 0.05, "L/h") else null
            else -> null
        }
    }

    fun supportedPids(response: String, basePid: Int = 0x00): Set<Int> {
        val hex = compactHex(response)
        val expectedPrefix = "41" + basePid.toString(16).uppercase().padStart(2, '0')
        if (!hex.startsWith(expectedPrefix) || hex.length < 12 || hex.length % 2 != 0) return emptySet()
        val bytes = hex.chunked(2).drop(2).take(4).mapNotNull { it.toIntOrNull(16) }
        if (bytes.size != 4) return emptySet()
        return buildSet {
            bytes.forEachIndexed { byteIndex, value ->
                for (bit in 0..7) {
                    if (value and (1 shl (7 - bit)) != 0) add(basePid + byteIndex * 8 + bit + 1)
                }
            }
        }
    }

    fun decodeVin(response: String): String? {
        val frames = response.lineSequence()
            .map { compactHex(it) }
            .filter { it.startsWith("4902") && it.length >= 8 && it.length % 2 == 0 }
        val bytes = frames.flatMap { frame ->
            frame.chunked(2).drop(3).mapNotNull { it.toIntOrNull(16) }
        }
        val vin = bytes.mapNotNull { value ->
            value.toChar().takeIf { it in '0'..'9' || it in 'A'..'Z' }
        }.joinToString("").take(17)
        return vin.takeIf { it.length == 17 }
    }

    data class Readiness(
        val milOn: Boolean,
        val storedDtcCount: Int,
        val rawMonitorBytes: List<Int>
    )

    fun decodeReadiness(response: String): Readiness? {
        val hex = compactHex(response)
        if (!hex.startsWith("4101") || hex.length < 12 || hex.length % 2 != 0) return null
        val bytes = hex.chunked(2).drop(2).take(4).mapNotNull { it.toIntOrNull(16) }
        if (bytes.size != 4) return null
        return Readiness(
            milOn = (bytes[0] and 0x80) != 0,
            storedDtcCount = bytes[0] and 0x7F,
            rawMonitorBytes = bytes.drop(1)
        )
    }

    /** Positive response to OBD service 04 is 0x44; negative response is 7F 04 NRC. */
    fun isClearCodesAccepted(response: String): Boolean {
        val hex = compactHex(response)
        if (hex.startsWith("7F04")) return false
        return hex == "44" || hex.startsWith("44")
    }

    fun negativeResponseCode(response: String, service: Int): Int? {
        val hex = compactHex(response)
        if (hex.length < 6 || hex.substring(0, 4) != "7F" + service.toString(16).uppercase().padStart(2, '0')) return null
        return hex.substring(4, 6).toIntOrNull(16)
    }

    fun decodeTroubleCodes(response: String, positiveService: Int = 0x43): List<String> {
        val hex = compactHex(response)
        val prefix = positiveService.toString(16).uppercase().padStart(2, '0')
        if (!hex.startsWith(prefix) || hex.length < 4 || hex.length % 4 != 2) return emptyList()
        val type = charArrayOf('P', 'C', 'B', 'U')
        return hex.drop(2).chunked(4).filter { it.length == 4 }.mapNotNull { pair ->
            val first = pair.substring(0, 2).toIntOrNull(16) ?: return@mapNotNull null
            val second = pair.substring(2, 4).toIntOrNull(16) ?: return@mapNotNull null
            if (first == 0 && second == 0) return@mapNotNull null
            // DTC digit two and the final byte are hexadecimal nibbles.
            "${type[(first shr 6) and 0x03]}${(first shr 4) and 0x03}${(first and 0x0F).toString(16).uppercase()}${second.toString(16).uppercase().padStart(2, '0')}"
        }
    }
}
