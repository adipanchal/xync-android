package com.theadidev.xync.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.theadidev.xync.crypto.DirectionalCipher
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Debug-only: measures per-chunk costs of a file transfer on the device (adb: am start .debug.BenchActivity). */
class BenchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        thread {
            val chunk = ByteArray(256 * 1024) { it.toByte() }
            val key = ByteArray(32) { 7 }
            fun mbps(bytes: Long, ns: Long) = "%.1f MB/s".format(bytes / 1e6 / (ns / 1e9))
            val n = 40
            // warm up + measure BouncyCastle (what the app uses now)
            repeat(2) {
                val c = DirectionalCipher(key); val d = DirectionalCipher(key)
                val t0 = System.nanoTime(); repeat(n) { d.open(c.seal(chunk)) }
                Log.i("XyncBench", "BouncyCastle seal+open: ${mbps(n * chunk.size.toLong() * 2, System.nanoTime() - t0)} (each way)")
            }
            // platform (Conscrypt/BoringSSL) ChaCha20-Poly1305
            runCatching {
                repeat(2) {
                    val k = SecretKeySpec(key, "ChaCha20")
                    val t0 = System.nanoTime()
                    for (i in 0 until n) {
                        val iv = ByteArray(12).also { it[11] = i.toByte() }
                        val e = Cipher.getInstance("ChaCha20-Poly1305").apply { init(Cipher.ENCRYPT_MODE, k, IvParameterSpec(iv)) }.doFinal(chunk)
                        Cipher.getInstance("ChaCha20-Poly1305").apply { init(Cipher.DECRYPT_MODE, k, IvParameterSpec(iv)) }.doFinal(e)
                    }
                    Log.i("XyncBench", "Platform ChaCha20-Poly1305 seal+open: ${mbps(n * chunk.size.toLong() * 2, System.nanoTime() - t0)}")
                }
            }.onFailure { Log.i("XyncBench", "platform cipher unavailable: $it") }
            // disk
            val f = File(cacheDir, "bench.bin")
            val t0 = System.nanoTime()
            f.outputStream().channel.use { ch -> repeat(n) { ch.write(java.nio.ByteBuffer.wrap(chunk)) } }
            Log.i("XyncBench", "app storage write: ${mbps(n * chunk.size.toLong(), System.nanoTime() - t0)}")
            f.delete()
            runOnUiThread { finish() }
        }
    }
}
