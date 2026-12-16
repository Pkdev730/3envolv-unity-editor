package com.threeenvolv.unityeditor

import java.io.File

object SerializedUiBridge {

    fun analisar(file: File): String {
        val parser = SerializedFileParser.fromFile(file.toPath())
        val res = parser.parse()

        if (res.error != null) return "Erro: ${res.error}"

        val sb = StringBuilder()
        sb.appendLine("Unity v${res.header.version} | bigIds=${res.bigIdEnabled}")
        sb.appendLine("metadata=${res.header.metadataSize} fileSize=${res.header.fileSize} dataOffset=${res.header.dataOffset}")
        sb.appendLine("Types: ${res.types.size}  Objects: ${res.objects.size}")
        sb.appendLine()
        sb.appendLine(String.format("%-20s %-8s %-9s %-10s %s", "PathID", "TypeID", "Size", "Offset", "ClassID"))
        res.objects.sortedBy { it.pathId }.forEach { o ->
            sb.appendLine(
                String.format(
                    "%-20d %-8d %-9d %-10d %s",
                    o.pathId,
                    o.typeId,
                    o.byteSize,
                    o.byteStart,
                    o.type?.classId?.toString() ?: "?"
                )
            )
        }
        return sb.toString()
    }

    fun analisarResumo(file: File): String {
        val parser = SerializedFileParser.fromFile(file.toPath())
        val res = parser.parse()
        if (res.error != null) return "Erro: ${res.error}"
        return "v${res.header.version} · Types=${res.types.size} · Objects=${res.objects.size}"
    }
}
