package com.fortis.wallet.hw

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import java.io.Closeable
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import uniffi.wallet_ffi.BitBoxException
import uniffi.wallet_ffi.BitBoxUsb

/** BitBox02 and BitBox02 Nova. */
private const val VENDOR_ID = 0x03eb
private const val PRODUCT_ID = 0x2403

private const val REPORT = 64
private const val READ_SLICE_MS = 500
private const val WRITE_TIMEOUT_MS = 2_000
private const val ACTION_PERMISSION = "com.fortis.wallet.USB_PERMISSION"

/** Wait for one HID report. No overall timeout: the user may be confirming on the device. */
internal fun readReport(transfer: (ByteArray) -> Int, alive: () -> Boolean): ByteArray {
    val buf = ByteArray(REPORT)
    while (alive()) {
        val n = transfer(buf)
        if (n == REPORT) return buf
        if (n > 0) throw BitBoxException.Connection("short USB report ($n bytes)")
    }
    throw BitBoxException.Connection("disconnected")
}

/** Pick the BitBox02 HWW HID interface: interface 0 (Multi also exposes U2F on interface 1). */
internal fun <T> pickHidInterface(interfaces: List<T>, isHid: (T) -> Boolean, id: (T) -> Int): T? {
    val hids = interfaces.filter(isHid)
    return hids.firstOrNull { id(it) == 0 } ?: hids.firstOrNull()
}

/** The raw USB HID link the Rust side talks through. Blocking: use off the main thread. */
class BitBoxUsbLink internal constructor(
    context: Context,
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val intf: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
    private val connection: UsbDeviceConnection,
    private val onCode: (String?) -> Unit,
    private val onAddress: (String) -> Unit,
) : BitBoxUsb, Closeable {
    // Pairing keys for the encrypted channel to the device; backups are off for this app.
    private val prefs = context.getSharedPreferences("bitbox", Context.MODE_PRIVATE)
    private val io = Any()
    @Volatile private var closed = false
    private var released = false

    private fun alive() = !closed && device.deviceName in manager.deviceList

    private fun transfer(endpoint: UsbEndpoint, buf: ByteArray, timeout: Int): Int = synchronized(io) {
        if (closed) -1 else connection.bulkTransfer(endpoint, buf, buf.size, timeout)
    }

    override fun write(report: ByteArray) {
        if (transfer(output, report, WRITE_TIMEOUT_MS) != report.size) {
            throw BitBoxException.Connection("USB write failed")
        }
    }

    override fun read(): ByteArray = readReport({ transfer(input, it, READ_SLICE_MS) }, ::alive)

    override fun loadPairing(): String? = prefs.getString("pairing", null)

    override fun storePairing(json: String) {
        prefs.edit().putString("pairing", json).apply()
    }

    override fun showPairingCode(code: String?) = onCode(code)

    override fun showAddress(address: String) = onAddress(address)

    /** Also cancels a call that is waiting on the device. */
    override fun close() {
        closed = true
        synchronized(io) {
            if (released) return
            released = true
            connection.releaseInterface(intf)
            connection.close()
        }
    }
}

/** Find the plugged-in BitBox, ask for USB permission if needed, and open it. */
suspend fun openBitBox(
    context: Context,
    onCode: (String?) -> Unit,
    onAddress: (String) -> Unit,
): BitBoxUsbLink {
    val app = context.applicationContext
    val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    val device = manager.deviceList.values.firstOrNull { it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID }
        ?: throw BitBoxException.Connection("no BitBox found on USB")
    if (!manager.hasPermission(device) && !requestPermission(app, manager, device)) {
        throw BitBoxException.Connection("USB permission denied")
    }
    val interfaces = (0 until device.interfaceCount).map(device::getInterface)
    val intf = pickHidInterface(interfaces, { it.interfaceClass == UsbConstants.USB_CLASS_HID }, { it.id })
        ?: throw BitBoxException.Connection("no HID interface")
    val endpoints = (0 until intf.endpointCount).map(intf::getEndpoint)
    val input = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
    val output = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
    if (input == null || output == null) throw BitBoxException.Connection("no USB endpoints")
    val connection = manager.openDevice(device) ?: throw BitBoxException.Connection("can't open the USB device")
    if (!connection.claimInterface(intf, true)) {
        connection.close()
        throw BitBoxException.Connection("the USB device is busy")
    }
    return BitBoxUsbLink(app, manager, device, intf, input, output, connection, onCode, onAddress)
}

private suspend fun requestPermission(context: Context, manager: UsbManager, device: UsbDevice): Boolean =
    suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (!cont.isActive) return
                when (intent.action) {
                    ACTION_PERMISSION -> {
                        runCatching { context.unregisterReceiver(this) }
                        if (cont.isActive) cont.resume(manager.hasPermission(device))
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        if (device.deviceName !in manager.deviceList) {
                            runCatching { context.unregisterReceiver(this) }
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        cont.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }
        // Mutable because the system adds the result; explicit (our package) as Android 14 then requires.
        val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
    }
