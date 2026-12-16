
package com.threeenvolv.unityeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Leitor defensivo do cabeçalho SerializedFile.
 * Faz validações antes de interpretar os campos.
 */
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
            "Arquivo pequeno demais para um SerializedFile."
        }

        fun u32be(position: Int): Long {

            require(
                position >= 0 &&
                position.toLong() + 4 <= bytes.size.toLong()
            ) {
                "Cabeçalho SerializedFile truncado."
            }

            return ByteBuffer.wrap(bytes, position, 4)
                .order(ByteOrder.BIG_ENDIAN)
                .int.toLong() and 0xffffffffL
        }

        fun i64be(position: Int): Long {

            require(
                position >= 0 &&
                position.toLong() + 8 <= bytes.size.toLong()
            ) {
                "Campo de 64 bits fora dos limites."
            }

            return ByteBuffer.wrap(bytes, position, 8)
                .order(ByteOrder.BIG_ENDIAN)
                .long
        }

        var metadataSize = u32be(0)
        var fileSize = u32be(4)
        val formatVersion = u32be(8)
        var dataOffset = u32be(12)

        val endianByte = bytes[16].toInt() and 255

        var headerSize = 20

        require(formatVersion in 1..100) {
            "Versão de formato inválida: $formatVersion"
        }

        /*
         * Formatos modernos (v22+) possuem campos
         * estendidos de tamanho e offset.
         */
        if (formatVersion >= 22) {

            require(bytes.size >= 48) {
                "Cabeçalho SerializedFile v22 truncado."
            }

            metadataSize = u32be(20)
            fileSize = i64be(24)
            dataOffset = i64be(32)

            headerSize = 48
        }

        require(
            fileSize >= headerSize.toLong() &&
            fileSize <= bytes.size.toLong()
        ) {
            "Tamanho declarado não corresponde ao arquivo selecionado."
        }

        require(metadataSize <= fileSize) {
            "Tamanho dos metadados inválido."
        }

        require(
            dataOffset >= headerSize.toLong() &&
            dataOffset <= fileSize
        ) {
            "Offset dos dados fora dos limites."
        }

        val byteOrder = if (endianByte == 0) {
            ByteOrder.LITTLE_ENDIAN
        } else {
            ByteOrder.BIG_ENDIAN
        }

        var position = headerSize

        var unityVersion: String? = null
        var targetPlatform: Long? = null
        var enableTypeTree: Boolean? = null

        /*
         * Versão Unity em texto, terminada em zero.
         */
        if (formatVersion >= 7 && position < fileSize.toInt()) {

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
                position > start &&
                position - start <= 256
            ) {

                unityVersion = String(
                    bytes,
                    start,
                    position - start,
                    Charsets.UTF_8
                )

                position++
            }
        }

        /*
         * Plataforma de destino.
         */
        if (
            formatVersion >= 8 &&
            position.toLong() + 4 <= fileSize
        ) {

            targetPlatform = ByteBuffer.wrap(
                bytes,
                position,
                4
            ).order(byteOrder).int.toLong()

            position += 4
        }

        /*
         * Indicador de Type Tree.
         */
        if (
            formatVersion >= 13 &&
            position < fileSize.toInt()
        ) {

            enableTypeTree = bytes[position].toInt() != 0
        }

        return SerializedFileHeader(
            metadataSize = metadataSize,
            fileSize = fileSize,
            formatVersion = formatVersion,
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

