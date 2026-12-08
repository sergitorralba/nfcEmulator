package com.sergitorralba.nfcemulator.domain.scenario

import android.nfc.tech.IsoDep
import com.sergitorralba.nfcemulator.domain.emv.ApduBuilder
import com.sergitorralba.nfcemulator.domain.emv.EmvConstants
import com.sergitorralba.nfcemulator.domain.emv.HexUtil
import com.sergitorralba.nfcemulator.domain.emv.TlvParser
import com.sergitorralba.nfcemulator.domain.model.ApduDirection
import com.sergitorralba.nfcemulator.domain.model.ApduLogEntry
import com.sergitorralba.nfcemulator.domain.model.PosScenario
import com.sergitorralba.nfcemulator.domain.model.ScenarioResult
import com.sergitorralba.nfcemulator.domain.model.ScenarioType
import com.sergitorralba.nfcemulator.domain.model.TargetCardScheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.Locale

interface NfcTransceiver {
    fun transceive(command: ByteArray): ByteArray
    fun close()
}

class IsoDepTransceiver(private val isoDep: IsoDep) : NfcTransceiver {
    override fun transceive(command: ByteArray): ByteArray = isoDep.transceive(command)
    override fun close() = isoDep.close()
}

class ScenarioExecutor(
    private val onLog: (ApduLogEntry) -> Unit
) {

    suspend fun execute(isoDep: IsoDep, scenario: PosScenario): ScenarioResult =
        execute(IsoDepTransceiver(isoDep), scenario)

    suspend fun execute(transceiver: NfcTransceiver, scenario: PosScenario): ScenarioResult {
        return try {
            when (scenario.type) {
                ScenarioType.APPROVAL_STANDARD -> executeApproval(transceiver, scenario, requireCdcvm = false)
                ScenarioType.APPROVAL_CDCVM -> executeApproval(transceiver, scenario, requireCdcvm = true)
                ScenarioType.SEE_PHONE_STEP_UP -> executeSeePhoneStepUp(transceiver, scenario)
                ScenarioType.DECLINE_CONDITIONS -> executeDeclineConditions(transceiver, scenario)
                ScenarioType.DECLINE_AAC -> executeDeclineAac(transceiver, scenario)
                ScenarioType.RF_TEAR -> executeRfTear(transceiver, scenario)
                ScenarioType.STALLED_TIMEOUT -> executeStalledTimeout(transceiver, scenario)
                ScenarioType.UNSUPPORTED_CARD -> executeUnsupportedCard(transceiver)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ScenarioResult.Error("Exception during exchange: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun transceive(
        transceiver: NfcTransceiver,
        command: ByteArray,
        description: String
    ): Pair<ByteArray, String> {
        onLog(
            ApduLogEntry(
                direction = ApduDirection.COMMAND,
                description = description,
                rawBytes = command
            )
        )
        val response = transceiver.transceive(command)
        val sw = if (response.size >= 2) {
            HexUtil.toHex(response.copyOfRange(response.size - 2, response.size))
        } else {
            "UNKNOWN"
        }
        onLog(
            ApduLogEntry(
                direction = ApduDirection.RESPONSE,
                description = "$description Response (SW: $sw)",
                rawBytes = response,
                statusWord = sw
            )
        )
        return Pair(response, sw)
    }

    /**
     * Resolves the target AID either via user override/scheme selection or PPSE discovery.
     */
    private fun resolveTargetAid(transceiver: NfcTransceiver, scenario: PosScenario): ByteArray {
        // 1. Direct explicit override
        scenario.customAidHex?.takeIf { it.isNotBlank() }?.let { return HexUtil.fromHex(it) }

        // 2. Fixed scheme selection if not AUTO_PPSE
        if (scenario.scheme != TargetCardScheme.AUTO_PPSE) {
            scenario.scheme.defaultAidHex?.let { return HexUtil.fromHex(it) }
        }

        // 3. Auto-discover from PPSE
        val selectPpse = ApduBuilder.buildSelect(EmvConstants.PPSE_AID)
        val (ppseResp, ppseSw) = transceive(transceiver, selectPpse, "SELECT PPSE (2PAY.SYS.DDF01)")
        if (ppseSw == EmvConstants.SW_SUCCESS) {
            val discoveredAid = extractAidFromPpse(ppseResp)
            if (discoveredAid != null) return discoveredAid
        }

        // 4. Default fallback
        return EmvConstants.VISA_AID
    }

    /**
     * Builds GPO PDOL data tailored to the card's Tag 9F38 (PDOL) returned in SELECT AID FCI.
     * If the FCI contains no 9F38, sends an empty PDOL (Tag 83 len 00) per EMV Book 3.
     */
    private fun buildPdolDataForCard(
        aidResp: ByteArray,
        scenario: PosScenario,
        requireCvm: Boolean
    ): ByteArray {
        val pdolBytes = extractTagValue(aidResp, "9F38")
        if (pdolBytes != null && pdolBytes.isNotEmpty()) {
            val dol = TlvParser.parseDol(pdolBytes)
            if (dol.isNotEmpty()) {
                return ApduBuilder.buildDolData(
                    dol = dol,
                    amount = scenario.amount,
                    currencyCodeHex = scenario.currencyCode,
                    requireCvm = requireCvm
                )
            }
        }
        // If card returned a valid FCI (Tag 6F) with no PDOL, send empty PDOL (83 00)
        val hasFci = extractTagValue(aidResp, "6F") != null
        return if (hasFci) {
            ByteArray(0)
        } else {
            ApduBuilder.buildDefaultPdolValues(
                amount = scenario.amount,
                currencyCodeHex = scenario.currencyCode,
                requireCvm = requireCvm
            )
        }
    }

    private suspend fun executeApproval(
        transceiver: NfcTransceiver,
        scenario: PosScenario,
        requireCdcvm: Boolean
    ): ScenarioResult {
        val selectedAid = resolveTargetAid(transceiver, scenario)

        // SELECT AID
        val selectAid = ApduBuilder.buildSelect(selectedAid)
        val (aidResp, aidSw) = transceive(transceiver, selectAid, "SELECT AID (${HexUtil.toHex(selectedAid)})")
        if (aidSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.TerminalDecline("AID selection rejected by card: SW=$aidSw")
        }

        // GET PROCESSING OPTIONS (GPO)
        val pdolData = buildPdolDataForCard(aidResp, scenario, requireCvm = requireCdcvm)
        val gpoCommand = ApduBuilder.buildGpo(pdolData)
        val (gpoResp, gpoSw) = transceive(transceiver, gpoCommand, "GET PROCESSING OPTIONS (GPO)")

        if (gpoSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.CardDecline("Card rejected GPO with status: $gpoSw")
        }

        // Visa qVSDC cards return Application Cryptogram (9F26) directly in GPO and do not use GENERATE AC.
        val gpoHasCryptogram = extractTagValue(gpoResp, "9F26") != null

        // READ RECORD (guided by AFL in GPO response, supporting Format 1 Tag 80 and Format 2 Tag 77/94)
        val aflBytes = extractAflFromGpo(gpoResp)
        val recordResponses = if (aflBytes != null && aflBytes.size >= 4) {
            executeReadRecordsFromAfl(transceiver, aflBytes)
        } else if (!gpoHasCryptogram) {
            val readRecordCmd = ApduBuilder.buildReadRecord(sfi = 1, recordNumber = 1)
            val (recResp, recSw) = transceive(transceiver, readRecordCmd, "READ RECORD (SFI 1, Record 1)")
            if (recSw == EmvConstants.SW_SUCCESS) listOf(recResp) else emptyList()
        } else {
            emptyList()
        }

        if (gpoHasCryptogram) {
            val gpoCid = extractTagValue(gpoResp, "9F27")?.firstOrNull()?.let { it.toInt() and 0xFF }
            if (gpoCid != null && (gpoCid and 0xC0) == 0x00) {
                return ScenarioResult.CardDecline("Card declined transaction in GPO with AAC cryptogram (CID: %02X)".format(Locale.US, gpoCid))
            }
        } else {
            // GENERATE AC (Requesting Transaction Certificate TC = 0x40 for Payment Approved)
            val cdolData = buildCdol1DataForCard(recordResponses, scenario, requireCvm = requireCdcvm)
            val generateAcCmd = ApduBuilder.buildGenerateAc(cryptogramType = 0x40.toByte(), cdolData = cdolData)
            val (acResp, acSw) = transceive(transceiver, generateAcCmd, "GENERATE AC (Request TC - Payment Approved)")

            if (acSw != EmvConstants.SW_SUCCESS) {
                return ScenarioResult.CardDecline("Card rejected GENERATE AC with status: $acSw")
            }

            val cid = extractCidFromGenerateAc(acResp)
            if (cid != null && (cid and 0xC0) == 0x00) {
                return ScenarioResult.CardDecline("Card declined transaction with AAC cryptogram (CID: %02X)".format(Locale.US, cid))
            }
        }

        // EMV Contactless Completion: Terminal drops RF field (triggers wallet onDeactivated / checkmark)
        try {
            transceiver.close()
            onLog(
                ApduLogEntry(
                    direction = ApduDirection.COMMAND,
                    description = "[TERMINAL COMPLETION] Payment Approved. Terminal closed RF field.",
                    rawBytes = byteArrayOf()
                )
            )
        } catch (ignored: Exception) {}

        val amountFormatted = formatAmount(scenario.amount, scenario.currencyCode)
        val cvmText = if (requireCdcvm) "with CDCVM" else "without CDCVM"
        val schemeLabel = if (isWiseOrCpaceAid(selectedAid)) " [WISE/CPACE]" else ""
        return ScenarioResult.Success("Transaction Approved $amountFormatted ($cvmText)$schemeLabel")
    }

    private suspend fun executeSeePhoneStepUp(
        transceiver: NfcTransceiver,
        scenario: PosScenario
    ): ScenarioResult {
        val aid = resolveTargetAid(transceiver, scenario)

        val selectAid = ApduBuilder.buildSelect(aid)
        val (aidResp, aidSw) = transceive(transceiver, selectAid, "SELECT AID (${HexUtil.toHex(aid)})")
        if (aidSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.TerminalDecline("AID selection rejected by card: SW=$aidSw")
        }

        // Send GPO requesting CVM
        val pdol = buildPdolDataForCard(aidResp, scenario, requireCvm = true)
        val gpo = ApduBuilder.buildGpo(pdol)
        val (_, gpoSw) = transceive(transceiver, gpo, "GPO (Requesting CDCVM Step-Up)")

        return if (gpoSw == EmvConstants.SW_CONDITIONS_NOT_SATISFIED) {
            ScenarioResult.TerminalDecline("Triggered 'See Phone' (Card returned 6985 — biometric re-auth required on AID ${HexUtil.toHex(aid)})")
        } else {
            ScenarioResult.TerminalDecline("Step-Up GPO completed with SW=$gpoSw on AID ${HexUtil.toHex(aid)}")
        }
    }

    private suspend fun executeDeclineConditions(
        transceiver: NfcTransceiver,
        scenario: PosScenario
    ): ScenarioResult {
        val aid = resolveTargetAid(transceiver, scenario)

        val selectAid = ApduBuilder.buildSelect(aid)
        val (_, aidSw) = transceive(transceiver, selectAid, "SELECT AID (${HexUtil.toHex(aid)})")
        if (aidSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.TerminalDecline("AID selection rejected by card: SW=$aidSw")
        }

        // Send empty GPO (Tag 83 len 00) to provoke conditions/length rejection on PDOL-requiring cards
        val invalidGpo = ApduBuilder.buildGpo(ByteArray(0))
        val (_, sw) = transceive(transceiver, invalidGpo, "GPO (Simulating 6985 Conditions Not Satisfied)")

        return ScenarioResult.TerminalDecline("Terminal decline scenario finished with card SW=$sw on AID ${HexUtil.toHex(aid)}")
    }

    private suspend fun executeDeclineAac(
        transceiver: NfcTransceiver,
        scenario: PosScenario
    ): ScenarioResult {
        val aid = resolveTargetAid(transceiver, scenario)

        val selectAid = ApduBuilder.buildSelect(aid)
        val (aidResp, aidSw) = transceive(transceiver, selectAid, "SELECT AID (${HexUtil.toHex(aid)})")
        if (aidSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.TerminalDecline("AID selection rejected by card: SW=$aidSw")
        }

        // Perform GPO first so card is in valid state for GENERATE AC
        val pdolData = buildPdolDataForCard(aidResp, scenario, requireCvm = false)
        val (gpoResp, gpoSw) = transceive(transceiver, ApduBuilder.buildGpo(pdolData), "GET PROCESSING OPTIONS (GPO)")
        if (gpoSw != EmvConstants.SW_SUCCESS) {
            return ScenarioResult.CardDecline("Card rejected GPO with status: $gpoSw")
        }

        val aflBytes = extractAflFromGpo(gpoResp)
        val recordResponses = if (aflBytes != null && aflBytes.size >= 4) {
            executeReadRecordsFromAfl(transceiver, aflBytes)
        } else {
            emptyList()
        }

        // Request AAC Decline (P1 = 0x00) with proper CDOL1 payload
        val cdolData = buildCdol1DataForCard(recordResponses, scenario, requireCvm = false)
        val generateAcAac = ApduBuilder.buildGenerateAc(cryptogramType = 0x00.toByte(), cdolData = cdolData)
        val (acResp, acSw) = transceive(transceiver, generateAcAac, "GENERATE AC (Request AAC Decline)")

        return if (acSw == EmvConstants.SW_SUCCESS) {
            val cid = extractCidFromGenerateAc(acResp)
            if (cid != null && (cid and 0xC0) != 0x00) {
                ScenarioResult.CardDecline("GENERATE AC returned non-AAC CID=%02X on AID %s".format(Locale.US, cid, HexUtil.toHex(aid)))
            } else {
                ScenarioResult.CardDecline("Card generated AAC Cryptogram (Declined) on AID ${HexUtil.toHex(aid)}")
            }
        } else {
            ScenarioResult.CardDecline("GENERATE AC (AAC) rejected by card with SW=$acSw on AID ${HexUtil.toHex(aid)}")
        }
    }

    private suspend fun executeRfTear(
        transceiver: NfcTransceiver,
        scenario: PosScenario
    ): ScenarioResult {
        val aid = resolveTargetAid(transceiver, scenario)
        val (aidResp, aidSw) = transceive(transceiver, ApduBuilder.buildSelect(aid), "SELECT AID (${HexUtil.toHex(aid)})")
        if (aidSw == EmvConstants.SW_SUCCESS) {
            val pdolData = buildPdolDataForCard(aidResp, scenario, requireCvm = false)
            transceive(transceiver, ApduBuilder.buildGpo(pdolData), "GET PROCESSING OPTIONS (GPO)")
        }

        transceiver.close()
        onLog(
            ApduLogEntry(
                direction = ApduDirection.COMMAND,
                description = "[RF TEAR] Terminal intentionally closed connection (isoDep.close())",
                rawBytes = byteArrayOf()
            )
        )
        return ScenarioResult.RfTorn("Simulated RF Tear: connection terminated mid-dialogue")
    }

    private suspend fun executeStalledTimeout(
        transceiver: NfcTransceiver,
        scenario: PosScenario
    ): ScenarioResult {
        val aid = resolveTargetAid(transceiver, scenario)
        transceive(transceiver, ApduBuilder.buildSelect(aid), "SELECT AID (${HexUtil.toHex(aid)})")

        onLog(
            ApduLogEntry(
                direction = ApduDirection.COMMAND,
                description = "[STALL] Terminal deliberately pausing for 5 seconds to test wallet timeout...",
                rawBytes = byteArrayOf()
            )
        )
        delay(5000L)
        transceiver.close()

        return ScenarioResult.Timeout("Terminal stalled for 5s then released NFC link")
    }

    private suspend fun executeUnsupportedCard(
        transceiver: NfcTransceiver
    ): ScenarioResult {
        // Send a random proprietary AID that does not exist in the wallet
        val unknownAid = HexUtil.fromHex("A0000099990001")
        val selectUnknown = ApduBuilder.buildSelect(unknownAid)
        val (_, sw) = transceive(transceiver, selectUnknown, "SELECT UNKNOWN AID")

        return ScenarioResult.TerminalDecline("Unsupported Card / AID: response status $sw")
    }

    private fun stripStatusWord(response: ByteArray): ByteArray =
        if (response.size >= 2) response.copyOfRange(0, response.size - 2) else response

    private fun extractTagValue(apduResponse: ByteArray, targetTagHex: String): ByteArray? {
        val payload = stripStatusWord(apduResponse)
        val nodes = TlvParser.parse(payload)
        for (node in nodes) {
            val found = node.findTag(targetTagHex)
            if (found != null && found.value.isNotEmpty()) {
                return found.value
            }
        }
        return null
    }

    /**
     * Extracts AFL bytes from GPO response, supporting both:
     * - Format 2 (Tag 77 containing Tag 94)
     * - Format 1 (Tag 80 whose value is AIP[2 bytes] || AFL[remaining bytes])
     */
    private fun extractAflFromGpo(gpoResponse: ByteArray): ByteArray? {
        extractTagValue(gpoResponse, "94")?.let { return it }
        val format1 = extractTagValue(gpoResponse, "80")
        if (format1 != null && format1.size >= 6) {
            return format1.copyOfRange(2, format1.size)
        }
        return null
    }

    private fun extractCidFromGenerateAc(acResponse: ByteArray): Int? {
        extractTagValue(acResponse, "9F27")?.firstOrNull()?.let { return it.toInt() and 0xFF }
        val format1 = extractTagValue(acResponse, "80")
        if (format1 != null && format1.isNotEmpty()) {
            return format1[0].toInt() and 0xFF
        }
        return null
    }

    private fun buildCdol1DataForCard(
        recordResponses: List<ByteArray>,
        scenario: PosScenario,
        requireCvm: Boolean
    ): ByteArray {
        for (record in recordResponses) {
            val cdol1Bytes = extractTagValue(record, "8C")
            if (cdol1Bytes != null && cdol1Bytes.isNotEmpty()) {
                val dol = TlvParser.parseDol(cdol1Bytes)
                if (dol.isNotEmpty()) {
                    return ApduBuilder.buildDolData(
                        dol = dol,
                        amount = scenario.amount,
                        currencyCodeHex = scenario.currencyCode,
                        requireCvm = requireCvm
                    )
                }
            }
        }
        return ApduBuilder.buildDefaultCdol1Values(
            amount = scenario.amount,
            currencyCodeHex = scenario.currencyCode
        )
    }

    private fun executeReadRecordsFromAfl(transceiver: NfcTransceiver, aflBytes: ByteArray): List<ByteArray> {
        // AFL is composed of 4-byte entries: SFI(1B), FirstRecord(1B), LastRecord(1B), ODA(1B)
        val responses = mutableListOf<ByteArray>()
        var i = 0
        while (i + 3 < aflBytes.size) {
            val sfi = (aflBytes[i].toInt() and 0xFF) ushr 3
            val firstRecord = aflBytes[i + 1].toInt() and 0xFF
            val lastRecord = aflBytes[i + 2].toInt() and 0xFF

            if (sfi in 1..30 && firstRecord in 1..lastRecord) {
                for (recordNum in firstRecord..lastRecord) {
                    val readRecordCmd = ApduBuilder.buildReadRecord(sfi, recordNum)
                    val (resp, sw) = transceive(transceiver, readRecordCmd, "READ RECORD (SFI $sfi, Record $recordNum)")
                    if (sw == EmvConstants.SW_SUCCESS) {
                        responses.add(resp)
                    }
                }
            }
            i += 4
        }
        return responses
    }

    /**
     * Extracts the highest-priority AID (Tag 4F) from a PPSE FCI response.
     * When multiple Tag 61 Application Templates exist, selects the one with the lowest
     * non-zero Application Priority Indicator (Tag 87, bits 1-4: 1..15).
     */
    private fun extractAidFromPpse(ppseResponse: ByteArray): ByteArray? {
        val payload = stripStatusWord(ppseResponse)
        val nodes = TlvParser.parse(payload)
        val templates = mutableListOf<com.sergitorralba.nfcemulator.domain.emv.TlvNode>()
        fun collectTemplates(node: com.sergitorralba.nfcemulator.domain.emv.TlvNode) {
            if (node.tag.equals("61", ignoreCase = true)) {
                templates.add(node)
            } else {
                node.children.forEach(::collectTemplates)
            }
        }
        nodes.forEach(::collectTemplates)

        if (templates.isNotEmpty()) {
            val ranked = templates.mapNotNull { tpl ->
                val aid = tpl.findTag("4F")?.value?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val rawPriority = tpl.findTag("87")?.value?.firstOrNull()?.let { it.toInt() and 0x0F } ?: 0
                val sortKey = if (rawPriority in 1..15) rawPriority else Int.MAX_VALUE
                aid to sortKey
            }
            if (ranked.isNotEmpty()) {
                return ranked.minByOrNull { it.second }?.first
            }
        }
        return extractTagValue(ppseResponse, "4F")
    }

    private fun isWiseOrCpaceAid(aid: ByteArray): Boolean =
        aid.contentEquals(EmvConstants.CPACE_DEBIT_AID) ||
                aid.contentEquals(EmvConstants.CPACE_CREDIT_AID) ||
                aid.contentEquals(EmvConstants.WLA_DOMESTIC_AID)

    private fun formatAmount(amountMinorUnits: Long, currencyCodeHex: String): String {
        val symbol = when (currencyCodeHex.uppercase(Locale.US)) {
            "0840" -> "$"
            "0978" -> "€"
            "0826" -> "£"
            else -> "$currencyCodeHex "
        }
        return "$symbol%.2f".format(Locale.US, amountMinorUnits / 100.0)
    }
}
