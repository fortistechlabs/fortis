package com.fortis.wallet.lock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The backup a user keeps outside the app: everything another program needs, and nothing that can spend. */
class LockBackupTest {
    private val details = LockDetails(
        address = "bc1qlockaddress", scriptPubkeyHex = "0020aa", witnessScriptHex = "04803f7a67b17521", pubkeyHex = "02" + "ab".repeat(32),
        fingerprint = "deadbeef", path = "m/84'/0'/0'/0/7",
        descriptor = "wsh(and_v(v:after(1900000000),pk([deadbeef/84h/0h/0h/0/7]02" + "ab".repeat(32) + ")))#abcd1234",
    )
    private val rec = LockRecord(
        id = "x", walletId = "w", chain = "btc", seed = "deadbeef", index = 7, locktimeSec = 1_900_000_000L,
        amountSat = 50_000, txid = "cd".repeat(32), vout = 1, funded = true, fundingHex = "0200signedtx", createdAt = 1,
    )

    @Test
    fun theTextHasEverythingAnotherProgramNeeds() {
        val t = lockBackupText(rec, details)
        for (needed in listOf(
            details.descriptor, details.address, details.path, details.fingerprint, details.pubkeyHex,
            details.witnessScriptHex, "${rec.txid}:${rec.vout}", "1900000000", "2030-03-17T17:46:40Z", "50000", "BTC",
        )) assertTrue("missing: $needed", needed in t)
        assertTrue("says how to get the coins out without Fortis", "nLockTime" in t && "median" in t)
        assertTrue("says the seed phrase is not in it", "seed phrase" in t)
    }

    @Test
    fun theJsonInItIsMachineReadable() {
        val t = lockBackupText(rec, details)
        val json = JSONObject(t.substring(t.indexOf('{')))
        assertEquals("fortis-timelock-v1", json.getString("format"))
        assertEquals("btc", json.getString("chain"))
        assertEquals(1_900_000_000L, json.getLong("unlock_time"))
        assertEquals(50_000L, json.getLong("amount_sat"))
        assertEquals(details.descriptor, json.getString("descriptor"))
        assertEquals("${rec.txid}", json.getJSONObject("funding").getString("txid"))
        assertEquals(1, json.getJSONObject("funding").getInt("vout"))
        assertEquals("m/84'/0'/0'/0/7", json.getJSONObject("key").getString("path"))
    }

    @Test
    fun nothingThatCanSpendOrIsPendingLeaksIn() {
        val t = lockBackupText(rec.copy(fundingHex = "0200signedtx", unlockHex = "0200unlocktx"), details)
        assertFalse("0200signedtx" in t)
        assertFalse("0200unlocktx" in t)
    }

    @Test
    fun anXbtLockSaysItIsOnTheOtherChain() {
        val t = lockBackupText(rec.copy(chain = "xbt"), details)
        assertTrue("XBT" in t && "SIGHASH_UNIFIED" in t)
    }
}
