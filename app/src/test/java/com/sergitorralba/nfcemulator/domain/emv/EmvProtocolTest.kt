package com.sergitorralba.nfcemulator.domain.emv

import org.junit.Assert.*
import org.junit.Test

class EmvProtocolTest {

    @Test
    fun testHexConversion() {
        val bytes = byteArrayOf(0x00.toByte(), 0xA4.toByte(), 0x04.toByte(), 0x00.toByte())
        val hex = HexUtil.toHex(bytes)
        assertEquals("00A40400", hex)

        val restored = HexUtil.fromHex(hex)
        assertArrayEquals(bytes, restored)
    }

    @Test
    fun testSelectApduBuilder() {
        val ppseCommand = ApduBuilder.buildSelect(EmvConstants.PPSE_AID)
        val expectedHex = "00A404000E325041592E5359532E444446303100"
        assertEquals(expectedHex, HexUtil.toHex(ppseCommand))
    }

    @Test
    fun testGpoApduBuilder() {
        val pdolData = byteArrayOf(0x01, 0x02, 0x03)
        val gpoCommand = ApduBuilder.buildGpo(pdolData)
        // Header (4) + Lc (1) + Tag83 Header (2) + Data (3) + Le (1) = 11 bytes
        assertEquals(11, gpoCommand.size)
        assertEquals(0x80.toByte(), gpoCommand[0])
        assertEquals(0xA8.toByte(), gpoCommand[1])
        assertEquals(0x83.toByte(), gpoCommand[5]) // Tag 83
    }

    @Test
    fun testTlvParser() {
        // Tag 4F (AID) with length 7 and Visa AID value, followed by 87 (Priority) with length 1 and value 01
        val testTlv = HexUtil.fromHex("4F07A0000000031010870101")
        val nodes = TlvParser.parse(testTlv)

        assertEquals(2, nodes.size)
        assertEquals("4F", nodes[0].tag)
        assertEquals(7, nodes[0].length)
        assertEquals("A0000000031010", HexUtil.toHex(nodes[0].value))

        assertEquals("87", nodes[1].tag)
        assertEquals(1, nodes[1].length)
        assertEquals("01", HexUtil.toHex(nodes[1].value))
    }

    @Test
    fun testTtqBuilder() {
        val ttqNoCvm = ApduBuilder.buildTtq(requireCvm = false, onlineCryptogramRequired = true)
        val ttqWithCvm = ApduBuilder.buildTtq(requireCvm = true, onlineCryptogramRequired = true)

        assertEquals(4, ttqNoCvm.size)
        assertEquals(4, ttqWithCvm.size)

        // Byte 2 Bit 8 (0x80): Online cryptogram required
        assertNotEquals(0, (ttqNoCvm[1].toInt() and 0x80))
        // Byte 2 Bit 7 (0x40): CVM required
        assertEquals(0, (ttqNoCvm[1].toInt() and 0x40))
        assertNotEquals(0, (ttqWithCvm[1].toInt() and 0x40))
        // Byte 3 Bit 7 (0x40): CDCVM supported
        assertNotEquals(0, (ttqNoCvm[2].toInt() and 0x40))
        assertNotEquals(0, (ttqWithCvm[2].toInt() and 0x40))
    }

    @Test
    fun testTlvParserHandlesMalformedLengthsSafely() {
        // Indefinite length 0x80 and overflowing 4-byte length 0x84 80 00 00 00
        val indefinite = HexUtil.fromHex("4F800102")
        assertTrue(TlvParser.parse(indefinite).isEmpty())

        val overflow = HexUtil.fromHex("4F8480000000")
        assertTrue(TlvParser.parse(overflow).isEmpty())
    }

    @Test
    fun testDolParsingAndBuilding() {
        val pdolBytes = HexUtil.fromHex("9F66049F02065F2A02")
        val dol = TlvParser.parseDol(pdolBytes)
        assertEquals(listOf("9F66" to 4, "9F02" to 6, "5F2A" to 2), dol)

        val payload = ApduBuilder.buildDolData(
            dol = dol,
            amount = 1234L,
            currencyCodeHex = "0978",
            requireCvm = true
        )
        assertEquals(12, payload.size)
        // Amount Authorized (bytes 4..9): 000000001234
        assertEquals("000000001234", HexUtil.toHex(payload.copyOfRange(4, 10)))
        // Currency Code (bytes 10..11): 0978
        assertEquals("0978", HexUtil.toHex(payload.copyOfRange(10, 12)))
    }

    @Test
    fun testDefaultCdol1Length() {
        val cdol1 = ApduBuilder.buildDefaultCdol1Values(amount = 500L, currencyCodeHex = "0840")
        assertEquals(29, cdol1.size)
    }

    @Test
    fun testApduLogEntryEqualsIncludesStatusWord() {
        val raw = byteArrayOf(0x90.toByte(), 0x00.toByte())
        val a = com.sergitorralba.nfcemulator.domain.model.ApduLogEntry(
            timestamp = 1L,
            direction = com.sergitorralba.nfcemulator.domain.model.ApduDirection.RESPONSE,
            description = "Resp",
            rawBytes = raw,
            statusWord = "9000"
        )
        val b = a.copy(statusWord = "6985")
        assertNotEquals(a, b)
    }

    @Test
    fun testWiseCpaceAids() {
        val cpaceDebitHex = HexUtil.toHex(EmvConstants.CPACE_DEBIT_AID)
        val cpaceCreditHex = HexUtil.toHex(EmvConstants.CPACE_CREDIT_AID)
        val wlaDomesticHex = HexUtil.toHex(EmvConstants.WLA_DOMESTIC_AID)

        assertEquals("A0000008430101", cpaceDebitHex)
        assertEquals("A0000008430201", cpaceCreditHex)
        assertEquals("A0000008580101", wlaDomesticHex)
    }

    @Test
    fun testTargetCardSchemeDefaults() {
        val cpaceScheme = com.sergitorralba.nfcemulator.domain.model.TargetCardScheme.WISE_CPACE
        val visaScheme = com.sergitorralba.nfcemulator.domain.model.TargetCardScheme.VISA
        val mcScheme = com.sergitorralba.nfcemulator.domain.model.TargetCardScheme.MASTERCARD
        val autoScheme = com.sergitorralba.nfcemulator.domain.model.TargetCardScheme.AUTO_PPSE

        assertEquals("A0000008430101", cpaceScheme.defaultAidHex)
        assertEquals("A0000000031010", visaScheme.defaultAidHex)
        assertEquals("A0000000041010", mcScheme.defaultAidHex)
        assertNull(autoScheme.defaultAidHex)
    }

    @Test
    fun testDolBinaryLeftJustifiedAndNumericRightJustified() {
        // Binary tag 9F66 (TTQ, 4 bytes) truncated to 2 bytes must keep bytes 1-2 (left-justified)
        // Binary tag 9F66 padded to 6 bytes must trail-pad with 00 (left-justified)
        // Numeric tag 9F02 (Amount, 6 bytes) truncated to 3 bytes must keep lowest 3 bytes (right-justified)
        val ttqFull = ApduBuilder.buildTtq(requireCvm = true, onlineCryptogramRequired = true)
        val dol = listOf("9F66" to 2, "9F02" to 3, "9F37" to 8)
        val payload = ApduBuilder.buildDolData(dol = dol, amount = 1234L, requireCvm = true)

        assertEquals(13, payload.size)
        assertEquals(HexUtil.toHex(ttqFull.copyOfRange(0, 2)), HexUtil.toHex(payload.copyOfRange(0, 2)))
        assertEquals("001234", HexUtil.toHex(payload.copyOfRange(2, 5)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testBuildReadRecordRejectsInvalidSfi() {
        ApduBuilder.buildReadRecord(sfi = 0, recordNumber = 1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testBuildReadRecordRejectsInvalidRecordNumber() {
        ApduBuilder.buildReadRecord(sfi = 1, recordNumber = 0)
    }
}
