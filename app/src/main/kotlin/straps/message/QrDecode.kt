package straps.message

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

object QrDecode {
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")

    fun luminance(data: ByteArray, rowStride: Int, width: Int, height: Int): String? =
        decode(PlanarYUVLuminanceSource(data, rowStride, height, 0, 0, width, height, false))

    fun decode(source: LuminanceSource): String? {
        for (candidate in listOf(source, source.invert())) {
            try { return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(candidate)), hints).text } catch (_: NotFoundException) {
            } catch (_: ReaderException) { }
        }
        return null
    }
}
