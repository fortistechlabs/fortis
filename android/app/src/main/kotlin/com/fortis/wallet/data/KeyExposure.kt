package com.fortis.wallet.data

/**
 * Public-key exposure, for quantum resistance. A pay-to-key-hash address publishes only a hash of
 * its key; the key itself goes on-chain the first time the address spends. Coins still sitting on
 * an address that has already spent are therefore protected by the elliptic-curve key alone.
 */
data class KeyExposure(val addresses: Int = 0, val sat: Long = 0, val coinKeys: Set<String> = emptySet()) {
    val any: Boolean get() = addresses > 0
}

/** One unspent coin: [key] is `txid:vout` (as `coinKey`), [address] the one of ours it sits on. */
data class FundedCoin(val address: String, val key: String, val sat: Long)

/**
 * [coins]: our unspent coins. Exposed = coins on addresses that appear as the
 * source of a spend ([TxSummary.vin]) in [txs]. A spend still in the mempool counts: the key is
 * already public.
 */
fun keyExposure(txs: Iterable<TxSummary>, coins: List<FundedCoin>): KeyExposure {
    if (coins.isEmpty()) return KeyExposure()
    val funded = coins.mapTo(HashSet()) { it.address }
    val spent = HashSet<String>()
    for (t in txs) for ((addr, _) in t.vin) if (!addr.isNullOrEmpty() && addr in funded) spent += addr
    val hit = coins.filter { it.address in spent && it.sat > 0L }
    return KeyExposure(hit.map { it.address }.toSet().size, hit.sumOf { it.sat }, hit.mapTo(HashSet()) { it.key })
}
