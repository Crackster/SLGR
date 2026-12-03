package io.github.crackster.slgr

import android.annotation.SuppressLint
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AES-CCM (RFC 3610) as encrypted BLE sensors use it. Written out because not every Android version
 * offers it. The messages are a few bytes long, so speed does not matter.
 */
object AesCcm {

    /** Null if the key is wrong or the message was changed. */
    fun decrypt(key: ByteArray, nonce: ByteArray, data: ByteArray, tag: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray? {
        val plain = stream(key, nonce, data)
        val wanted = tag(key, nonce, plain, extra, tag.size)
        var different = 0
        for (i in tag.indices) different = different or (tag[i].toInt() xor wanted[i].toInt())
        return if (different == 0) plain else null
    }

    /** One block at a time is exactly what CCM is made of. */
    @SuppressLint("GetInstance")
    private fun aes(key: ByteArray) = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }

    /** Counter block number [i] */
    private fun counter(nonce: ByteArray, i: Int): ByteArray {
        val block = ByteArray(16)
        block[0] = (14 - nonce.size).toByte()   // number of length bytes, minus 1
        nonce.copyInto(block, 1)
        var rest = i
        for (k in 15 downTo nonce.size + 1) {
            block[k] = rest.toByte()
            rest = rest ushr 8
        }
        return block
    }

    private fun stream(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        val aes = aes(key)
        val out = ByteArray(data.size)
        for (i in data.indices step 16) {
            val mask = aes.doFinal(counter(nonce, i / 16 + 1))
            for (k in i until minOf(i + 16, data.size)) out[k] = (data[k].toInt() xor mask[k - i].toInt()).toByte()
        }
        return out
    }

    private fun tag(key: ByteArray, nonce: ByteArray, plain: ByteArray, extra: ByteArray, size: Int): ByteArray {
        val aes = aes(key)
        val first = counter(nonce, plain.size)
        first[0] = ((if (extra.isEmpty()) 0 else 0x40) or ((size - 2) / 2 shl 3) or (14 - nonce.size)).toByte()
        var x = aes.doFinal(first)
        fun mix(bytes: ByteArray) {
            for (i in bytes.indices step 16) {
                for (k in i until minOf(i + 16, bytes.size)) x[k - i] = (x[k - i].toInt() xor bytes[k].toInt()).toByte()
                x = aes.doFinal(x)
            }
        }
        if (extra.isNotEmpty()) mix(byteArrayOf((extra.size shr 8).toByte(), extra.size.toByte()) + extra)
        mix(plain)
        val mask = aes.doFinal(counter(nonce, 0))
        return ByteArray(size) { (x[it].toInt() xor mask[it].toInt()).toByte() }
    }
}
