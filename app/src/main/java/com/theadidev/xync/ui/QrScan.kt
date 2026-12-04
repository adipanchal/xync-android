package com.theadidev.xync.ui

import android.content.Context
import android.util.Log
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.theadidev.xync.connection.QrPairing

/** What came of a scan. */
sealed interface QrScanResult {
    data class Code(val pairing: QrPairing) : QrScanResult
    data class Problem(val message: String) : QrScanResult
    /** The scanner is being downloaded by Google Play services (first use only). */
    data object Preparing : QrScanResult
    data object Cancelled : QrScanResult
}

/**
 * Scans the Mac's pairing QR code with Google's code scanner (§4.12). Google Play services shows the
 * camera itself, so Xync needs no camera permission and never sees the picture, only the text.
 */
object QrScan {
    private const val TAG = "XyncQr"

    fun start(ctx: Context, done: (QrScanResult) -> Unit) {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        val scanner = GmsBarcodeScanning.getClient(ctx, options)
        scanner.startScan()
            .addOnSuccessListener { b ->
                val code = b.rawValue?.let(QrPairing::parse)
                done(
                    if (code != null) QrScanResult.Code(code)
                    else QrScanResult.Problem("That's not a Xync code. On your Mac, click \"Connect a phone\" and scan the code it shows."),
                )
            }
            .addOnCanceledListener { done(QrScanResult.Cancelled) }
            .addOnFailureListener { e ->
                Log.w(TAG, "scan failed", e)
                if (e is MlKitException && e.errorCode == MlKitException.UNAVAILABLE) {
                    done(QrScanResult.Preparing)
                    install(ctx, scanner) { ok ->
                        if (ok) start(ctx, done)
                        else done(QrScanResult.Problem("The scanner couldn't be downloaded. Check your internet connection, or pick your Mac from the list below."))
                    }
                } else {
                    done(QrScanResult.Problem("The scanner didn't open. Pick your Mac from the list below instead."))
                }
            }
    }

    /** Ask Google Play services for the scanner module; [done] once it's there or it failed. */
    private fun install(ctx: Context, api: com.google.android.gms.common.api.OptionalModuleApi, done: (Boolean) -> Unit) {
        val client = ModuleInstall.getClient(ctx)
        var finished = false
        lateinit var listener: InstallStatusListener
        listener = InstallStatusListener { update ->
            val state = update.installState
            val ok = state == ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED
            if (!finished && (ok || state == ModuleInstallStatusUpdate.InstallState.STATE_FAILED ||
                    state == ModuleInstallStatusUpdate.InstallState.STATE_CANCELED)) {
                finished = true
                client.unregisterListener(listener)
                done(ok)
            }
        }
        client.installModules(ModuleInstallRequest.newBuilder().addApi(api).setListener(listener).build())
            .addOnSuccessListener { r ->
                if (r.areModulesAlreadyInstalled() && !finished) {
                    finished = true
                    client.unregisterListener(listener)
                    done(true)
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "scanner install failed", e)
                if (!finished) { finished = true; done(false) }
            }
    }
}
