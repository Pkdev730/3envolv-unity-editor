package com.threeenvolv.unityeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder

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

        require(bytes.size >= 20) {
            "Arquivo pequeno demais para SerializedFile."
        }

        fun check(position: Int, length: Int) {
            require(
                position >= 0 &&
                length >= 0 &&
                position.toLong() + length <= bytes.size.toLong()
            ) {
                "Campo fora dos limites do arquivo."
            }
        }

        fun u32be(position: Int): Long {
            check(position, 4)

            return ByteBuffer.wrap(bytes, position, 4)
                .order(ByteOrder.BIG_ENDIAN)
                .int.toLong() and 0xffffffffL
        }

        fun i64be(position: Int): Long {
            check(position, 8)

            return ByteBuffer.wrap(bytes, position, 8)
                .order(ByteOrder.BIG_ENDIAN)
                .long
        }

        fun readInt(position: Int, order: ByteOrder): Long {
            check(position, 4)

            return ByteBuffer.wrap(bytes, position, 4)
                .order(order)
                .int.toLong()
        }

        var metadataSize = u32be(0)
        var fileSize = u32be(4)

        val version = u32be(8)
        var dataOffset = u32be(12)

        require(version in 1..50) {
            "Versão SerializedFile desconhecida: $version"
        }

        val headerSize: Int
        val endianByte: Int

        if (version >= 22) {

            check(0, 48)

            headerSize = 48

            metadataSize = u32be(20)
            fileSize = i64be(24)
            dataOffset = i64be(32)

            endianByte = bytes[16].toInt() and 255

        } else {

            headerSize = 20

            if (version >= 9) {

                endianByte = bytes[16].toInt() and 255

            } else {

                // Formato antigo: endian fica antes dos metadados.
                if (fileSize == 0xffffffffL) {
                    fileSize = bytes.size.toLong()
                }

                val metadataStart = fileSize - metadataSize

                require(
                    metadataStart > headerSize &&
                    metadataStart <= bytes.size
                ) {
                    "Posição dos metadados antigos inválida."
                }

                endianByte =
                    bytes[(metadataStart - 1).toInt()].toInt() and 255
            }
        }

        require(endianByte == 0 || endianByte == 1) {
            "Indicador Endian inválido: $endianByte"
        }

        if (fileSize == 0xffffffffL) {
            fileSize = bytes.size.toLong()
        }

        require(
            fileSize >= headerSize.toLong() &&
            fileSize <= bytes.size.toLong()
        ) {
            "Tamanho declarado incompatível com o arquivo."
        }

        require(
            metadataSize <= fileSize
        ) {
            "Tamanho dos metadados inválido."
        }

        require(
            dataOffset >= headerSize.toLong() &&
            dataOffset <= fileSize
        ) {
            "Data Offset inválido."
        }

        val byteOrder = if (endianByte == 0) {
            ByteOrder.LITTLE_ENDIAN
        } else {
            ByteOrder.BIG_ENDIAN
        }

        var unityVersion: String? = null
        var targetPlatform: Long? = null
        var enableTypeTree: Boolean? = null

        // Os metadados antigos ficam em posição diferente.
        // A interpretação completa será feita pelo parser específico.
        if (version >= 9) {

            var position = headerSize

            if (version >= 7) {

                val start = position

                while (
                    position < fileSize.toInt() &&
                    position - start <= 256 &&
                    bytes[position].toInt() != 0
                ) {
                    position++
                }

                if (
                    position < fileSize.toInt() &&
                    position > start
                ) {
                    unityVersion = String(
                        bytes,
                        start,
                        position - start,
                        Charsets.US_ASCII
                    )

                    position++
                }
            }

            if (
                version >= 8 &&
                position.toLong() + 4 <= fileSize
            ) {
                targetPlatform = readInt(position, byteOrder)
                position += 4
            }

            if (
                version >= 13 &&
                position < fileSize.toInt()
            ) {
                enableTypeTree =
                    bytes[position].toInt() != 0
            }
        }

        return SerializedFileHeader(
            metadataSize = metadataSize,
            fileSize = fileSize,
            formatVersion = version,
            dataOffset = dataOffset,
            endian = if (endianByte == 0) {
                "Little-endian"
            } else {
                "Big-endian"
            },
            unityVersion = unityVersion,
            targetPlatform = targetPlatform,
            enableTypeTree = enableTypeTree,
            headerSize = headerSize
        )
    }
}
