package com.sergitorralba.nfcemulator.domain.emv

import java.security.SecureRandom
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object EmvConstants {
    // Proximity Payment System Environment
    val PPSE_AID: ByteArray = "2PAY.SYS.DDF01".toByteArray(Charsets.US_ASCII)

    // Standard Payment Scheme AIDs
    val VISA_AID: ByteArray = HexUtil.fromHex("A0000000031010")
    val MASTERCARD_AID: ByteArray = HexUtil.fromHex("A0000000041010")

    // White Label Alliance (WLA) / CPACE / WISE AIDs
    val CPACE_DEBIT_AID: ByteArray = HexUtil.fromHex("A0000008430101")
    val CPACE_CREDIT_AID: ByteArray = HexUtil.fromHex("A0000008430201")
    val WLA_DOMESTIC_AID: ByteArray = HexUtil.fromHex("A0000008580101")

    // Common EMV Status Words
    const val SW_SUCCESS = "9000"
    const val SW_CONDITIONS_NOT_SATISFIED = "6985"
    const val SW_COMMAND_NOT_ALLOWED = "6986"
    const val SW_FILE_NOT_FOUND = "6A82"
    const val SW_WRONG_PARAMETERS_P1P2 = "6A86"
}

object ApduBuilder {

    private val secureRandom = SecureRandom()
    private val dateFormatter = DateTimeFormatter.ofPattern("yyMMdd", Locale.US)
    private val timeFormatter = DateTimeFormatter.ofPattern("HHmmss", Locale.US)

    /**
     * SELECT command (ISO 7816-4)
     * CLA: 00 | INS: A4 | P1: 04 (Select by name) | P2: 00 (First or only occurrence) | Lc | Data | Le: 00
     */
    fun buildSelect(aid: ByteArray): ByteArray {
        require(aid.size in 1..255) { "AID length must be between 1 and 255 bytes" }
        val header = byteArrayOf(0x00.toByte(), 0xA4.toByte(), 0x04.toByte(), 0x00.toByte())
        val lc = aid.size.toByte()
        val le = 0x00.toByte()
        return header + lc + aid + le
    }

    /**
     * GET PROCESSING OPTIONS (GPO) command (EMV Book 3)
     * CLA: 80 | INS: A8 | P1: 00 | P2: 00 | Lc | Data (Tag 83) | Le: 00
     */
    fun buildGpo(pdolData: ByteArray): ByteArray {
        val header = byteArrayOf(0x80.toByte(), 0xA8.toByte(), 0x00.toByte(), 0x00.toByte())
        // Enclose inside Tag 83 with proper BER-TLV length encoding
        val tag83Header = if (pdolData.size < 0x80) {
            byteArrayOf(0x83.toByte(), pdolData.size.toByte())
        } else {
            require(pdolData.size <= 252) { "PDOL data exceeds standard APDU Lc limit" }
            byteArrayOf(0x83.toByte(), 0x81.toByte(), pdolData.size.toByte())
        }
        val body = tag83Header + pdolData
        require(body.size <= 255) { "GPO body exceeds standard APDU Lc limit" }
        val lc = body.size.toByte()
        val le = 0x00.toByte()
        return header + lc + body + le
    }

    /**
     * Builds standard 4-byte TTQ (Terminal Transaction Qualifiers - Tag 9F66, EMV Book C-3)
     * Byte 1:
     *   Bit 8 (0x80): MSD supported (0)
     *   Bit 7 (0x40): RFU (0)
     *   Bit 6 (0x20): qVSDC / Contactless EMV mode supported (1)
     *   Bit 5 (0x10): EMV contact chip supported (1)
     *   Bit 4 (0x08): Offline-only reader (0)
     *   Bit 3 (0x04): Online PIN supported (0)
     *   Bit 2 (0x02): Signature supported (0)
     *   Bit 1 (0x01): ODA for Online Authorizations supported (0)
     * Byte 2:
     *   Bit 8 (0x80): Online cryptogram required (controlled by onlineCryptogramRequired)
     *   Bit 7 (0x40): CVM required (controlled by requireCvm)
     *   Bit 6 (0x20): (Contact Chip) Offline PIN supported (0)
     * Byte 3:
     *   Bit 8 (0x80): Issuer Update Processing supported (0)
     *   Bit 7 (0x40): Consumer Device CVM (CDCVM) supported (1)
     * Byte 4: 00
     */
    fun buildTtq(requireCvm: Boolean = false, onlineCryptogramRequired: Boolean = true): ByteArray {
        val byte1 = (0x20 or 0x10).toByte() // qVSDC / EMV mode + contact chip supported

        var byte2 = 0x00
        if (onlineCryptogramRequired) byte2 = byte2 or 0x80 // Online cryptogram required
        if (requireCvm) byte2 = byte2 or 0x40               // CVM required

        val byte3 = 0x40.toByte() // Consumer Device CVM (CDCVM) supported
        val byte4 = 0x00.toByte()

        return byteArrayOf(byte1, byte2.toByte(), byte3, byte4)
    }

    /**
     * Builds a DOL payload matching the exact (tag, length) list requested by the card
     * (e.g. PDOL from tag 9F38 or CDOL1 from tag 8C).
     */
    fun buildDolData(
        dol: List<Pair<String, Int>>,
        amount: Long = 1000L,
        currencyCodeHex: String = "0840",
        countryCodeHex: String = currencyCodeHex,
        requireCvm: Boolean = false,
        onlineCryptogramRequired: Boolean = true
    ): ByteArray {
        val unpredictableNum = ByteArray(4).also { secureRandom.nextBytes(it) }
        val dateBytes = HexUtil.fromHex(LocalDate.now().format(dateFormatter))
        val timeBytes = HexUtil.fromHex(LocalTime.now().format(timeFormatter))

        val values = mapOf(
            "9F66" to buildTtq(requireCvm = requireCvm, onlineCryptogramRequired = onlineCryptogramRequired),
            "9F02" to amountToBcd6Bytes(amount),
            "9F03" to ByteArray(6) { 0x00 },
            "9F1A" to HexUtil.fromHex(countryCodeHex),
            "95" to ByteArray(5) { 0x00 },
            "5F2A" to HexUtil.fromHex(currencyCodeHex),
            "9A" to dateBytes,
            "9F21" to timeBytes,
            "9C" to byteArrayOf(0x00.toByte()), // Purchase
            "9F37" to unpredictableNum,
            "9F35" to byteArrayOf(0x22.toByte()), // Attended, online & offline capable
            "9F34" to byteArrayOf(0x3F.toByte(), 0x00.toByte(), 0x02.toByte()) // No CVM / successful
        )

        val numericTags = setOf("9F02", "9F03", "9F1A", "5F2A", "9A", "9F21", "9C", "9F35")
        val out = ArrayList<Byte>()
        for ((tag, expectedLen) in dol) {
            if (expectedLen <= 0) continue
            val upperTag = tag.uppercase(Locale.US)
            val sized = if (upperTag == "9F37" && expectedLen != unpredictableNum.size) {
                ByteArray(expectedLen).also { secureRandom.nextBytes(it) }
            } else {
                val raw = values[upperTag]
                val buf = ByteArray(expectedLen)
                if (raw != null) {
                    if (upperTag in numericTags) {
                        // EMV Book 3 §5.4: numeric (n) elements are right-justified, zero-padded on the left
                        if (raw.size >= expectedLen) {
                            raw.copyInto(buf, destinationOffset = 0, startIndex = raw.size - expectedLen, endIndex = raw.size)
                        } else {
                            raw.copyInto(buf, destinationOffset = expectedLen - raw.size, startIndex = 0, endIndex = raw.size)
                        }
                    } else {
                        // EMV Book 3 §5.4: binary (b) / alphanumeric elements are left-justified, zero-padded on the right
                        val copyLen = minOf(raw.size, expectedLen)
                        raw.copyInto(buf, destinationOffset = 0, startIndex = 0, endIndex = copyLen)
                    }
                }
                buf
            }
            for (b in sized) out.add(b)
        }
        return out.toByteArray()
    }

    /**
     * Construct default PDOL data values for GPO when no PDOL is parsed:
     * TTQ (4B) + Amount Authorized (6B) + Amount Other (6B) + Terminal Country Code (2B) +
     * TVR (5B) + Transaction Currency (2B) + Transaction Date (3B) + Transaction Type (1B) + Unpredictable Number (4B)
     */
    fun buildDefaultPdolValues(
        amount: Long = 1000L,
        currencyCodeHex: String = "0840",
        requireCvm: Boolean = false
    ): ByteArray {
        val defaultPdol = listOf(
            "9F66" to 4,
            "9F02" to 6,
            "9F03" to 6,
            "9F1A" to 2,
            "95" to 5,
            "5F2A" to 2,
            "9A" to 3,
            "9C" to 1,
            "9F37" to 4
        )
        return buildDolData(
            dol = defaultPdol,
            amount = amount,
            currencyCodeHex = currencyCodeHex,
            requireCvm = requireCvm
        )
    }

    /**
     * Construct default 29-byte CDOL1 data values for GENERATE AC:
     * Amount Authorized (6B) + Amount Other (6B) + Terminal Country Code (2B) +
     * TVR (5B) + Transaction Currency (2B) + Transaction Date (3B) + Transaction Type (1B) + Unpredictable Number (4B)
     */
    fun buildDefaultCdol1Values(
        amount: Long = 1000L,
        currencyCodeHex: String = "0840"
    ): ByteArray {
        val defaultCdol1 = listOf(
            "9F02" to 6,
            "9F03" to 6,
            "9F1A" to 2,
            "95" to 5,
            "5F2A" to 2,
            "9A" to 3,
            "9C" to 1,
            "9F37" to 4
        )
        return buildDolData(
            dol = defaultCdol1,
            amount = amount,
            currencyCodeHex = currencyCodeHex
        )
    }

    /**
     * READ RECORD command (ISO 7816-4)
     * CLA: 00 | INS: B2 | P1: Record Number | P2: (SFI << 3) | 04 | Le: 00
     */
    fun buildReadRecord(sfi: Int, recordNumber: Int): ByteArray {
        require(sfi in 1..30) { "SFI must be between 1 and 30" }
        require(recordNumber in 1..255) { "Record number must be between 1 and 255" }
        val p2 = (sfi shl 3) or 0x04
        return byteArrayOf(
            0x00.toByte(),
            0xB2.toByte(),
            recordNumber.toByte(),
            p2.toByte(),
            0x00.toByte() // Le
        )
    }

    /**
     * GENERATE AC (Application Cryptogram) command (EMV Book 3)
     * CLA: 80 | INS: AE | P1: Reference Control Parameter | P2: 00 | Lc | Data | Le: 00
     * P1 values:
     *   0x40: Transaction Certificate (TC) - Terminal approves transaction offline
     *   0x80: Authorization Request Cryptogram (ARQC) - Terminal requests online approval
     *   0x00: Application Authentication Cryptogram (AAC) - Terminal declines transaction
     */
    fun buildGenerateAc(
        cryptogramType: Byte = 0x40.toByte(), // 0x40 = TC (Approved)
        cdolData: ByteArray = ByteArray(29) { 0x00 }
    ): ByteArray {
        require(cdolData.size <= 255) { "CDOL data exceeds standard APDU Lc limit" }
        val header = byteArrayOf(0x80.toByte(), 0xAE.toByte(), cryptogramType, 0x00.toByte())
        val lc = cdolData.size.toByte()
        val le = 0x00.toByte()
        return header + lc + cdolData + le
    }

    private fun amountToBcd6Bytes(amount: Long): ByteArray {
        require(amount in 0L..999_999_999_999L) { "Amount must be between 0 and 999999999999" }
        val str = "%012d".format(Locale.US, amount)
        val bcd = ByteArray(6)
        for (i in 0 until 6) {
            val high = str[i * 2].digitToInt(16)
            val low = str[i * 2 + 1].digitToInt(16)
            bcd[i] = ((high shl 4) or low).toByte()
        }
        return bcd
    }
}
