package com.example.nordplayer.render

import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import com.example.nordplayer.HdrBitstreamInfo
import com.example.nordplayer.extractHdrInfoFromHevcInitData

enum class ColorTransferType(val shaderCode: Int) {
    SDR(0),
    PQ(1),
    HLG(2)
}

enum class ColorMatrixType(val shaderCode: Int) {
    BT709(0),
    BT601(1),
    BT2020(2)
}

data class HdrColorMetadata(
    val transfer: ColorTransferType = ColorTransferType.SDR,
    val matrix: ColorMatrixType = ColorMatrixType.BT709,
    val fullRange: Boolean = false,
    val sourcePeakNits: Float = 1000.0f,
    val isHdr: Boolean = false,
    val resolvedTransferCode: Int = MediaFormat.COLOR_TRANSFER_SDR_VIDEO, // 3=SDR, 6=PQ, 7=HLG (never -1)
    val resolvedPrimariesCode: Int = MediaFormat.COLOR_STANDARD_BT709,     // 1=BT709, 2/4=BT601, 6=BT2020 (never -1)
    val label: String = "SDR",
    val summary: String = "SDR"
) {
    companion object {
        val DEFAULT_SDR = HdrColorMetadata()

        fun from(
            format: Format?,
            mediaFormat: MediaFormat? = null,
            bitstreamHint: HdrBitstreamInfo? = null,
            detectedTag: String? = null
        ): HdrColorMetadata {
            val cInfo = format?.colorInfo
            val cTransfer = cInfo?.colorTransfer ?: Format.NO_VALUE
            val cSpace = cInfo?.colorSpace ?: Format.NO_VALUE
            val cRange = cInfo?.colorRange ?: Format.NO_VALUE

            val mfTransfer = if (mediaFormat?.containsKey(MediaFormat.KEY_COLOR_TRANSFER) == true) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else -1
            val mfStandard = if (mediaFormat?.containsKey(MediaFormat.KEY_COLOR_STANDARD) == true) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            } else -1
            val mfRange = if (mediaFormat?.containsKey(MediaFormat.KEY_COLOR_RANGE) == true) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE)
            } else -1

            val hevcInfo = bitstreamHint ?: format?.initializationData?.takeIf { it.isNotEmpty() }
                ?.let { extractHdrInfoFromHevcInitData(it) }

            val isDvMime = format?.sampleMimeType.equals("video/dolby-vision", ignoreCase = true)
            val explicitSdr = cTransfer == C.COLOR_TRANSFER_SDR ||
                cTransfer == C.COLOR_TRANSFER_GAMMA_2_2 ||
                mfTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO

            // Prefer codec outputFormat / Format.colorInfo HDR tags first, then bitstream SEI / DV fallback — never leave -1
            val transfer = when {
                cTransfer == C.COLOR_TRANSFER_ST2084 || mfTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> ColorTransferType.PQ
                cTransfer == C.COLOR_TRANSFER_HLG || mfTransfer == MediaFormat.COLOR_TRANSFER_HLG -> ColorTransferType.HLG
                hevcInfo?.type == "HLG" || detectedTag == "HLG" -> ColorTransferType.HLG
                hevcInfo?.type == "HDR10" || detectedTag == "HDR10" || detectedTag == "Dolby Vision" || (isDvMime && !explicitSdr) -> ColorTransferType.PQ
                explicitSdr -> ColorTransferType.SDR
                else -> ColorTransferType.SDR
            }

            val isHdr = transfer != ColorTransferType.SDR
            val matrix = when {
                cSpace == C.COLOR_SPACE_BT2020 || mfStandard == MediaFormat.COLOR_STANDARD_BT2020 -> ColorMatrixType.BT2020
                isHdr -> ColorMatrixType.BT2020
                cSpace == C.COLOR_SPACE_BT601 || mfStandard == MediaFormat.COLOR_STANDARD_BT601_PAL || mfStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC -> ColorMatrixType.BT601
                else -> ColorMatrixType.BT709
            }

            val resolvedTransferCode = when (transfer) {
                ColorTransferType.PQ -> MediaFormat.COLOR_TRANSFER_ST2084 // 6
                ColorTransferType.HLG -> MediaFormat.COLOR_TRANSFER_HLG   // 7
                ColorTransferType.SDR -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO // 3
            }
            val resolvedPrimariesCode = when (matrix) {
                ColorMatrixType.BT2020 -> MediaFormat.COLOR_STANDARD_BT2020 // 6
                ColorMatrixType.BT601 -> MediaFormat.COLOR_STANDARD_BT601_NTSC // 4
                ColorMatrixType.BT709 -> MediaFormat.COLOR_STANDARD_BT709 // 1
            }

            val fullRange = cRange == C.COLOR_RANGE_FULL || mfRange == MediaFormat.COLOR_RANGE_FULL

            val peakNits = when {
                transfer == ColorTransferType.HLG -> 1000.0f
                hevcInfo != null && hevcInfo.maxNits in 200..10000 -> hevcInfo.maxNits.toFloat()
                else -> parseStaticMaxNits(cInfo?.hdrStaticInfo) ?: 1000.0f
            }

            val lbl = when {
                transfer == ColorTransferType.HLG -> "HLG"
                detectedTag == "Dolby Vision" || (isDvMime && isHdr) -> "Dolby Vision"
                transfer == ColorTransferType.PQ -> "HDR10"
                else -> "SDR"
            }

            return HdrColorMetadata(
                transfer = transfer,
                matrix = matrix,
                fullRange = fullRange,
                sourcePeakNits = peakNits,
                isHdr = isHdr,
                resolvedTransferCode = resolvedTransferCode,
                resolvedPrimariesCode = resolvedPrimariesCode,
                label = lbl,
                summary = if (isHdr) "$lbl (t=$resolvedTransferCode p=$resolvedPrimariesCode, ${peakNits.toInt()} nits${if (fullRange) ", Full" else ", Ltd"})" else "SDR (t=$resolvedTransferCode p=$resolvedPrimariesCode)"
            )
        }

        private fun parseStaticMaxNits(bytes: ByteArray?): Float? {
            if (bytes == null || bytes.size < 25) return null
            val maxLum = (bytes[17].toInt() and 0xFF) or ((bytes[18].toInt() and 0xFF) shl 8)
            val maxCll = (bytes[21].toInt() and 0xFF) or ((bytes[22].toInt() and 0xFF) shl 8)
            return when {
                maxCll in 200..10000 -> maxCll.toFloat()
                maxLum in 200..10000 -> maxLum.toFloat()
                else -> null
            }
        }
    }
}
