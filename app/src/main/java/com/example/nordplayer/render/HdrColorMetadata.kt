package com.example.nordplayer.render

import android.content.Context
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import com.example.nordplayer.HdrBitstreamInfo
import com.example.nordplayer.extractHdrInfoFromHevcInitData

enum class OutputMode(val key: Int, val label: String) {
    AUTO(0, "Auto"),
    NATIVE_HDR(1, "Native HDR"),
    CUSTOM_SDR(2, "Custom SDR");

    companion object {
        fun fromKey(k: Int): OutputMode = entries.firstOrNull { it.key == k } ?: AUTO
    }
}

enum class BitDepthMode(val key: Int, val label: String) {
    AUTO(0, "Auto"),
    TEN_BIT(1, "10-bit"),
    EIGHT_BIT(2, "8-bit");

    companion object {
        fun fromKey(k: Int): BitDepthMode = entries.firstOrNull { it.key == k } ?: AUTO
    }
}

enum class QualityPreset(val key: Int, val label: String) {
    LOW(0, "Low"),
    MEDIUM(1, "Medium"),
    HIGH(2, "High");

    companion object {
        fun fromKey(k: Int): QualityPreset = entries.firstOrNull { it.key == k } ?: MEDIUM
    }
}

enum class ToneMapLook(val key: Int, val label: String, val fallBias: Float, val satBoost: Float, val contrast: Float) {
    NATURAL(0, "Natural", -0.04f, 0.96f, 0.98f),
    BALANCED(1, "Balanced", 0.00f, 1.04f, 1.02f),
    PUNCHY(2, "Punchy", 0.07f, 1.12f, 1.06f);

    companion object {
        fun fromKey(k: Int): ToneMapLook = entries.firstOrNull { it.key == k } ?: BALANCED
    }
}

data class MadvrSettings(
    val outputMode: OutputMode = OutputMode.AUTO,
    val bitDepthMode: BitDepthMode = BitDepthMode.AUTO,
    val qualityPreset: QualityPreset = QualityPreset.MEDIUM,
    val toneMapLook: ToneMapLook = ToneMapLook.BALANCED,
    val targetPeakNits: Int = 200
) {
    companion object {
        private const val PREFS = "player_ui"
        private const val K_OUTPUT = "madvr_output_mode"
        private const val K_BIT = "madvr_bit_depth"
        private const val K_QUALITY = "madvr_quality"
        private const val K_LOOK = "madvr_look"
        private const val K_NITS = "madvr_target_nits"

        fun load(context: Context): MadvrSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return MadvrSettings(
                outputMode = OutputMode.fromKey(p.getInt(K_OUTPUT, 0)),
                bitDepthMode = BitDepthMode.fromKey(p.getInt(K_BIT, 0)),
                qualityPreset = QualityPreset.fromKey(p.getInt(K_QUALITY, 1)),
                toneMapLook = ToneMapLook.fromKey(p.getInt(K_LOOK, 1)),
                targetPeakNits = p.getInt(K_NITS, 200).coerceIn(100, 400)
            )
        }

        fun save(context: Context, s: MadvrSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(K_OUTPUT, s.outputMode.key)
                .putInt(K_BIT, s.bitDepthMode.key)
                .putInt(K_QUALITY, s.qualityPreset.key)
                .putInt(K_LOOK, s.toneMapLook.key)
                .putInt(K_NITS, s.targetPeakNits.coerceIn(100, 400))
                .apply()
        }
    }
}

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

            val explicitSdr = cTransfer == C.COLOR_TRANSFER_SDR ||
                cTransfer == C.COLOR_TRANSFER_GAMMA_2_2 ||
                mfTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO

            val transfer = when {
                cTransfer == C.COLOR_TRANSFER_ST2084 || mfTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> ColorTransferType.PQ
                cTransfer == C.COLOR_TRANSFER_HLG || mfTransfer == MediaFormat.COLOR_TRANSFER_HLG -> ColorTransferType.HLG
                explicitSdr -> ColorTransferType.SDR
                hevcInfo?.type == "HLG" || detectedTag == "HLG" -> ColorTransferType.HLG
                hevcInfo?.type == "HDR10" || detectedTag == "HDR10" || detectedTag == "Dolby Vision" -> ColorTransferType.PQ
                else -> ColorTransferType.SDR
            }

            val isHdr = transfer != ColorTransferType.SDR
            val matrix = when {
                cSpace == C.COLOR_SPACE_BT2020 || mfStandard == MediaFormat.COLOR_STANDARD_BT2020 -> ColorMatrixType.BT2020
                cSpace == C.COLOR_SPACE_BT601 || mfStandard == MediaFormat.COLOR_STANDARD_BT601_PAL || mfStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC -> ColorMatrixType.BT601
                isHdr -> ColorMatrixType.BT2020
                else -> ColorMatrixType.BT709
            }

            val fullRange = cRange == C.COLOR_RANGE_FULL || mfRange == MediaFormat.COLOR_RANGE_FULL

            val peakNits = when {
                transfer == ColorTransferType.HLG -> 1000.0f
                hevcInfo != null && hevcInfo.maxNits in 200..10000 -> hevcInfo.maxNits.toFloat()
                else -> parseStaticMaxNits(cInfo?.hdrStaticInfo) ?: 1000.0f
            }

            val lbl = when {
                transfer == ColorTransferType.HLG -> "HLG"
                detectedTag == "Dolby Vision" -> "Dolby Vision"
                transfer == ColorTransferType.PQ -> "HDR10"
                else -> "SDR"
            }

            return HdrColorMetadata(
                transfer = transfer,
                matrix = matrix,
                fullRange = fullRange,
                sourcePeakNits = peakNits,
                isHdr = isHdr,
                label = lbl,
                summary = if (isHdr) "$lbl (${matrix.name}, ${peakNits.toInt()} nits${if (fullRange) ", Full" else ", Ltd"})" else "SDR (${matrix.name})"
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
