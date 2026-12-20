package io.github.pbassill.homeward.pairing

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Test

class QrCodeTest {
    @Test
    fun `the largest pairing code can be read back`() {
        val text = "homeward1:" + "Ab3_-".repeat(160)
        val matrix = qrMatrix(text)
        val scale = 4
        val side = matrix.width * scale
        val pixels = IntArray(side * side) { if (matrix[it % side / scale, it / side / scale]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))
        assertEquals(text, QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true)).text)
    }
}
