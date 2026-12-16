package com.threeenvolv.unityeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/**
 * Parser de SerializedFile (formatos 17–22).
 * Header alinhado ao SerializedFileInspector:
 *  v22:
 *    [16..19] endianByte
 *    [20..23] metadataSize (u32be)
 *    [24..31] fileSize (i64be)
 *    [32..39] dataOffset (i64be)
 *    headerSize = 48
 *  v17–21:
 *    [16..19] endianByte
 *    [20..23] metadataSize (u32be)
 *    [24..31] fileSize (i64be)
 *    [32..39] dataOffset (i64be)
 *    headerSize = 20 + endian/unused extras
 */
class SerializedFileParser(private val bytes: ByteArray) {

    data class Header(
        val version: Int,
        val metadataSize: Long,
        val fileSize: Long,
        val dataOffset: Long,
        val endian: ByteOrder,
        val headerSize: Int,
        val metadataStart: Int
    )

    data class TypeNode(
        val type: String,
        val name: String,
        val byteSize: Int,
        val index: Int,
        val isArray: Boolean,
        val metaFlag: Int,
        val level: Int,
        val children: List<TypeNode> = emptyList()
    )

    data class TypeEntry(
        val classId: Int,
        val isStripped: Boolean,
        val scriptIdHex: String?,
        val oldTypeHashHex: String,
        val nodeCount: Int,
        val typeTree: TypeNode?
    )

    data class ObjectEntry(
        val pathId: Long,
        val byteStart: Long,
        val byteSize: Int,
        val typeId: Int,
        val type: TypeEntry?
    )

    data class ParseResult(
        val header: Header,
        val types: List<TypeEntry>,
        val objects: List<ObjectEntry>,
        val bigIdEnabled: Boolean,
        val error: String? = null
    )

    private var pos = 0

    fun parse(): ParseResult {
        return try {
            pos = 0
            val header = readHeader()
            pos = header.metadataStart

            val (bigIds, types) = readTypes(header)
            val objects = readObjectTable(header, types)

            ParseResult(header, types, objects, bigIds)
        } catch (e: Exception) {
            ParseResult(
                Header(0, 0, 0, 0, ByteOrder.LITTLE_ENDIAN, 0, 0),
                emptyList(), emptyList(), false,
                "Erro: ${e.message}"
            )
        }
    }

    // ---------- Header ----------

    private fun readHeader(): Header {
        val version = readI32LE(8).let { if (it in 1..50) it else readI32LE(12) }
        val metadataSize: Long
        val fileSize: Long
        val dataOffset: Long
        val endianByte: Int
        val headerSize: Int

        if (version >= 22) {
            headerSize = 48
            metadataSize = readU32BE(20)
            fileSize = readI64BE(24)
            dataOffset = readI64BE(32)
            endianByte = bytes[16].toInt() and 0xFF
        } else {
            headerSize = 20
            endianByte = bytes[16].toInt() and 0xFF
            metadataSize = readU32BE(20)
            fileSize = readI64BE(24)
            dataOffset = readI64BE(32)
        }

        val order = if (endianByte == 1) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        return Header(version, metadataSize, fileSize, dataOffset, order, headerSize, headerSize)
    }

    // ---------- Types ----------

    private fun readTypes(h: Header): Pair<Boolean, List<TypeEntry>> {
        val buf = ByteBuffer.wrap(bytes)
            .order(if (h.endian == ByteOrder.BIG_ENDIAN) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        buf.position(pos)

        var bigIds = false
        if (h.version in 14..19) {
            bigIds = buf.get().toInt() != 0
        }

        val count = buf.int
        if (count <= 0 || count > 100_000) return false to emptyList()

        val list = ArrayList<TypeEntry>(count)
        for (i in 0 until count) {
            val classId = buf.int
            val isStripped = if (h.version >= 16) buf.get().toInt() != 0 else false
            var scriptId: String? = null
            if (h.version >= 11 && classId == 114) {
                val arr = ByteArray(16); buf.get(arr)
                scriptId = arr.joinToString("") { "%02x".format(it) }
            }
            val hash = ByteArray(16).also { buf.get(it) }
            val hashHex = hash.joinToString("") { "%02x".format(it) }

            val nodeCount = buf.int
            val tree = if (nodeCount in 1..100_000) readTypeTree(buf, nodeCount) else null
            list.add(TypeEntry(classId, isStripped, scriptId, hashHex, nodeCount, tree))
        }

        pos = buf.position()
        return bigIds to list
    }

    private fun readTypeTree(buf: ByteBuffer, nodeCount: Int): TypeNode? {
        val nodes = ArrayList<TypeNode>(nodeCount)
        for (i in 0 until nodeCount) {
            val type = readLenString(buf)
            val name = readLenString(buf)
            val byteSize = buf.int
            val index = buf.int
            val isArray = buf.get().toInt() != 0
            val metaFlag = buf.int
            val level = buf.int
            nodes.add(TypeNode(type, name, byteSize, index, isArray, metaFlag, level))
        }
        if (nodes.isEmpty()) return null
        return rebuildTree(nodes)
    }

    private fun readLenString(buf: ByteBuffer): String {
        val len = buf.int
        if (len <= 0 || len > 10_000) return ""
        val arr = ByteArray(len); buf.get(arr)
        return String(arr)
    }

    private fun rebuildTree(nodes: List<TypeNode>): TypeNode {
        val root = nodes[0]
        val stack = ArrayList<Pair<TypeNode, MutableList<TypeNode>>>()
        stack.add(root to ArrayList())
        for (i in 1 until nodes.size) {
            val n = nodes[i]
            while (stack.isNotEmpty() && stack.last().first.level >= n.level) {
                stack.removeAt(stack.size - 1)
            }
            if (stack.isNotEmpty()) {
                stack.last().second.add(n)
                stack.add(n to ArrayList())
            }
        }
        fun rebuild(node: TypeNode): TypeNode {
            val ch = (node.children as? MutableList<TypeNode>)
                ?.map { rebuild(it) } ?: emptyList()
            return node.copy(children = ch)
        }
        return rebuild(root)
    }

    // ---------- Object Table ----------

    private fun readObjectTable(h: Header, types: List<TypeEntry>): List<ObjectEntry> {
        val buf = ByteBuffer.wrap(bytes)
            .order(if (h.endian == ByteOrder.BIG_ENDIAN) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        buf.position(pos)

        val count = buf.int
        if (count <= 0 || count > 10_000_000) return emptyList()

        val list = ArrayList<ObjectEntry>(count)
        for (i in 0 until count) {
            val pathId = buf.long
            val byteStart = buf.long
            val byteSize = buf.int
            val typeId = buf.int
            val type = if (typeId in types.indices) types[typeId] else null
            list.add(ObjectEntry(pathId, byteStart, byteSize, typeId, type))
        }

        pos = buf.position()
        return list
    }

    // ---------- Primitivos ----------

    private fun readI32LE(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
        ((bytes[off + 1].toInt() and 0xFF) shl 8) or
        ((bytes[off + 2].toInt() and 0xFF) shl 16) or
        ((bytes[off + 3].toInt() and 0xFF) shl 24)

    private fun readU32BE(off: Int): Long =
        ((bytes[off].toLong() and 0xFF) shl 24) or
        ((bytes[off + 1].toLong() and 0xFF) shl 16) or
        ((bytes[off + 2].toLong() and 0xFF) shl 8) or
        (bytes[off + 3].toLong() and 0xFF)

    private fun readI64BE(off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (bytes[off + i].toLong() and 0xFF)
        return v
    }

    companion object {
        fun fromFile(path: Path): SerializedFileParser =
            SerializedFileParser(Files.readAllBytes(path))
    }
}
