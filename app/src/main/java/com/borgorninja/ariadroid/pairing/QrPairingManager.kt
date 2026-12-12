package com.borgorninja.ariadroid.pairing

import android.graphics.Bitmap
import android.graphics.Color
import com.borgorninja.ariadroid.model.PairingInfo
import com.borgorninja.ariadroid.model.ProtocolConstants
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object QrPairingManager {
    private val hex32Regex = Regex("^[0-9a-fA-F]{32}$")

    fun buildPairingUri(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_HTTP_PORT,
        token: String,
        name: String = "AriaDroid",
        v: Int = ProtocolConstants.PROTOCOL_VERSION,
    ): String {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty()) { "host must not be empty" }
        require(port in 1..65535) { "port must be between 1 and 65535" }
        require(hex32Regex.matches(token)) { "token must be a 32-character hex string" }
        require(v == ProtocolConstants.PROTOCOL_VERSION) { "unsupported protocol version: $v" }

        val cleanName = name.trim().ifEmpty { "AriaDroid" }
        val encHost = URLEncoder.encode(cleanHost, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val encName = URLEncoder.encode(cleanName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return "ariashare://pair?host=$encHost&port=$port&token=${token.lowercase()}&name=$encName&v=$v"
    }

    fun parsePairingUri(rawUri: String): PairingInfo {
        val uri = URI(rawUri.trim())
        require(uri.scheme == "ariashare" && uri.host == "pair") {
            "invalid pairing URI scheme or host"
        }
        val query = uri.rawQuery ?: throw IllegalArgumentException("missing query string")
        val params = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            params[k] = v
        }

        val host = params["host"]?.trim().orEmpty()
        require(host.isNotEmpty()) { "missing required parameter: host" }

        val port = params["port"]?.toIntOrNull()
            ?: throw IllegalArgumentException("missing or invalid port")
        require(port in 1..65535) { "port out of range" }

        val token = params["token"]?.trim()?.lowercase().orEmpty()
        require(hex32Regex.matches(token)) { "token must be 32 hex chars" }

        val version = params["v"]?.toIntOrNull()
            ?: throw IllegalArgumentException("missing or invalid protocol version")
        require(version == ProtocolConstants.PROTOCOL_VERSION) {
            "unsupported protocol version: $version"
        }

        val name = params["name"]?.trim().orEmpty().ifEmpty { host }
        return PairingInfo(host = host, port = port, token = token, name = name, v = version)
    }

    fun generateQrBitmap(uri: String, sizePx: Int = 512): Bitmap {
        val matrix = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    fun decodeQrFromYuv(
        yuvData: ByteArray,
        width: Int,
        height: Int,
    ): String? {
        return try {
            val source = PlanarYUVLuminanceSource(
                yuvData,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            MultiFormatReader().decode(bitmap).text
        } catch (_: Exception) {
            null
        }
    }
}
