package com.fortis.wallet.lock

import uniffi.wallet_ffi.Wallet

/** [LockCrypto] over the native library: the keys never leave it; this only moves strings and numbers. */
class FfiLockCrypto(private val wallet: Wallet, private val network: String) : LockCrypto {
    override fun spec(chain: String, index: Int, locktime: Long, amountSat: Long): LockSpec {
        val pk = wallet.lockPubkey(chain, ACCOUNT, index.toUInt())
        val i = uniffi.wallet_ffi.lockInfo(chain, network, pk, locktime.toUInt(), amountSat.toULong())
        return LockSpec(i.address, i.scriptPubkeyHex, i.markerHex)
    }

    override fun signUnlock(
        chain: String, index: Int, locktime: Long, amountSat: Long, txid: String, vout: Int, toAddress: String, feeSat: Long,
    ): String = wallet.signUnlock(
        chain, ACCOUNT, index.toUInt(), locktime.toUInt(), amountSat.toULong(), txid, vout.toUInt(), toAddress, feeSat.toULong(),
    )

    override fun txid(hex: String): String = uniffi.wallet_ffi.txidOf(hex)

    override fun outputIndex(txHex: String, spkHex: String): Int? = uniffi.wallet_ffi.txOutputIndex(txHex, spkHex)?.toInt()

    override fun findLocks(chain: String, txHex: String): List<FoundLock> =
        wallet.findLocks(chain, ACCOUNT, txHex, GAP).map { FoundLock(it.index.toInt(), it.vout.toInt(), it.locktime.toLong(), it.amountSat.toLong()) }

    override fun details(chain: String, index: Int, locktime: Long, amountSat: Long): LockDetails {
        val d = wallet.lockDetails(chain, ACCOUNT, index.toUInt(), locktime.toUInt(), amountSat.toULong())
        return LockDetails(d.address, d.scriptPubkeyHex, d.witnessScriptHex, d.pubkeyHex, d.fingerprint, d.path, d.descriptor)
    }

    private companion object {
        val ACCOUNT = 0u
        /** How many lock keys a restore tries per transaction. */
        val GAP = 20u
    }
}
