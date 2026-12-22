package dev.clipsync

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pairing over the relay, with no shared network.
 *
 * The Mac invents a 32-byte room key and a short code, then posts the key
 * sealed under a key derived from the code. The code alone never carries the
 * key: what travels is ciphertext, and the room the key lands in is a hash of
 * the code, so a guesser has to find the room before guessing the code. Both
 * ends keep only the 32-byte key afterwards, which is what the relay sees as a
 * room id and never as a secret.
 */
object Pair {
    private const val ROOM_LABEL = "clipsync-pair|"
    private const val KEY_LABEL = "clipsync-pair-key|"

    fun normalize(code: String): String =
        code.trim().uppercase().replace(" ", "").replace("-", "")

    fun roomFor(code: String): String =
        "pair-" + hex(Cloud.sha256((ROOM_LABEL + normalize(code)).toByteArray(Charsets.UTF_8))).substring(0, 24)

    fun keyFor(code: String): ByteArray =
        Cloud.sha256((KEY_LABEL + normalize(code)).toByteArray(Charsets.UTF_8))

    fun hex(bytes: ByteArray): String {
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) builder.append(String.format("%02x", byte))
        return builder.toString()
    }

    fun unhex(text: String): ByteArray? {
        val clean = text.trim()
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val high = Character.digit(clean[i * 2], 16)
            val low = Character.digit(clean[i * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    fun seal(key: ByteArray, room: String, text: String): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        cipher.updateAAD(room.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(nonce + sealed, Base64.NO_WRAP)
    }

    fun unseal(key: ByteArray, room: String, blob: String): String? {
        return try {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            if (raw.size < 13) return null
            val nonce = raw.copyOfRange(0, 12)
            val sealed = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("ChaCha20-Poly1305")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            cipher.updateAAD(room.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** Collect the room key the Mac posted under [code], then acknowledge it. */
    fun claim(
        baseUrl: String,
        code: String,
        seconds: Int = 75,
        onNote: (String) -> Unit = {}
    ): ByteArray? {
        val base = baseUrl.trim().trimEnd('/')
        val room = roomFor(code)
        val pairKey = keyFor(code)
        var since = 0
        val deadline = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            val body: JSONObject? = try {
                getJson("$base/recv?room=$room&since=$since&wait=4")
            } catch (e: Exception) {
                onNote("relay: " + (e.message ?: e.javaClass.simpleName))
                null
            }
            if (body == null) {
                try {
                    Thread.sleep(2000)
                } catch (interrupted: InterruptedException) {
                    return null
                }
                continue
            }
            val messages = body.optJSONArray("messages")
            if (messages != null) {
                for (i in 0 until messages.length()) {
                    val message = messages.getJSONObject(i)
                    val seq = message.optInt("seq", 0)
                    if (seq > since) since = seq
                    if (message.optString("n") != "pair-key") continue
                    val text = unseal(pairKey, room, message.optString("c")) ?: continue
                    val key = unhex(text) ?: continue
                    if (key.size != 32) continue
                    try {
                        postJson(
                            "$base/send?room=$room",
                            JSONObject()
                                .put("n", "ack")
                                .put("c", seal(pairKey, room, "claimed"))
                                .put("ts", System.currentTimeMillis() / 1000.0)
                                .toString()
                        )
                    } catch (e: Exception) {
                        // the key is what matters; the Mac gives up on its own timeout
                    }
                    return key
                }
            }
        }
        return null
    }

    private fun getJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", "clipsync-pair")
        return try {
            val reader = BufferedReader(InputStreamReader(connection.inputStream))
            JSONObject(reader.use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun postJson(url: String, body: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("User-Agent", "clipsync-pair")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return try {
            val reader = BufferedReader(InputStreamReader(connection.inputStream))
            JSONObject(reader.use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }
}
