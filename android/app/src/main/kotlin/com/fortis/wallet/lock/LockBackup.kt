package com.fortis.wallet.lock

import org.json.JSONObject

/** What another program needs to find and spend a lock (public data only), from the native library. */
data class LockDetails(
    val address: String,
    val scriptPubkeyHex: String,
    val witnessScriptHex: String,
    val pubkeyHex: String,
    val fingerprint: String,
    /** The key's path from the master key, e.g. `m/84'/0'/0'/0/7`. */
    val path: String,
    /** A BIP380 output descriptor, public key only, checksum included. */
    val descriptor: String,
)

/**
 * The text a user keeps outside the app so a lock can be opened with other software. It holds no secret (no seed,
 * no private key, no signed transaction): on its own it can't spend anything, and the seed phrase is kept
 * separately. A readable part for people, then the same facts as JSON for programs.
 */
fun lockBackupText(r: LockRecord, d: LockDetails): String {
    val xbt = r.chain == "xbt"
    val coin = if (xbt) "XBT" else "BTC"
    val unlockUtc = java.time.Instant.ofEpochSecond(r.locktimeSec).toString()
    val json = JSONObject().apply {
        put("format", "fortis-timelock-v1")
        put("chain", r.chain)
        put("amount_sat", r.amountSat)
        put("unlock_time", r.locktimeSec)
        put("unlock_time_utc", unlockUtc)
        put("address", d.address)
        put("script_pubkey_hex", d.scriptPubkeyHex)
        put("witness_script_hex", d.witnessScriptHex)
        put("descriptor", d.descriptor)
        put("funding", JSONObject().put("txid", r.txid).put("vout", r.vout))
        put("key", JSONObject().put("fingerprint", d.fingerprint).put("path", d.path).put("pubkey", d.pubkeyHex))
    }
    return buildString {
        appendLine("FORTIS TIMELOCK BACKUP ($coin)")
        appendLine()
        appendLine("Amount:        ${r.amountSat} sat")
        appendLine("Unlocks:       $unlockUtc (unix time ${r.locktimeSec})")
        appendLine("Lock address:  ${d.address}")
        appendLine("Funding:       ${r.txid}:${r.vout}")
        appendLine("Key:           master fingerprint ${d.fingerprint}, path ${d.path}")
        appendLine("Public key:    ${d.pubkeyHex}")
        appendLine("Descriptor:    ${d.descriptor}")
        appendLine("Script (hex):  ${d.witnessScriptHex}")
        appendLine()
        appendLine("To get the coins back without Fortis:")
        appendLine("1. Wait until the chain's median time past is at least the unlock time above.")
        appendLine("2. The key is your own wallet key at the path above, from your seed phrase (and passphrase, if you use one).")
        appendLine("   Use it in the descriptor in place of the public key: it is a P2WSH output, script")
        appendLine("   <unlock time> OP_CHECKLOCKTIMEVERIFY OP_VERIFY <public key> OP_CHECKSIG.")
        appendLine("3. Spend ${r.txid}:${r.vout} with a transaction whose nLockTime is the unlock time and whose input sequence")
        appendLine("   is below 0xffffffff, with the witness [signature, script]. Send it to any address you own.")
        if (xbt) {
            appendLine("XBT is the BLAKE2b fork: sign with SIGHASH_UNIFIED (flag 0x21); software made only for Bitcoin cannot.")
        }
        appendLine()
        appendLine("This backup has no seed phrase and no private key and cannot spend by itself. Keep your seed phrase safe")
        appendLine("separately. It does show this address and amount, so keep it private.")
        appendLine()
        appendLine(json.toString(2))
    }
}
