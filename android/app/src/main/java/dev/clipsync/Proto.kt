package dev.clipsync

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Wire format and TLS pinning.
 *
 * Every frame is a 4-byte big-endian length followed by that many bytes of
 * UTF-8 JSON. The daemon on the Mac speaks exactly the same thing.
 */
object Proto {
    const val MAX_FRAME = 2 * 1024 * 1024
    const val PORT = 47823

    fun write(out: DataOutputStream, obj: JSONObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    fun read(input: DataInputStream): JSONObject? {
        val length = try {
            input.readInt()
        } catch (e: Exception) {
            return null
        }
        if (length <= 0 || length > MAX_FRAME) return null
        val buffer = ByteArray(length)
        try {
            input.readFully(buffer)
        } catch (e: Exception) {
            return null
        }
        return try {
            JSONObject(String(buffer, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    fun fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            builder.append(String.format("%02X", byte))
        }
        return builder.toString()
    }

    /**
     * Connect and accept the server certificate only if its fingerprint starts
     * with the pairing code the user typed. That is the whole trust model:
     * no CA, no account, no hostname.
     */
    fun connect(host: String, port: Int, code: String): SSLSocket {
        val wanted = code.trim().uppercase().replace(" ", "")
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
                if (!fingerprint(leaf).startsWith(wanted)) {
                    throw CertificateException("certificate does not match the pairing code")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trust), SecureRandom())
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), 8000)
        raw.tcpNoDelay = true
        val socket = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        socket.soTimeout = 0
        socket.startHandshake()
        return socket
    }
}
