package com.smartmanager.installments.core.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

const val BACKUP_V2_VERSION = 2

/**
 * Portable recovery key: 160 random bits written as 8 groups of 4 base32 characters. It is shown to the owner ONCE and is
 * the only way to open a backup on another phone. It is never sent to any server.
 */
object RecoveryKey {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun generate(rnd: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(20).also(rnd::nextBytes)
        val sb = StringBuilder()
        var buffer = 0; var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF); bits += 8
            while (bits >= 5) { sb.append(ALPHABET[(buffer shr (bits - 5)) and 31]); bits -= 5 }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return sb.toString().chunked(4).joinToString("-")
    }

    /** Upper-cases and drops separators/spaces so a key typed or pasted in any common layout is accepted. */
    fun normalize(input: String): String = input.uppercase().filter { it in ALPHABET }
    fun isWellFormed(input: String): Boolean = normalize(input).length == 32
}

/**
 * Backup format v2 (always encrypted):
 *
 *   file    = "SMIBK2\n" + headerJson + "\n" + ciphertext
 *   payload = gzip({"tables":{...}}) encrypted with a random 256-bit data key (AES-256-GCM, fresh 96-bit nonce, header as AAD)
 *   wrap    = data key encrypted (AES-256-GCM) with a key derived from the recovery key / passphrase (PBKDF2-HMAC-SHA256)
 *
 * The header (version, schema, product, timestamp, counts) is readable without a key so the app can show backup details
 * before asking for the key; tampering with it makes decryption fail. ciphertextSha256 detects truncation/corruption
 * without needing the key. No silent unencrypted fallback exists: there is no code path producing a v2 file without a secret.
 */
object BackupV2 {
    private val MAGIC = "SMIBK2\n".toByteArray(Charsets.US_ASCII)
    private const val ITERATIONS = 120_000 // secret is either a 160-bit random key or a user passphrase
    private val json = Json { ignoreUnknownKeys = true }

    fun isV2(file: ByteArray): Boolean = file.size > MAGIC.size && MAGIC.indices.all { file[it] == MAGIC[it] }

    fun encode(
        tables: Map<String, JsonElement>,
        appVersion: String,
        dbSchemaVersion: Int,
        createdAtEpochMs: Long,
        productId: String,
        secret: String,
    ): ByteArray {
        val s = prepSecret(secret)
        val rnd = SecureRandom()
        val plain = json.encodeToString(JsonElement.serializer(), JsonObject(mapOf("tables" to JsonObject(tables)))).toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(plain) } }.toByteArray()
        val dataKey = ByteArray(32).also(rnd::nextBytes)
        val iv = ByteArray(12).also(rnd::nextBytes)
        val wrapSalt = ByteArray(16).also(rnd::nextBytes)
        val wrapIv = ByteArray(12).also(rnd::nextBytes)
        val b64 = Base64.getEncoder()
        val counts = tables.mapValues { (_, v) -> JsonPrimitive((v as? JsonArray)?.size ?: 0) }

        val wrapped = gcm(Cipher.ENCRYPT_MODE, kek(s, wrapSalt, ITERATIONS), wrapIv, "smi-wrap".toByteArray(), dataKey)
        val base = linkedMapOf<String, JsonElement>(
            "format" to JsonPrimitive(BACKUP_FORMAT),
            "formatVersion" to JsonPrimitive(BACKUP_V2_VERSION),
            "createdAt" to JsonPrimitive(createdAtEpochMs),
            "appVersion" to JsonPrimitive(appVersion),
            "dbSchemaVersion" to JsonPrimitive(dbSchemaVersion),
            "productId" to JsonPrimitive(productId),
            "tableCounts" to JsonObject(counts),
            "cipher" to JsonPrimitive("AES-256-GCM"),
            "compression" to JsonPrimitive("gzip"),
            "iv" to JsonPrimitive(b64.encodeToString(iv)),
            "wrap" to JsonObject(
                mapOf(
                    "kdf" to JsonPrimitive("PBKDF2-HMAC-SHA256"), "iterations" to JsonPrimitive(ITERATIONS),
                    "salt" to JsonPrimitive(b64.encodeToString(wrapSalt)), "iv" to JsonPrimitive(b64.encodeToString(wrapIv)),
                    "key" to JsonPrimitive(b64.encodeToString(wrapped)),
                ),
            ),
        )
        val ct = gcm(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"), iv, aad(base), gz)
        base["ciphertextSha256"] = JsonPrimitive(sha256Hex(ct))
        val headerLine = json.encodeToString(JsonElement.serializer(), JsonObject(base))
        check('\n' !in headerLine)
        return MAGIC + headerLine.toByteArray(Charsets.UTF_8) + byteArrayOf('\n'.code.toByte()) + ct
    }

    private class Parts(val header: JsonObject, val ciphertext: ByteArray)

    private fun split(file: ByteArray): Parts {
        if (!isV2(file)) throw BackupException(BackupError.NOT_A_BACKUP)
        var nl = -1
        for (i in MAGIC.size until file.size) if (file[i] == '\n'.code.toByte()) { nl = i; break }
        if (nl < 0) throw BackupException(BackupError.CORRUPT)
        val header = try {
            json.parseToJsonElement(String(file, MAGIC.size, nl - MAGIC.size, Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            throw BackupException(BackupError.CORRUPT)
        }
        if (header["format"]?.jsonPrimitive?.contentOrNull != BACKUP_FORMAT) throw BackupException(BackupError.NOT_A_BACKUP)
        return Parts(header, file.copyOfRange(nl + 1, file.size))
    }

    /** Validates structure, version and ciphertext checksum. Needs no key. */
    fun inspect(file: ByteArray, maxSupportedVersion: Int = BACKUP_V2_VERSION): BackupHeader {
        val p = split(file)
        val version = p.header["formatVersion"]?.jsonPrimitive?.intOrNull ?: throw BackupException(BackupError.CORRUPT)
        if (version > maxSupportedVersion || version < 2) throw BackupException(BackupError.UNSUPPORTED_VERSION)
        val expected = p.header["ciphertextSha256"]?.jsonPrimitive?.contentOrNull ?: throw BackupException(BackupError.CORRUPT)
        if (!sha256Hex(p.ciphertext).equals(expected, ignoreCase = true)) throw BackupException(BackupError.INTEGRITY_FAILED)
        return BackupHeader(
            formatVersion = version,
            createdAtEpochMs = p.header["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            appVersion = p.header["appVersion"]?.jsonPrimitive?.contentOrNull ?: "?",
            dbSchemaVersion = p.header["dbSchemaVersion"]?.jsonPrimitive?.intOrNull ?: 0,
            encrypted = true,
            tableCounts = (p.header["tableCounts"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 } ?: emptyMap(),
            productId = p.header["productId"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }

    fun decode(file: ByteArray, secret: String?): DecodedBackup {
        val header = inspect(file)
        if (secret.isNullOrBlank()) throw BackupException(BackupError.PASSPHRASE_REQUIRED)
        val p = split(file)
        val s = prepSecret(secret)
        val b64 = Base64.getDecoder()
        val plain = try {
            val wrap = p.header.getValue("wrap").jsonObject
            val dataKey = gcm(
                Cipher.DECRYPT_MODE,
                kek(s, b64.decode(wrap.getValue("salt").jsonPrimitive.content), wrap.getValue("iterations").jsonPrimitive.intOrNull ?: throw BackupException(BackupError.CORRUPT)),
                b64.decode(wrap.getValue("iv").jsonPrimitive.content), "smi-wrap".toByteArray(), b64.decode(wrap.getValue("key").jsonPrimitive.content),
            )
            val withoutHash = p.header.filterKeys { it != "ciphertextSha256" }
            gcm(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, "AES"), b64.decode(p.header.getValue("iv").jsonPrimitive.content), aad(withoutHash), p.ciphertext)
        } catch (e: java.security.GeneralSecurityException) {
            throw BackupException(BackupError.WRONG_PASSPHRASE)
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException(BackupError.CORRUPT)
        }
        val tables = try {
            val raw = GZIPInputStream(plain.inputStream()).use { it.readBytes() }
            json.parseToJsonElement(String(raw, Charsets.UTF_8)).jsonObject.getValue("tables").jsonObject.toMap()
        } catch (e: Exception) {
            throw BackupException(BackupError.CORRUPT)
        }
        return DecodedBackup(header, tables)
    }

    /** A recovery key is normalised; anything else is treated as a passphrase verbatim. */
    private fun prepSecret(secret: String): String {
        require(secret.isNotBlank()) { "a backup secret is required" }
        return if (RecoveryKey.isWellFormed(secret) && secret.all { it.isLetterOrDigit() || it == '-' || it == ' ' }) RecoveryKey.normalize(secret) else secret
    }

    private fun kek(secret: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(f.generateSecret(PBEKeySpec(secret.toCharArray(), salt, iterations, 256)).encoded, "AES")
    }

    private fun gcm(mode: Int, key: SecretKeySpec, iv: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, key, GCMParameterSpec(128, iv))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    private fun aad(header: Map<String, JsonElement>): ByteArray =
        json.encodeToString(JsonElement.serializer(), JsonObject(header.toSortedMap())).toByteArray(Charsets.UTF_8)

    fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
