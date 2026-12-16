
package com.threeenvolv.unityeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Leitor defensivo do cabeçalho SerializedFile. */
data class SerializedFileHeader(
    val metadataSize: Long,
    val fileSize: Long,
    val formatVersion: Long,
    val dataOffset: Long,
    val endian: String,
    val unityVersion: String?,
    val targetPlatform: Long?,
    val enableTypeTree: Boolean?,
    val headerSize: Int
)

object SerializedFileInspector {

    fun inspect(bytes: ByteArray): SerializedFileHeader {
        require(bytes.size >= 16) {
            "Arquivo pequeno demais para um SerializedFile."
        }

        fun u32be(p: Int): Long {
            require(p >= 0 && p + 4 <= bytes.size) {
                "Cabeçalho SerializedFile truncado."
            }

            return ByteBuffer.wrap(bytes, p, 4)
                .order(ByteOrder.BIG_ENDIAN)
                .int.toLong() and 0xffffffffL
        }

        var metadata = u32be(0)
        var fileSize = u32be(4)
        var version = u32be(8)
        var dataOffset = u32be(12)

        var headerSize = 16

        require(bytes.size >= 20) {
            "Cabeçalho estendido truncado."
        }

        var endianByte = bytes[16].toInt() and 255
        headerSize = 20

        // Unity SerializedFile usa cabeçalho estendido para versões modernas (>=22).
        if (version >= 22) {
            require(bytes.size >= 48) {
                "Cabeçalho v22 truncado."
            }

            metadata = u32be(20)
            fileSize = readLongBE(bytes, 24)
            dataOffset = readLongBE(bytes, 32)
            version = u32be(40)

            endianByte = bytes[16].toInt() and 255
            headerSize = 48
        }

        require(version in 1..100) {
            "Versão de formato inválida: $version"
        }

        require(fileSize in headerSize.toLong()..bytes.size.toLong()) {
            "Tamanho declarado não corresponde ao arquivo selecionado."
        }

        require(
            metadata <= fileSize &&
            dataOffset in headerSize.toLong()..fileSize
        ) {
            "Offsets do cabeçalho fora dos limites."
        }

        val order = if (endianByte == 0) {
            ByteOrder.LITTLE_ENDIAN
        } else {
            ByteOrder.BIG_ENDIAN
        }

        var p = headerSize
        var unity: String? = null
        var platform: Long? = null
        var typeTree: Boolean? = null

        if (version >= 7 && p < bytes.size) {
            // Procura o terminador nulo sem usar indexOf com parâmetros inválidos.
            var end = p

            while (end < bytes.size && bytes[end] != 0.toByte()) {
                end++
            }

            if (end < bytes.size && end > p && end - p <= 256) {
                unity = String(bytes, p, end - p, Charsets.UTF_8)
                p = end + 1
            }
        }

        if (version >= 8 && p + 4 <= bytes.size) {
            platform = ByteBuffer.wrap(bytes, p, 4)
                .order(order)
                .int.toLong()

            p += 4
        }

        if (version >= 13 && p < bytes.size) {
            typeTree = bytes[p].toInt() != 0
        }

        return SerializedFileHeader(
            metadata,
            fileSize,
            version,
            dataOffset,
            if (endianByte == 0) "Little-endian" else "Big-endian",
            unity,
            platform,
            typeTree,
            headerSize
        )
    }

    private fun readLongBE(b: ByteArray, p: Int): Long {
        return ByteBuffer.wrap(b, p, 8)
            .order(ByteOrder.BIG_ENDIAN)
            .long
    }
}
