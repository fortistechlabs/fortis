package com.fortis.wallet.data

/**
 * Public-key exposure, for quantum resistance. A pay-to-key-hash address publishes only a hash of
 * its key; the key itself goes on-chain the first time the address spends. Coins still sitting on
 * an address that has already spent are therefore protected by the elliptic-curve key alone.
 */
data class KeyExposure(
    val addresses: Int = 0,
    val sat: Long = 0,
    val coinKeys: Set<String> = emptySet(),
    /** Every address seen as the source of a spend (its key is public), funded or not. */
    val spentAddrs: Set<String> = emptySet(),
    /** What each of our addresses still holds. */
    val fundedSat: Map<String, Long> = emptyMap(),
) {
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
    val spent = HashSet<String>()
    for (t in txs) for ((addr, _) in t.vin) if (!addr.isNullOrEmpty()) spent += addr
    val fundedSat = HashMap<String, Long>()
    for (c in coins) fundedSat.merge(c.address, c.sat, Long::plus)
    val hit = coins.filter { it.address in spent && it.sat > 0L }
    return KeyExposure(hit.map { it.address }.toSet().size, hit.sumOf { it.sat }, hit.mapTo(HashSet()) { it.key }, spent, fundedSat)
}

/**
 * The same seed gives the same addresses, and so the same keys, on BTC and XBT. A key revealed by a spend
 * on [other]'s chain is public there and here: coins [own] still holds on such an address are exposed
 * although nothing on this chain ever spent from it. Addresses [own] already counts as exposed are left out.
 */
fun crossExposure(own: KeyExposure, other: KeyExposure): KeyExposure {
    val hit = own.fundedSat.filter { (addr, sat) -> sat > 0L && addr in other.spentAddrs && addr !in own.spentAddrs }
    return KeyExposure(hit.size, hit.values.sum())
}
