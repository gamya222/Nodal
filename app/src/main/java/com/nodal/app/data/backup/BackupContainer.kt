package com.nodal.app.data.backup

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Version 1 uses a fixed, authenticated header and a single bounded GCM record. */
internal object BackupContainer {
    const val MAX_PAYLOAD = 16 * 1024 * 1024
    private const val MAGIC = 0x4e4f44414c424b50L // NODALBKP
    private const val VERSION = 1
    const val LEGACY_SCHEMA = 1
    const val DELETION_SCHEMA = 2
    const val CURRENT_SCHEMA = 3
    private const val PBKDF2_SHA256 = 1
    private const val AES_GCM = 1
    private const val ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val HEADER_BYTES = 48
    private val random = SecureRandom()

    internal class Credential(val salt: ByteArray, val key: ByteArray) : AutoCloseable {
        init { require(salt.size == SALT_BYTES && key.size == 32) }
        override fun close() = key.fill(0)
    }

    fun credential(password: CharArray): Credential {
        val salt = randomBytes(SALT_BYTES)
        return Credential(salt, derive(password, salt))
    }

    fun write(output: OutputStream, payload: ByteArray, password: CharArray) =
        credential(password).use { write(output, payload, it) }

    fun write(output: OutputStream, payload: ByteArray, credential: Credential, schema: Int = CURRENT_SCHEMA) {
        require(payload.size in 1..MAX_PAYLOAD && schema in LEGACY_SCHEMA..CURRENT_SCHEMA)
        val salt = credential.salt
        val nonce = randomBytes(NONCE_BYTES)
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .putLong(MAGIC)
            .put(VERSION.toByte())
            .put(schema.toByte())
            .put(PBKDF2_SHA256.toByte())
            .put(AES_GCM.toByte())
            .putInt(ITERATIONS)
            .putInt(payload.size)
            .put(salt)
            .put(nonce)
            .array()
        val ciphertext = crypt(Cipher.ENCRYPT_MODE, payload, credential.key, nonce, header)
        output.write(header)
        output.write(ciphertext)
    }

    data class Payload(val schema: Int, val bytes: ByteArray)

    fun read(input: InputStream, password: CharArray): ByteArray = readPayload(input, password).bytes

    fun readPayload(input: InputStream, password: CharArray): Payload {
        val stream = DataInputStream(input)
        val header = ByteArray(HEADER_BYTES).also(stream::readFully)
        val fields = ByteBuffer.wrap(header)
        require(fields.long == MAGIC) { "Unrecognized backup format." }
        require(fields.get().toInt() == VERSION) { "Unsupported backup version." }
        val schema = fields.get().toInt()
        require(schema in LEGACY_SCHEMA..CURRENT_SCHEMA) { "Unsupported backup schema." }
        require(fields.get().toInt() == PBKDF2_SHA256 && fields.get().toInt() == AES_GCM) {
            "Unsupported backup algorithms."
        }
        require(fields.int == ITERATIONS) { "Unsupported backup KDF parameters." }
        val size = fields.int
        require(size in 1..MAX_PAYLOAD) { "Invalid backup size." }
        val salt = ByteArray(SALT_BYTES).also { fields.get(it) }
        val nonce = ByteArray(NONCE_BYTES).also { fields.get(it) }
        val ciphertext = ByteArray(size + TAG_BYTES).also(stream::readFully)
        require(stream.read() == -1) { "Unexpected data after the backup." }
        return Credential(salt, derive(password, salt)).use {
            Payload(schema, crypt(Cipher.DECRYPT_MODE, ciphertext, it.key, nonce, header))
        }
    }

    private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)

    private fun derive(password: CharArray, salt: ByteArray): ByteArray {
        require(password.size in 1..1024) { "Invalid backup password length." }
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun crypt(mode: Int, input: ByteArray, key: ByteArray, nonce: ByteArray, header: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(header)
        }.doFinal(input)
}
