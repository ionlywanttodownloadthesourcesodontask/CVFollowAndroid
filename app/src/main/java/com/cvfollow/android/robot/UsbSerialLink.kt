package com.cvfollow.android.robot

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

/** A USB serial adapter plugged into the phone. */
data class UsbSerialDeviceInfo(
    val driver: UsbSerialDriver,
    /** e.g. "CP210x · Silicon Labs CP2102 (10c4:ea60)". */
    val label: String,
) {
    val device: UsbDevice get() = driver.device
}

/** Robot link over a USB serial adapter (CH34x, CP210x, FTDI, PL2303, CDC-ACM...). */
class UsbSerialLink private constructor(
    private val port: UsbSerialPort,
    override val name: String,
) : RobotLink {

    override fun write(data: ByteArray) = port.write(data, WRITE_TIMEOUT_MS)

    // usb-serial-for-android allows one reader thread and one writer thread at the same time.
    override fun read(buffer: ByteArray, timeoutMs: Int): Int = port.read(buffer, timeoutMs)

    override fun close() = port.close()

    companion object {
        const val ACTION_USB_PERMISSION = "com.cvfollow.android.USB_PERMISSION"
        private const val WRITE_TIMEOUT_MS = 100

        /** Serial adapters currently attached that a driver recognises. */
        fun list(context: Context): List<UsbSerialDeviceInfo> {
            val manager = context.getSystemService(UsbManager::class.java)
            return UsbSerialProber.getDefaultProber().findAllDrivers(manager).map { d ->
                val dev = d.device
                val kind = d.javaClass.simpleName.removeSuffix("SerialDriver").removeSuffix("Driver")
                val product = listOfNotNull(dev.manufacturerName, dev.productName).joinToString(" ")
                    .ifBlank { dev.deviceName }
                UsbSerialDeviceInfo(d, "$kind · $product (%04x:%04x)".format(dev.vendorId, dev.productId))
            }
        }

        fun hasPermission(context: Context, device: UsbDevice): Boolean =
            context.getSystemService(UsbManager::class.java).hasPermission(device)

        /** Shows Android's "allow access to this USB device" dialog; the answer arrives as a broadcast. */
        fun requestPermission(context: Context, device: UsbDevice) {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE)
            context.getSystemService(UsbManager::class.java).requestPermission(device, pending)
        }

        /** Opens the adapter's first port at [baud], 8N1. Needs permission first. */
        fun open(context: Context, info: UsbSerialDeviceInfo, baud: Int): UsbSerialLink {
            val manager = context.getSystemService(UsbManager::class.java)
            val connection = manager.openDevice(info.device)
                ?: throw IllegalStateException("Couldn't open the USB device (permission missing?)")
            val port = info.driver.ports.first()
            port.open(connection)
            try {
                port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                // Match what pyserial does when the PC script opens the port: assert DTR and RTS.
                // Some USB-CDC firmware ignores data until DTR is set; with both asserted,
                // ESP32-style auto-reset circuits stay out of reset.
                runCatching { port.dtr = true }
                runCatching { port.rts = true }
            } catch (e: Exception) {
                port.close()
                throw e
            }
            return UsbSerialLink(port, info.label)
        }
    }
}
