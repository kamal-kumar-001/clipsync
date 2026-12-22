package dev.clipsync

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The cloud half of the protocol: an encrypted room on a relay that only ever
 * holds ciphertext.
 *
 * The 32-byte room key is handed over the already certificate-pinned LAN
 * connection at pairing time, so the six-character pairing code is never used
 * as an internet-wide secret. Room id and message key are both derived from it.
 */
object Cloud {
    private const val ROOM_LABEL = "clipsync-room"
    private const val KEY_LABEL = "clipsync-msg"

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun roomId(key: ByteArray): String {
        val digest = sha256(ROOM_LABEL.toByteArray(Charsets.UTF_8) + key)
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) hex.append(String.format("%02x", byte))
        return hex.substring(0, 32)
    }

    private fun messageKey(key: ByteArray): ByteArray =
        sha256(KEY_LABEL.toByteArray(Charsets.UTF_8) + key)

    fun seal(key: ByteArray, room: String, payload: JSONObject): JSONObject {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(messageKey(key), "ChaCha20"),
            IvParameterSpec(nonce)
        )
        cipher.updateAAD(room.toByteArray(Charsets.UTF_8))
        val plaintext = JSONObject().put("type", "clip").put("payload", payload)
            .toString().toByteArray(Charsets.UTF_8)
        val sealed = cipher.doFinal(plaintext)
        return JSONObject()
            .put("n", Base64.encodeToString(nonce, Base64.NO_WRAP))
            .put("c", Base64.encodeToString(sealed, Base64.NO_WRAP))
    }

    fun unseal(key: ByteArray, room: String, message: JSONObject): JSONObject? {
        return try {
            val nonce = Base64.decode(message.getString("n"), Base64.NO_WRAP)
            val sealed = Base64.decode(message.getString("c"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("ChaCha20-Poly1305")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(messageKey(key), "ChaCha20"),
                IvParameterSpec(nonce)
            )
            cipher.updateAAD(room.toByteArray(Charsets.UTF_8))
            val plaintext = cipher.doFinal(sealed)
            val body = JSONObject(String(plaintext, Charsets.UTF_8))
            val payload = body.optJSONObject("payload")
            if (payload != null) payload
            else body.optString("text").takeIf { it.isNotEmpty() }?.let {
                JSONObject().put("kind", "text").put("text", it)
            }
        } catch (e: Exception) {
            null
        }
    }
}

/** Long-poll against the relay. */
class CloudLink(
    private val baseUrl: String,
    private val key: ByteArray,
    private val startSince: Int = 0,
    private val onClip: (JSONObject) -> Unit,
    private val onOnline: (Boolean) -> Unit,
    private val onLog: (String) -> Unit,
    private val onSeq: (Int) -> Unit = {}
) {
    private val room = Cloud.roomId(key)
    private val seen = ArrayDeque<String>()
    private val sentSeqs = ArrayDeque<Int>()

    @Volatile var online = true
    @Volatile private var stopped = false
    @Volatile private var since = startSince
    @Volatile private var resync = false

    fun start() {
        Thread({ loop() }, "clipsync-cloud").start()
    }

    fun stop() {
        stopped = true
    }

    private fun loop() {
        while (!stopped) {
            try {
                if (resync) since = 0
                val body = get("$baseUrl/recv?room=$room&since=$since&wait=8")
                resync = false
                if (!online) onLog("cloud back online")
                online = true
                onOnline(true)
                val messages = body.optJSONArray("messages")
                if (messages != null) {
                    for (i in 0 until messages.length()) {
                        val message = messages.getJSONObject(i)
                        val seq = message.optInt("seq", 0)
                        if (seq > since) {
                            since = seq
                            onSeq(seq)
                        }
                        if (sentSeqs.contains(seq)) continue
                        val nonce = message.optString("n")
                        if (seen.contains(nonce)) continue
                        seen.addLast(nonce)
                        if (seen.size > 300) seen.removeFirst()
                        val payload = Cloud.unseal(key, room, message)
                        if (payload != null) onClip(payload)
                    }
                }
            } catch (e: Exception) {
                if (online) onLog("cloud offline: " + (e.message ?: e.javaClass.simpleName))
                online = false
                resync = true
                onOnline(false)
                try {
                    Thread.sleep(3000)
                } catch (interrupted: InterruptedException) {
                    return
                }
            }
        }
    }

    fun send(payload: JSONObject): Boolean {
        if (!online) return false
        return try {
            val answer = post("$baseUrl/send?room=$room", Cloud.seal(key, room, payload).toString())
            val seq = answer.optInt("seq", -1)
            if (seq >= 0) {
                sentSeqs.addLast(seq)
                if (sentSeqs.size > 100) sentSeqs.removeFirst()
            }
            true
        } catch (e: Exception) {
            online = false
            onOnline(false)
            onLog("cloud send failed: " + (e.message ?: e.javaClass.simpleName))
            false
        }
    }

    private fun get(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        return try {
            val reader = BufferedReader(InputStreamReader(connection.inputStream))
            JSONObject(reader.use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun post(url: String, body: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.readTimeout = 60000
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return try {
            val reader = BufferedReader(InputStreamReader(connection.inputStream))
            JSONObject(reader.use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }
}
