package com.sergitorralba.nfcemulator.domain.emv

data class TlvNode(
    val tag: String,
    val length: Int,
    val value: ByteArray,
    val children: List<TlvNode> = emptyList()
) {
    fun findTag(targetTag: String): TlvNode? {
        if (tag.equals(targetTag, ignoreCase = true)) return this
        for (child in children) {
            val found = child.findTag(targetTag)
            if (found != null) return found
        }
        return null
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as TlvNode
        return tag == other.tag && length == other.length && value.contentEquals(other.value) && children == other.children
    }

    override fun hashCode(): Int {
        var result = tag.hashCode()
        result = 31 * result + length
        result = 31 * result + value.contentHashCode()
        result = 31 * result + children.hashCode()
        return result
    }
}

object TlvParser {

    fun parse(data: ByteArray): List<TlvNode> {
        val result = mutableListOf<TlvNode>()
        var offset = 0
        while (offset < data.size) {
            val tagStart = offset
            val b = data[offset].toInt() and 0xFF
            if (b == 0x00 || b == 0xFF) { // Padding bytes
                offset++
                continue
            }

            // Tag parsing (single or multi-byte)
            val isConstructed = (b and 0x20) != 0
            offset++
            if ((b and 0x1F) == 0x1F) { // Subsequent bytes
                while (offset < data.size && (data[offset].toInt() and 0x80) != 0) {
                    offset++
                }
                if (offset < data.size) offset++
            }
            val tagBytes = data.copyOfRange(tagStart, offset)
            val tagHex = HexUtil.toHex(tagBytes)

            if (offset >= data.size) break

            // Length parsing
            val firstLenByte = data[offset].toInt() and 0xFF
            offset++
            val length: Int
            if ((firstLenByte and 0x80) == 0) {
                length = firstLenByte
            } else {
                val numBytes = firstLenByte and 0x7F
                if (numBytes == 0 || numBytes > 4) {
                    // Indefinite or oversized length not supported in EMV BER-TLV
                    break
                }
                var parsedLength = 0L
                var truncated = false
                for (i in 0 until numBytes) {
                    if (offset >= data.size) {
                        truncated = true
                        break
                    }
                    parsedLength = (parsedLength shl 8) or (data[offset].toInt() and 0xFF).toLong()
                    offset++
                }
                if (truncated || parsedLength > Int.MAX_VALUE) break
                length = parsedLength.toInt()
            }

            val remaining = data.size - offset
            val safeLength = if (length > remaining) remaining else length

            val valueBytes = data.copyOfRange(offset, offset + safeLength)
            offset += safeLength

            val children = if (isConstructed) {
                parse(valueBytes)
            } else {
                emptyList()
            }

            result.add(TlvNode(tagHex, safeLength, valueBytes, children))
        }
        return result
    }

    /**
     * Parses an EMV Data Object List (DOL), such as PDOL (9F38) or CDOL1 (8C),
     * into an ordered list of (tagHex, expectedLength) entries.
     */
    fun parseDol(dolBytes: ByteArray): List<Pair<String, Int>> {
        val entries = mutableListOf<Pair<String, Int>>()
        var offset = 0
        while (offset < dolBytes.size) {
            val tagStart = offset
            val b = dolBytes[offset].toInt() and 0xFF
            if (b == 0x00 || b == 0xFF) {
                offset++
                continue
            }
            offset++
            if ((b and 0x1F) == 0x1F) {
                while (offset < dolBytes.size && (dolBytes[offset].toInt() and 0x80) != 0) {
                    offset++
                }
                if (offset < dolBytes.size) offset++
            }
            val tagHex = HexUtil.toHex(dolBytes.copyOfRange(tagStart, offset))
            if (offset >= dolBytes.size) break

            val firstLenByte = dolBytes[offset].toInt() and 0xFF
            offset++
            val length: Int
            if ((firstLenByte and 0x80) == 0) {
                length = firstLenByte
            } else {
                val numBytes = firstLenByte and 0x7F
                if (numBytes == 0 || numBytes > 4) break
                var parsedLength = 0L
                var truncated = false
                for (i in 0 until numBytes) {
                    if (offset >= dolBytes.size) {
                        truncated = true
                        break
                    }
                    parsedLength = (parsedLength shl 8) or (dolBytes[offset].toInt() and 0xFF).toLong()
                    offset++
                }
                if (truncated || parsedLength > Int.MAX_VALUE) break
                length = parsedLength.toInt()
            }
            entries.add(tagHex to length)
        }
        return entries
    }
}
