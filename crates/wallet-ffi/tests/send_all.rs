//! "Send all" with replay protection: every coin is spent and the data output is carried.

use wallet_ffi::{WalletUtxo, WalletView};

const XPUB: &str = "xpub6BkU445MSEBXbPjD3g2c2ch6mn8yy1SXXQUM7EwjgYiq6Wt1NDwDZ45npqWcV8uQC5oi2gHuVukoCoZZyT4HKq8EpotPMqGqxdZRuapCQ23";

fn coin(view: &WalletView, n: u8, value_sat: u64, confirmations: u32) -> WalletUtxo {
    WalletUtxo {
        txid: format!("{n:02x}").repeat(32),
        vout: 0,
        value_sat,
        script_pubkey_hex: view.address_at(0, n.into()).unwrap().script_pubkey_hex,
        confirmations,
        derivation_index: n.into(),
        is_change: false,
    }
}

#[test]
fn spends_every_confirmed_coin_and_carries_the_data_output() {
    let view = WalletView::new("btc".into(), "mainnet".into(), XPUB.into()).unwrap();
    let coins = vec![
        coin(&view, 1, 500_000, 3),
        coin(&view, 2, 600, 1),
        coin(&view, 3, 90_000, 1),
        coin(&view, 4, 1_000_000, 0), // unconfirmed: left alone
    ];
    let dest = view.address_at(0, 9).unwrap().address;

    let plan = view.plan_sweep_protected(coins, dest, 2, 1, vec![7; 100], None).unwrap();

    assert_eq!(plan.selected.len(), 3);
    assert_eq!(plan.change_sat, None);
    let tx: wallet_core::bitcoin::Transaction = wallet_core::bitcoin::consensus::encode::deserialize_hex(&plan.tx_hex).unwrap();
    assert_eq!(tx.output.len(), 2);
    let data = tx.output.iter().find(|o| o.script_pubkey.is_op_return()).unwrap();
    assert_eq!(data.script_pubkey.len(), 103);
    let paid = tx.output.iter().find(|o| !o.script_pubkey.is_op_return()).unwrap();
    assert_eq!(paid.value.to_sat() + plan.fee_sat, 590_600);
}

#[test]
fn needs_the_data_and_something_to_spend() {
    let view = WalletView::new("btc".into(), "mainnet".into(), XPUB.into()).unwrap();
    let dest = view.address_at(0, 9).unwrap().address;
    let one = vec![coin(&view, 1, 500_000, 3)];
    assert!(view.plan_sweep_protected(one, dest.clone(), 2, 1, vec![], None).is_err());
    let unconfirmed = vec![coin(&view, 1, 500_000, 0)];
    assert!(view.plan_sweep_protected(unconfirmed, dest, 2, 1, vec![7; 100], None).is_err());
}
