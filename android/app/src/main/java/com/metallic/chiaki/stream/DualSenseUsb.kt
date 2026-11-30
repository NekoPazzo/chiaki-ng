// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
//
// Rumble del DualSense via USB-C, senza togliere il pad al kernel.
// Usa SET_REPORT sul control endpoint (standard HID): il pad accetta il report e i
// tasti/stick continuano ad arrivare ad Android come gamepad normale.
//
// Layout report 0x02 (da hid-playstation.c del kernel Linux + chiaki-ng desktop):
//   [0]=0x02  [1]=flag0  [2]=flag1  [3]=motore destro  [4]=motore sinistro
//   [11]=modo trigger destro  [12..21]=parametri  [22]=modo trigger sinistro
//   [23..32]=parametri  [39]=flag2
package com.metallic.chiaki.stream

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log

class DualSenseUsb(private val context: Context)
{
	private companion object
	{
		const val TAG = "DualSenseUsb"
		const val ACTION = "com.metallic.chiaki.USB_PERMISSION"
		const val SONY = 0x054C
		const val DUAL_SENSE = 0x0CE6
		const val DUAL_SENSE_EDGE = 0x0DF2
		const val SIZE = 48
	}

	private var connection: UsbDeviceConnection? = null
	private var iface = 0
	private var receiver: BroadcastReceiver? = null
	private var permissionAsked = false
	private var lastTry = 0L

	/** Da chiamare all'inizio dello stream: fa comparire subito la richiesta di permesso USB. */
	fun warmUp()
	{
		tryConnect()
	}

	fun close()
	{
		connection?.close()
		connection = null
		receiver?.let { try { context.unregisterReceiver(it) } catch(e: Exception) { } }
		receiver = null
		permissionAsked = false
	}

	private fun manager(): UsbManager? =
		context.getSystemService(Context.USB_SERVICE) as? UsbManager

	private fun findPad(m: UsbManager): UsbDevice? =
		m.deviceList.values.firstOrNull {
			it.vendorId == SONY && (it.productId == DUAL_SENSE || it.productId == DUAL_SENSE_EDGE)
		}

	private fun tryConnect()
	{
		val m = manager() ?: return
		val device = findPad(m)
		if(device == null)
		{
			Log.i(TAG, "nessun DualSense in USB")
			return
		}
		if(m.hasPermission(device))
		{
			openPad(m, device)
			return
		}
		if(permissionAsked)
			return
		permissionAsked = true
		val r = object: BroadcastReceiver()
		{
			@Suppress("DEPRECATION")
			override fun onReceive(c: Context, i: Intent)
			{
				val dev: UsbDevice? = if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
					i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
				else
					i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
				if(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null)
					openPad(m, dev)
				else
				{
					Log.w(TAG, "permesso USB negato")
					permissionAsked = false
				}
			}
		}
		receiver = r
		val filter = IntentFilter(ACTION)
		if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
			context.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
		else
			context.registerReceiver(r, filter)
		val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
		val pi = PendingIntent.getBroadcast(context, 0,
			Intent(ACTION).setPackage(context.packageName), flags)
		m.requestPermission(device, pi)
		Log.i(TAG, "chiesto permesso USB per il DualSense")
	}

	private fun openPad(m: UsbManager, device: UsbDevice)
	{
		val conn = m.openDevice(device)
		if(conn == null)
		{
			Log.e(TAG, "openDevice() fallita")
			return
		}
		for(i in 0 until device.interfaceCount)
		{
			if(device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID)
			{
				iface = i
				break
			}
		}
		connection = conn
		Log.i(TAG, "DualSense aperto via USB (interfaccia $iface)")
	}

	/** left = motore grande (basse freq.), right = motore piccolo (alte freq.), 0..255. */
	fun setRumble(left: Int, right: Int): Boolean
	{
		if(connection == null)
		{
			val now = SystemClock.elapsedRealtime()
			if(now - lastTry < 3000)
				return false
			lastTry = now
			tryConnect()
			if(connection == null)
				return false
		}
		val l = left.coerceIn(0, 255)
		val r = right.coerceIn(0, 255)
		val rep = ByteArray(SIZE)
		rep[0] = 0x02.toByte()
		rep[1] = 0x02.toByte()       // flag0
		rep[2] = 0x40.toByte()       // flag1
		rep[3] = r.toByte()          // motore destro
		rep[4] = l.toByte()          // motore sinistro
		rep[39] = 0x04.toByte()      // flag2: rumble firmware recenti
		return send(rep)
	}

	private fun send(rep: ByteArray): Boolean
	{
		val conn = connection ?: return false
		return try
		{
			// bmRequestType 0x21 = host->device | classe | interfaccia
			// bRequest 0x09 = SET_REPORT, wValue = (output 0x02 << 8) | report ID 0x02
			val res = conn.controlTransfer(0x21, 0x09, 0x0202, iface, rep, rep.size, 200)
			if(res < 0)
				Log.w(TAG, "SET_REPORT fallita: $res")
			res >= 0
		}
		catch(e: Exception)
		{
			Log.e(TAG, "errore invio report: ${e.message}")
			false
		}
	}
}
