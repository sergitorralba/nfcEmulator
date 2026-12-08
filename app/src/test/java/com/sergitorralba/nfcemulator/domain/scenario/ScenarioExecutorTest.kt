package com.sergitorralba.nfcemulator.domain.scenario

import com.sergitorralba.nfcemulator.domain.emv.EmvConstants
import com.sergitorralba.nfcemulator.domain.emv.HexUtil
import com.sergitorralba.nfcemulator.domain.model.ApduLogEntry
import com.sergitorralba.nfcemulator.domain.model.PosScenario
import com.sergitorralba.nfcemulator.domain.model.ScenarioResult
import com.sergitorralba.nfcemulator.domain.model.ScenarioType
import com.sergitorralba.nfcemulator.domain.model.TargetCardScheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScenarioExecutorTest {

    private class FakeTransceiver(
        private val handler: (commandHex: String) -> String
    ) : NfcTransceiver {
        val commands = mutableListOf<String>()
        var closed = false

        override fun transceive(command: ByteArray): ByteArray {
            val hex = HexUtil.toHex(command)
            commands.add(hex)
            return HexUtil.fromHex(handler(hex))
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun testVisaQvsdcApprovalSkipsGenerateAcWhenGpoContainsCryptogram() = runBlocking {
        val logs = mutableListOf<ApduLogEntry>()
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A4040007A0000000031010") ->
                    // FCI with PDOL (9F38): 9F66(4) + 9F02(6)
                    "6F158407A0000000031010A50A9F38069F66049F02069000"
                cmd.startsWith("80A80000") ->
                    // Format 2 GPO (Tag 77) with 9F26 (AC, 8B) and 9F27 (CID = 80 ARQC) -> 11 + 4 = 15 (0x0F) bytes
                    "770F9F260801020304050607089F2701809000"
                else -> "6D00"
            }
        }

        val executor = ScenarioExecutor { logs.add(it) }
        val scenario = PosScenario(
            type = ScenarioType.APPROVAL_STANDARD,
            scheme = TargetCardScheme.VISA,
            amount = 1550L,
            currencyCode = "0840"
        )

        val result = executor.execute(fake, scenario)
        assertTrue("Expected Success but got $result", result is ScenarioResult.Success)
        assertTrue(fake.closed)
        // Must only send SELECT AID + GPO (no GENERATE AC!)
        assertEquals(2, fake.commands.size)
        assertTrue((result as ScenarioResult.Success).message.contains("$15.50"))
    }

    @Test
    fun testVisaQvsdcApprovalDetectsAacDeclineInGpo() = runBlocking {
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A4040007A0000000031010") -> "6F098407A00000000310109000"
                cmd.startsWith("80A80000") ->
                    // 9F26 (AC, 8B) + 9F27 (CID = 00 AAC) -> 11 + 4 = 15 (0x0F) bytes
                    "770F9F260801020304050607089F2701009000"
                else -> "6D00"
            }
        }

        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.APPROVAL_STANDARD, scheme = TargetCardScheme.VISA)
        )
        assertTrue("Expected CardDecline but got $result", result is ScenarioResult.CardDecline)
    }

    @Test
    fun testMastercardOrCpaceApprovalWithAflReadRecordAndGenerateAc() = runBlocking {
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A4040007A0000008430101") ->
                    // FCI with no PDOL -> terminal sends empty Tag 83 00
                    "6F098407A00000084301019000"
                cmd.startsWith("80A8000002830000") ->
                    // Format 1 GPO (Tag 80): AIP (2B: 1980) + AFL (4B: SFI 1 -> 0x08, Rec 1..1, ODA 0)
                    "80061980080101009000"
                cmd == "00B2010C00" ->
                    // READ RECORD SFI 1 Rec 1 containing CDOL1 (8C): 9F02(6) + 5F2A(2)
                    "70088C069F02065F2A029000"
                cmd.startsWith("80AE400008") ->
                    // GENERATE AC (TC) -> Format 1 (Tag 80): CID=40 (TC) + ATC=0001 + AC(8B)
                    "800B40000111223344556677889000"
                else -> "6A82"
            }
        }

        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(
                type = ScenarioType.APPROVAL_CDCVM,
                scheme = TargetCardScheme.WISE_CPACE,
                amount = 2500L,
                currencyCode = "0978"
            )
        )
        assertTrue("Expected Success but got $result", result is ScenarioResult.Success)
        val msg = (result as ScenarioResult.Success).message
        assertTrue(msg.contains("€25.00"))
        assertTrue(msg.contains("with CDCVM"))
        assertTrue(msg.contains("[WISE/CPACE]"))
        assertTrue(fake.closed)
        assertEquals(4, fake.commands.size)
    }

    @Test
    fun testPpseSelectsHighestPriorityAid() = runBlocking {
        // PPSE with two Tag 61 templates (14 bytes each = 28 = 0x1C bytes inside BF0C):
        // 1st: AID = A0000000031010 (Visa), Priority 87 = 02
        // 2nd: AID = A0000000041010 (Mastercard), Priority 87 = 01 (highest priority)
        val ppseResp = "6F31840E325041592E5359532E4444463031A51FBF0C1C" +
            "610C4F07A0000000031010870102" +
            "610C4F07A0000000041010870101" +
            "9000"

        var selectedAidCmd = ""
        val fake = FakeTransceiver { cmd ->
            when {
                cmd == HexUtil.toHex(com.sergitorralba.nfcemulator.domain.emv.ApduBuilder.buildSelect(EmvConstants.PPSE_AID)) -> ppseResp
                cmd.startsWith("00A4040007") -> {
                    selectedAidCmd = cmd
                    "6985"
                }
                else -> "6A82"
            }
        }

        ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.APPROVAL_STANDARD, scheme = TargetCardScheme.AUTO_PPSE)
        )
        assertTrue(
            "Expected Mastercard AID (priority 1) to be selected, got $selectedAidCmd",
            selectedAidCmd.contains("A0000000041010")
        )
    }

    @Test
    fun testSeePhoneStepUpReturnsTerminalDeclineOn6985() = runBlocking {
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A40400") -> "6F158407A0000000031010A50A9F38069F66049F02069000"
                cmd.startsWith("80A80000") -> "6985"
                else -> "6A82"
            }
        }

        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.SEE_PHONE_STEP_UP, scheme = TargetCardScheme.VISA)
        )
        assertTrue(result is ScenarioResult.TerminalDecline)
        assertTrue((result as ScenarioResult.TerminalDecline).reason.contains("6985"))
    }

    @Test
    fun testDeclineAacRequestsP1ZeroAndReportsAac() = runBlocking {
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A40400") -> "6F098407A00000000410109000"
                cmd.startsWith("80A80000") -> "800219809000"
                cmd.startsWith("80AE0000") -> "77039F2701009000"
                else -> "6A82"
            }
        }

        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.DECLINE_AAC, scheme = TargetCardScheme.MASTERCARD)
        )
        assertTrue(result is ScenarioResult.CardDecline)
        assertTrue((result as ScenarioResult.CardDecline).reason.contains("AAC"))
    }

    @Test
    fun testRfTearClosesConnectionAfterGpo() = runBlocking {
        val fake = FakeTransceiver { cmd ->
            when {
                cmd.startsWith("00A40400") -> "6F098407A00000000310109000"
                cmd.startsWith("80A80000") -> "800219809000"
                else -> "6A82"
            }
        }

        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.RF_TEAR, scheme = TargetCardScheme.VISA)
        )
        assertTrue(result is ScenarioResult.RfTorn)
        assertTrue(fake.closed)
    }

    @Test
    fun testUnsupportedCardSelectsUnknownAid() = runBlocking {
        val fake = FakeTransceiver { "6A82" }
        val result = ScenarioExecutor {}.execute(
            fake,
            PosScenario(type = ScenarioType.UNSUPPORTED_CARD)
        )
        assertTrue(result is ScenarioResult.TerminalDecline)
        assertTrue(fake.commands.first().contains("A0000099990001"))
    }
}
