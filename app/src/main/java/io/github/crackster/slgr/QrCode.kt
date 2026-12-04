package io.github.crackster.slgr

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Drawing and reading QR codes. */
object QrCode {
    /** Largest text that fits into one code that other phones can still read from the screen. */
    const val MAX_LENGTH = 1200

    /** Black on white, also in the dark theme: cameras need that. */
    fun draw(text: String, pixels: Int): Bitmap {
        // Without CHARACTER_SET the text is ISO-8859-1, and Greek, Cyrillic, Chinese, ... become "?".
        // UTF-8 also writes an ECI mark, which tells readers (also older SLGR versions) how to read it.
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 3,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, pixels, pixels, hints)
        val colors = IntArray(pixels * pixels) { if (matrix.get(it % pixels, it / pixels)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(colors, pixels, pixels, Bitmap.Config.ARGB_8888)
    }

    /** [luminance] = brightness of each pixel (the Y plane of a camera picture). Null if there is no code in it. */
    fun read(luminance: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(luminance, rowStride, height, 0, 0, width, height, false)
        return try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
        } catch (e: NotFoundException) {
            null
        } catch (e: ReaderException) {   // damaged
            null
        }
    }
}
