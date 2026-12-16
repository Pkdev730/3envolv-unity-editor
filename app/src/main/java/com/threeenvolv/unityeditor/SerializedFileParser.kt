package com.threeenvolv.unityeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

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
        val className: String,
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
        val type: TypeEntry?,
        val name: String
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
            val buffer = ByteBuffer.wrap(bytes)
                .order(if (header.endian == ByteOrder.BIG_ENDIAN) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
            buffer.position(pos)

            val (bigIds, types) = readTypes(header, buffer)
            val objects = readObjectTable(header, buffer, types)

            ParseResult(header, types, objects, bigIds)
        } catch (e: Exception) {
            ParseResult(
                Header(0, 0, 0, 0, ByteOrder.LITTLE_ENDIAN, 0, 0),
                emptyList(), emptyList(), false,
                "Erro: ${e.message}"
            )
        }
    }

    private fun readHeader(): Header {
        val versionBe = readI32BE(8)
        val version = if (versionBe in 1..50) versionBe else readI32LE(8)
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

    private fun readTypes(h: Header, buffer: ByteBuffer): Pair<Boolean, List<TypeEntry>> {
        var bigIds = false
        if (h.version in 14..19) {
            bigIds = buffer.get().toInt() != 0
        }

        val count = buffer.int
        if (count <= 0 || count > 100_000) return false to emptyList()

        val list = ArrayList<TypeEntry>(count)
        for (i in 0 until count) {
            val classId = buffer.int
            val isStripped = if (h.version >= 16) buffer.get().toInt() != 0 else false
            var scriptId: String? = null
            if (h.version >= 11 && classId == 114) {
                val arr = ByteArray(16); buffer.get(arr)
                scriptId = arr.joinToString("") { "%02x".format(it) }
            }
            val hash = ByteArray(16).also { buffer.get(it) }
            val hashHex = hash.joinToString("") { "%02x".format(it) }

            val nodeCount = buffer.int
            val tree = if (nodeCount in 1..100_000) readTypeTree(buffer, nodeCount) else null
            list.add(TypeEntry(classId, classNameFor(classId), isStripped, scriptId, hashHex, nodeCount, tree))
        }

        pos = buffer.position()
        return bigIds to list
    }

    private fun readTypeTree(buffer: ByteBuffer, nodeCount: Int): TypeNode? {
        val nodes = ArrayList<TypeNode>(nodeCount)
        for (i in 0 until nodeCount) {
            val type = readLenString(buffer)
            val name = readLenString(buffer)
            val byteSize = buffer.int
            val index = buffer.int
            val isArray = buffer.get().toInt() != 0
            val metaFlag = buffer.int
            val level = buffer.int
            nodes.add(TypeNode(type, name, byteSize, index, isArray, metaFlag, level))
        }
        if (nodes.isEmpty()) return null
        return rebuildTree(nodes)
    }

    private fun readLenString(buffer: ByteBuffer): String {
        val len = buffer.int
        if (len <= 0 || len > 10_000) return ""
        val arr = ByteArray(len); buffer.get(arr)
        return String(arr, Charsets.UTF_8)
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
            val ch = (node.children as? MutableList<TypeNode>)?.map { rebuild(it) } ?: emptyList()
            return node.copy(children = ch)
        }
        return rebuild(root)
    }

    private fun readObjectTable(h: Header, buffer: ByteBuffer, types: List<TypeEntry>): List<ObjectEntry> {
        val count = buffer.int
        if (count <= 0 || count > 10_000_000) return emptyList()

        val list = ArrayList<ObjectEntry>(count)
        for (i in 0 until count) {
            val pathId = buffer.long
            val byteStart = buffer.long
            val byteSize = buffer.int
            val typeId = buffer.int
            val type = if (typeId in types.indices) types[typeId] else null

            val name = try {
                if (type?.typeTree != null) {
                    readNameFromObject(h, byteStart, type.typeTree)
                } else {
                    "Unnamed"
                }
            } catch (_: Exception) {
                "Unnamed"
            }
            list.add(ObjectEntry(pathId, byteStart, byteSize, typeId, type, name))
        }

        pos = buffer.position()
        return list
    }

    private fun readNameFromObject(
        h: Header,
        byteStart: Long,
        tree: TypeNode
    ): String {
        if (tree.children.isEmpty()) return "Unnamed"
        val nameNode = tree.children.firstOrNull { it.name == "m_Name" } ?: return "Unnamed"
        val dataOffset = h.dataOffset.toInt() + byteStart.toInt()
        if (dataOffset < 0 || dataOffset + 4 > bytes.size) return "Unnamed"
        val size = ByteBuffer.wrap(bytes, dataOffset, 4)
            .order(h.endian).int
        if (size <= 0 || size > 256 || dataOffset + 4 + size > bytes.size) return "Unnamed"
        return String(bytes, dataOffset + 4, size, Charsets.UTF_8)
    }

    private fun readI32LE(off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
        ((bytes[off + 1].toInt() and 0xFF) shl 8) or
        ((bytes[off + 2].toInt() and 0xFF) shl 16) or
        ((bytes[off + 3].toInt() and 0xFF) shl 24)

    private fun readI32BE(off: Int): Int =
        ((bytes[off].toInt() and 0xFF) shl 24) or
        ((bytes[off + 1].toInt() and 0xFF) shl 16) or
        ((bytes[off + 2].toInt() and 0xFF) shl 8) or
        (bytes[off + 3].toInt() and 0xFF)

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
        fun classNameFor(classId: Int): String = when (classId) {
            1 -> "GameObject"
            4 -> "Transform"
            20 -> "Camera"
            21 -> "Material"
            23 -> "MeshRenderer"
            33 -> "MeshFilter"
            43 -> "Mesh"
            48 -> "Shader"
            49 -> "TextAsset"
            74 -> "AnimationClip"
            83 -> "AudioClip"
            84 -> "AudioListener"
            89 -> "Cubemap"
            95 -> "Animator"
            111 -> "Animation"
            114 -> "MonoBehaviour"
            115 -> "MonoScript"
            128 -> "Font"
            142 -> "AssetBundle"
            213 -> "Sprite"
            687078895 -> "SpriteAtlas"
            else -> "Class_$classId"
        }

        fun fromFile(path: Path): SerializedFileParser =
            SerializedFileParser(Files.readAllBytes(path))
    }
}
