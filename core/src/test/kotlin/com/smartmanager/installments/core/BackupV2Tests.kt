package com.smartmanager.installments.core

import com.smartmanager.installments.core.backup.*
import kotlinx.serialization.json.*
import kotlin.test.*

class BackupV2Tests {
    private val tables: Map<String, JsonElement> = mapOf(
        "customers" to buildJsonArray { add(buildJsonObject { put("id", "c1"); put("fullName", "عميل تجريبي Élodie") }) },
        "payments" to buildJsonArray { add(buildJsonObject { put("id", "p1"); put("amountMinor", 200000) }) },
    )

    @Test fun recoveryKeyShapeAndNormalisation() {
        val k = RecoveryKey.generate()
        assertEquals(39, k.length) // 32 chars + 7 dashes
        assertTrue(RecoveryKey.isWellFormed(k))
        assertEquals(RecoveryKey.normalize(k), RecoveryKey.normalize(k.lowercase().replace("-", " ")))
        assertNotEquals(k, RecoveryKey.generate())
        assertFalse(RecoveryKey.isWellFormed("too-short"))
    }

    @Test fun roundTripWithRecoveryKeyAnyLayout() {
        val key = RecoveryKey.generate()
        val bytes = BackupV2.encode(tables, "1.0", 1, 123L, "smi.installments", key)
        assertTrue(BackupV2.isV2(bytes))
        val h = BackupV2.inspect(bytes)
        assertEquals(2, h.formatVersion); assertTrue(h.encrypted); assertEquals("smi.installments", h.productId); assertEquals(1, h.tableCounts["customers"])
        assertEquals(tables, BackupV2.decode(bytes, key).tables)
        assertEquals(tables, BackupV2.decode(bytes, key.lowercase().replace("-", "")).tables)
    }

    @Test fun passphraseWorksToo() {
        val bytes = BackupV2.encode(tables, "1.0", 1, 1L, "p", "correct horse battery")
        assertEquals(tables, BackupV2.decode(bytes, "correct horse battery").tables)
    }

    @Test fun nothingReadableAndFreshNonces() {
        val key = RecoveryKey.generate()
        val a = BackupV2.encode(tables, "1.0", 1, 1L, "p", key)
        val b = BackupV2.encode(tables, "1.0", 1, 1L, "p", key)
        assertFalse(a.contentEquals(b))
        assertFalse(a.toString(Charsets.ISO_8859_1).contains("Élodie"))
        assertFalse(a.toString(Charsets.ISO_8859_1).contains("customers\":[{"))
    }

    @Test fun wrongOrMissingKey() {
        val bytes = BackupV2.encode(tables, "1.0", 1, 1L, "p", RecoveryKey.generate())
        assertEquals(BackupError.WRONG_PASSPHRASE, assertFailsWith<BackupException> { BackupV2.decode(bytes, RecoveryKey.generate()) }.error)
        assertEquals(BackupError.PASSPHRASE_REQUIRED, assertFailsWith<BackupException> { BackupV2.decode(bytes, null) }.error)
        assertFailsWith<IllegalArgumentException> { BackupV2.encode(tables, "1.0", 1, 1L, "p", "") }
    }

    @Test fun tamperingAndTruncationDetected() {
        val key = RecoveryKey.generate()
        val bytes = BackupV2.encode(tables, "1.0", 1, 1L, "p", key)
        val flipped = bytes.copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 1).toByte() }
        assertEquals(BackupError.INTEGRITY_FAILED, assertFailsWith<BackupException> { BackupV2.inspect(flipped) }.error)
        assertEquals(BackupError.INTEGRITY_FAILED, assertFailsWith<BackupException> { BackupV2.inspect(bytes.copyOf(bytes.size - 10)) }.error)
        // Header edit (e.g. claiming another schema version) breaks authentication even though the checksum is recomputed.
        val text = bytes.toString(Charsets.ISO_8859_1)
        val forged = text.replace("\"dbSchemaVersion\":1", "\"dbSchemaVersion\":9").toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<BackupException> { BackupV2.decode(forged, key) }
        assertEquals(BackupError.NOT_A_BACKUP, assertFailsWith<BackupException> { BackupV2.inspect("hello world".toByteArray()) }.error)
    }

    @Test fun v1AndV2AreDistinguishable() {
        val v1 = BackupCodec.encode(tables, "1.0", 1, 1L)
        assertFalse(BackupV2.isV2(v1))
        assertEquals(tables, BackupCodec.decode(v1).tables)
        assertEquals(BackupError.NOT_A_BACKUP, assertFailsWith<BackupException> { BackupCodec.inspect(BackupV2.encode(tables, "1", 1, 1, "p", "secret secret")) }.error)
    }
}
