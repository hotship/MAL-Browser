package com.shixu.minibrowser.backup

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Versioned, independently authenticated records keep memory bounded on both Android and JVM. */
internal object ArchiveEncryption {
    private val magic = byteArrayOf(77, 65, 76, 70, 85, 76, 76, 49) // MALFULL1
    private const val chunkBytes = 128 * 1024
    private const val tagBytes = 16

    fun writer(output: OutputStream, password: CharArray): OutputStream {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val sink = DataOutputStream(output)
        val key = deriveKey(password, salt)
        sink.write(magic)
        sink.write(salt)
        return EncryptingStream(sink, key)
    }

    fun reader(input: InputStream, password: CharArray): InputStream {
        val source = DataInputStream(input)
        val header = ByteArray(magic.size).also(source::readFully)
        check(header.contentEquals(magic)) { "不支持的完整备份格式" }
        val salt = ByteArray(16).also(source::readFully)
        return DecryptingStream(source, deriveKey(password, salt))
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    private class Records(private val key: SecretKey) {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var index = 0L

        fun convert(mode: Int, size: Int, data: ByteArray, count: Int): ByteArray {
            val nonce = ByteBuffer.allocate(12).putLong(index++).putInt(size).array()
            cipher.init(mode, key, GCMParameterSpec(tagBytes * 8, nonce))
            return cipher.doFinal(data, 0, count)
        }
    }

    private class EncryptingStream(private val sink: DataOutputStream, key: SecretKey) : OutputStream() {
        private val records = Records(key)
        private val buffer = ByteArray(chunkBytes)
        private var used = 0
        private var closed = false

        override fun write(value: Int) {
            buffer[used++] = value.toByte()
            if (used == buffer.size) writeRecord()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var start = offset
            var remaining = length
            while (remaining > 0) {
                val count = minOf(buffer.size - used, remaining)
                bytes.copyInto(buffer, used, start, start + count)
                start += count
                used += count
                remaining -= count
                if (used == buffer.size) writeRecord()
            }
        }

        private fun writeRecord() {
            sink.writeInt(used)
            sink.write(records.convert(Cipher.ENCRYPT_MODE, used, buffer, used))
            used = 0
        }

        override fun close() {
            if (closed) return
            closed = true
            sink.use {
                if (used > 0) writeRecord()
                writeRecord()
            }
        }
    }

    private class DecryptingStream(private val source: DataInputStream, key: SecretKey) : InputStream() {
        private val records = Records(key)
        private val encoded = ByteArray(chunkBytes + tagBytes)
        private var buffer = ByteArray(0)
        private var offset = 0
        private var ended = false

        private fun ensureData(): Boolean {
            if (offset < buffer.size) return true
            if (ended) return false
            val length = source.readInt()
            check(length in 0..chunkBytes) { "备份文件的数据块无效" }
            source.readFully(encoded, 0, length + tagBytes)
            buffer = records.convert(Cipher.DECRYPT_MODE, length, encoded, length + tagBytes)
            offset = 0
            if (length == 0) {
                check(source.read() == -1) { "备份文件末尾包含额外数据" }
                ended = true
            }
            return !ended
        }

        override fun read(): Int = if (ensureData()) buffer[offset++].toInt() and 255 else -1

        override fun read(bytes: ByteArray, start: Int, length: Int): Int {
            if (length == 0) return 0
            if (!ensureData()) return -1
            val count = minOf(length, buffer.size - offset)
            buffer.copyInto(bytes, start, offset, offset + count)
            offset += count
            return count
        }

        override fun close() = source.close()
    }
}
