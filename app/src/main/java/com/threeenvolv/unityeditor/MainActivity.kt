
package com.threeenvolv.unityeditor

import android.app.Activity
import android.os.Bundle
import android.net.Uri
import android.content.Intent
import android.graphics.Color
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.app.AlertDialog
import android.view.View
import android.widget.*
import android.provider.OpenableColumns
import net.jpountz.lz4.LZ4Factory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class BundleNode(
    val offset: Long,
    val size: Long,
    val flags: Int,
    val path: String
)

data class StorageBlock(
    val uncompressedSize: Int,
    val compressedSize: Int,
    val flags: Int
)

class UnityFsParser(private val data: ByteArray) {

    private var pos = 0

    private fun need(n: Int) {
        require(n >= 0 && pos.toLong() + n <= data.size.toLong()) {
            "Cabeçalho truncado."
        }
    }

    private fun i32(): Int {
        need(4)
        val value = ByteBuffer.wrap(data, pos, 4)
            .order(ByteOrder.BIG_ENDIAN).int
        pos += 4
        return value
    }

    private fun i64(): Long {
        need(8)
        val value = ByteBuffer.wrap(data, pos, 8)
            .order(ByteOrder.BIG_ENDIAN).long
        pos += 8
        return value
    }

    private fun cstr(): String {
        val start = pos

        while (pos < data.size && data[pos].toInt() != 0) {
            pos++
        }

        need(1)

        val value = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
            .decode(java.nio.ByteBuffer.wrap(data, start, pos - start))
            .toString()

        pos++
        return value
    }

    private fun u16(a: ByteArray, p: Int): Int {
        require(p >= 0 && p + 2 <= a.size) {
            "Campo de 16 bits fora dos limites."
        }

        return ((a[p].toInt() and 255) shl 8) or
            (a[p + 1].toInt() and 255)
    }

    private fun u32(a: ByteArray, p: Int): Long {
        require(p >= 0 && p + 4 <= a.size) {
            "Campo de 32 bits fora dos limites."
        }

        return ByteBuffer.wrap(a, p, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .int.toLong() and 0xffffffffL
    }

    data class Parsed(
        val version: Int,
        val player: String,
        val engine: String,
        val bundleSize: Long,
        val flags: Int,
        val dataStart: Int,
        val blocks: List<StorageBlock>,
        val nodes: List<BundleNode>,
        val metadataCompression: Int
    )

    fun parse(): Parsed {

        val signature = cstr()

        require(signature == "UnityFS") {
            "Assinatura '$signature' não é UnityFS."
        }

        val version = i32()
        val player = cstr()
        val engine = cstr()
        val bundleSize = i64()

        val compressedInfoSize = i32()
        val uncompressedInfoSize = i32()
        val flags = i32()

        require(version in 6..10) {
            "Versão UnityFS $version não suportada."
        }

        require(bundleSize in 1..data.size.toLong()) {
            "Tamanho declarado do bundle inválido."
        }

        require(
            compressedInfoSize > 0 &&
            compressedInfoSize <= data.size - pos
        ) {
            "Tamanho dos metadados comprimidos inválido."
        }

        require(uncompressedInfoSize in 20..(64 * 1024 * 1024)) {
            "Tamanho dos metadados descomprimidos inválido."
        }

        val infoAtEnd = (flags and 0x80) != 0

        val infoStart = if (infoAtEnd) {
            data.size - compressedInfoSize
        } else {
            if ((flags and 0x200) != 0) {
                (pos + 15) and -16
            } else {
                pos
            }
        }

        require(
            infoStart >= pos &&
            infoStart + compressedInfoSize <= data.size
        ) {
            "Metadados fora dos limites."
        }

        val info = decompress(
            data.copyOfRange(
                infoStart,
                infoStart + compressedInfoSize
            ),
            uncompressedInfoSize,
            flags and 0x3f
        )

        var q = 0

        fun qNeed(n: Int) {
            require(n >= 0 && q.toLong() + n <= info.size.toLong()) {
                "Diretório UnityFS truncado."
            }
        }

        // Hash do diretório.
        qNeed(16)
        q += 16

        // Quantidade de blocos.
        qNeed(4)

        val blockCount = ByteBuffer.wrap(info, q, 4)
            .order(ByteOrder.BIG_ENDIAN).int

        q += 4

        require(blockCount in 0..100000) {
            "Quantidade de blocos inválida."
        }

        val blocks = ArrayList<StorageBlock>(blockCount)

        repeat(blockCount) {

            qNeed(10)

            val uncompressed = u32(info, q).toInt()
            val compressed = u32(info, q + 4).toInt()
            val blockFlags = u16(info, q + 8)

            q += 10

            require(uncompressed >= 0 && compressed >= 0) {
                "Tamanho de bloco inválido."
            }

            blocks.add(
                StorageBlock(
                    uncompressed,
                    compressed,
                    blockFlags
                )
            )
        }

        // Quantidade de arquivos.
        qNeed(4)

        val nodeCount = ByteBuffer.wrap(info, q, 4)
            .order(ByteOrder.BIG_ENDIAN).int

        q += 4

        require(nodeCount in 0..200000) {
            "Quantidade de arquivos inválida."
        }

        val nodes = ArrayList<BundleNode>(nodeCount)

        repeat(nodeCount) {

            qNeed(20)

            val offset = ByteBuffer.wrap(info, q, 8)
                .order(ByteOrder.BIG_ENDIAN).long

            q += 8

            val size = ByteBuffer.wrap(info, q, 8)
                .order(ByteOrder.BIG_ENDIAN).long

            q += 8

            val nodeFlags = ByteBuffer.wrap(info, q, 4)
                .order(ByteOrder.BIG_ENDIAN).int

            q += 4

            val start = q

            while (q < info.size && info[q].toInt() != 0) {
                q++
            }

            qNeed(1)

            val path = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
                .decode(java.nio.ByteBuffer.wrap(info, start, q - start))
                .toString()

            q++

            require(
                offset >= 0 &&
                size >= 0 &&
                offset <= 512L * 1024 * 1024 &&
                size <= 512L * 1024 * 1024 &&
                offset + size <= 512L * 1024 * 1024
            ) {
                "Entrada fora do limite seguro."
            }

            nodes.add(
                BundleNode(
                    offset,
                    size,
                    nodeFlags,
                    path
                )
            )
        }

        var dataStart = if (infoAtEnd) {
            pos
        } else {
            infoStart + compressedInfoSize
        }

        // Alinhamento dos dados, quando indicado.
        if ((flags and 0x200) != 0) {
            dataStart = (dataStart + 15) and -16
        }

        require(dataStart in 0..data.size) {
            "Início dos dados inválido."
        }

        val totalCompressed = blocks.sumOf {
            it.compressedSize.toLong()
        }

        require(
            dataStart.toLong() + totalCompressed <= data.size.toLong()
        ) {
            "Blocos de dados ultrapassam o tamanho do arquivo."
        }

        return Parsed(
            version,
            player,
            engine,
            bundleSize,
            flags,
            dataStart,
            blocks,
            nodes,
            flags and 0x3f
        )
    }

    fun extractNode(
        parsed: Parsed,
        node: BundleNode
    ): ByteArray {

        require(node.size <= 64L * 1024 * 1024) {
            "Asset maior que 64 MB: limite desta versão."
        }

        val end = node.offset + node.size

        val output = ByteArrayOutputStream()

        var sourcePosition = parsed.dataStart
        var logicalPosition = 0L
        var copied = 0L

        for (block in parsed.blocks) {

            val compressedSize = block.compressedSize
            val uncompressedSize = block.uncompressedSize

            require(
                sourcePosition.toLong() + compressedSize <= data.size.toLong()
            ) {
                "Bloco truncado."
            }

            val raw = decompress(
                data.copyOfRange(
                    sourcePosition,
                    sourcePosition + compressedSize
                ),
                uncompressedSize,
                block.flags and 0x3f
            )

            val blockStart = logicalPosition
            val blockEnd = logicalPosition + uncompressedSize

            val from = maxOf(node.offset, blockStart)
            val to = minOf(end, blockEnd)

            if (to > from) {

                val start = (from - blockStart).toInt()
                val length = (to - from).toInt()

                output.write(raw, start, length)

                copied += length
            }

            logicalPosition = blockEnd
            sourcePosition += compressedSize

            if (logicalPosition >= end) {
                break
            }
        }

        require(copied == node.size) {
            "Não foi possível reconstruir todos os bytes do Asset."
        }

        return output.toByteArray()
    }

    private fun decompress(
        src: ByteArray,
        expected: Int,
        mode: Int
    ): ByteArray {

        require(expected >= 0) {
            "Tamanho descomprimido inválido."
        }

        if (mode == 0) {

            require(src.size == expected) {
                "Bloco sem compressão com tamanho divergente."
            }

            return src
        }

        if (mode == 2 || mode == 3) {

            val output = ByteArray(expected)

            val written = LZ4Factory.fastestInstance()
                .safeDecompressor()
                .decompress(
                    src,
                    0,
                    src.size,
                    output,
                    0,
                    output.size
                )

            require(written == expected) {
                "Tamanho descomprimido LZ4 inesperado."
            }

            return output
        }

        throw IllegalArgumentException(
            if (mode == 1) {
                "Compressão LZMA ainda não suportada."
            } else {
                "Tipo de compressão $mode não suportado."
            }
        )
    }
}

class MainActivity : Activity() {

    private var selectedUri: Uri? = null
    private var selectedName = "Nenhum arquivo selecionado"
    private var selectedSize = -1L

    private var parsed: UnityFsParser.Parsed? = null
    private var parser: UnityFsParser? = null

    private var pendingExport: ByteArray? = null
    private var pendingName = "asset.bin"

    private lateinit var fileName: TextView
    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var nodeList: LinearLayout
    private lateinit var exportButton: Button
    private lateinit var assetInfo: TextView

    private var selectedNode: BundleNode? = null
    private var selectedAssetBytes: ByteArray? = null

    private val bg = Color.rgb(9, 13, 18)
    private val muted = Color.rgb(150, 165, 180)
    private val green = Color.rgb(32, 229, 138)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = bg
        window.navigationBarColor = bg

        buildScreen()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun label(
        textValue: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ): TextView {

        return TextView(this).apply {
            text = textValue
            textSize = size
            setTextColor(color)

            if (bold) {
                setTypeface(
                    typeface,
                    android.graphics.Typeface.BOLD
                )
            }
        }
    }

    private fun space(parent: LinearLayout, height: Int) {
        parent.addView(
            View(this),
            LinearLayout.LayoutParams(1, dp(height))
        )
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(15), dp(15), dp(15))
            background = getDrawable(R.drawable.panel)
        }
    }

    private fun button(textValue: String): Button {
        return Button(this).apply {
            text = textValue
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = getDrawable(R.drawable.action_button)

            layoutParams = LinearLayout.LayoutParams(
                -1,
                dp(48)
            ).apply {
                topMargin = dp(10)
            }
        }
    }

    private fun buildScreen() {

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(20), dp(18), dp(16))
        }

        val scroll = ScrollView(this)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        scroll.addView(body)

        root.addView(
            scroll,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        body.addView(label("3ENVOLV", 13f, green, true))
        body.addView(label("UNITY EDITOR", 27f, Color.WHITE, true))
        body.addView(
            label(
                "BUNDLE & ASSET INSPECTOR  •  v0.5.0",
                10f,
                muted
            )
        )

        space(body, 18)

        val file = card()

        file.addView(label("PROJETO ATUAL", 11f, green, true))

        fileName = label(
            selectedName,
            15f,
            Color.WHITE,
            true
        )

        file.addView(fileName)

        file.addView(
            button("ABRIR BUNDLE").apply {
                setOnClickListener {
                    openFile()
                }
            }
        )

        body.addView(file)

        space(body, 12)

        val result = card()

        result.addView(
            label("BUNDLE INSPECTOR", 11f, green, true)
        )

        status = label(
            "Aguardando arquivo…",
            14f,
            Color.WHITE,
            true
        )

        details = label(
            "Selecione um bundle UnityFS para analisar.",
            12f,
            muted
        )

        result.addView(status)

        space(result, 6)

        result.addView(details)

        result.addView(
            button("LER E LISTAR ASSETS").apply {
                setOnClickListener {
                    inspect()
                }
            }
        )

        body.addView(result)

        space(body, 12)

        val assets = card()

        assets.addView(
            label("ASSET BROWSER", 11f, green, true)
        )

        assets.addView(
            label(
                "Toque em um item para selecioná-lo.",
                12f,
                muted
            )
        )

        nodeList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        assets.addView(nodeList)

        assetInfo = label(
            "Nenhum Asset selecionado.",
            12f,
            muted
        )

        assets.addView(assetInfo)

        assets.addView(
            button("ANALISAR / VISUALIZAR ASSET").apply {
                setOnClickListener {
                    analyzeSelected()
                }
            }
        )

        exportButton = button("EXPORTAR ASSET SELECIONADO").apply {
            isEnabled = false
            alpha = 0.4f

            setOnClickListener {
                prepareExport()
            }
        }

        assets.addView(exportButton)
        body.addView(assets)

        space(body, 14)

        body.addView(
            label(
                "Processamento local • Nenhum arquivo é enviado.",
                10f,
                muted
            )
        )

        setContentView(root)
    }

    private fun openFile() {

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }

        startActivityForResult(intent, 100)
    }

    @Deprecated("Compatibility")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {

        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == 100 && resultCode == RESULT_OK) {

            val uri = data?.data ?: return

            selectedUri = uri

            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }

            selectedName = queryName(uri)
            selectedSize = querySize(uri)

            fileName.text = selectedName
            status.text = "Arquivo selecionado"

            details.text =
                "Tamanho: ${human(selectedSize)}.\n" +
                "Toque em LER E LISTAR ASSETS."

            parsed = null
            parser = null

            nodeList.removeAllViews()

            selectedNode = null
            selectedAssetBytes = null

            assetInfo.text = "Nenhum Asset selecionado."

            exportButton.isEnabled = false
            exportButton.alpha = 0.4f
        }

        if (requestCode == 101 && resultCode == RESULT_OK) {

            val uri = data?.data ?: return

            try {

                val bytes = pendingExport ?: return

                contentResolver.openOutputStream(uri)?.use {
                    it.write(bytes)
                } ?: error("Não foi possível salvar.")

                Toast.makeText(
                    this,
                    "Asset exportado!",
                    Toast.LENGTH_LONG
                ).show()

            } catch (e: Exception) {

                Toast.makeText(
                    this,
                    e.message ?: "Falha ao exportar",
                    Toast.LENGTH_LONG
                ).show()

            } finally {
                pendingExport = null
            }
        }
    }

    private fun queryName(uri: Uri): String {

        var name = uri.lastPathSegment ?: "bundle"

        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use {

            if (it.moveToFirst()) {
                name = it.getString(0) ?: name
            }
        }

        return name
    }

    private fun querySize(uri: Uri): Long {

        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use {

            if (it.moveToFirst()) {
                return it.getLong(0)
            }
        }

        return -1
    }

    private fun human(size: Long): String {

        return when {
            size < 0 -> "desconhecido"
            size < 1024 -> "$size B"
            size < 1048576 -> "%.2f KB".format(size / 1024.0)
            else -> "%.2f MB".format(size / 1048576.0)
        }
    }

    private fun inspect() {

        val uri = selectedUri ?: return

        try {

            status.text = "Lendo bundle…"

            val bytes = contentResolver
                .openInputStream(uri)
                ?.use { it.readBytes() }
                ?: error("Não foi possível abrir.")

            require(bytes.size <= 512 * 1024 * 1024) {
                "Bundle acima do limite de 512 MB."
            }

            val newParser = UnityFsParser(bytes)
            val result = newParser.parse()

            parser = newParser
            parsed = result

            nodeList.removeAllViews()

            selectedNode = null
            selectedAssetBytes = null

            exportButton.isEnabled = false
            exportButton.alpha = 0.4f

            status.text = "UnityFS • ${result.nodes.size} entradas"

            details.text =
                "Versão: ${result.version}\n" +
                "Player: ${result.player}\n" +
                "Engine: ${result.engine}\n" +
                "Blocos: ${result.blocks.size}\n" +
                "Tamanho: ${human(result.bundleSize)}"

            result.nodes.forEach { node ->

                val row = TextView(this).apply {

                    text =
                        "${node.path}\n" +
                        "${human(node.size)}  •  offset ${node.offset}"

                    textSize = 12f
                    setTextColor(Color.WHITE)

                    setPadding(
                        dp(10),
                        dp(10),
                        dp(10),
                        dp(10)
                    )

                    setOnClickListener {

                        selectedNode = node
                        selectedAssetBytes = null

                        assetInfo.text =
                            "Selecionado: ${node.path}\n" +
                            "Toque em ANALISAR / VISUALIZAR ASSET."

                        exportButton.isEnabled = true
                        exportButton.alpha = 1f

                        Toast.makeText(
                            this@MainActivity,
                            "Selecionado: ${node.path}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                nodeList.addView(row)

                nodeList.addView(
                    View(this).apply {
                        setBackgroundColor(
                            Color.rgb(42, 54, 67)
                        )
                    },
                    LinearLayout.LayoutParams(-1, dp(1))
                )
            }

        } catch (e: Exception) {

            status.text = "Falha na leitura"
            details.text = "${e.javaClass.name}\n${e.message}\n${e.stackTraceToString()}"

            parsed = null
            parser = null

            nodeList.removeAllViews()
        }
    }

    private fun analyzeSelected() {

        val node = selectedNode ?: return
        val parsedBundle = parsed ?: return
        val currentParser = parser ?: return

        try {

            status.text = "Analisando Asset…"

            val bytes = currentParser.extractNode(
                parsedBundle,
                node
            )

            selectedAssetBytes = bytes

            val kind = detectFormat(bytes, node.path)

            assetInfo.text =
                "Arquivo: ${node.path.substringAfterLast('/')}\n" +
                "Formato identificado: $kind\n" +
                "Tamanho extraído: ${human(bytes.size.toLong())}"

            status.text = "Análise concluída"

            if (kind.contains("SerializedFile")) {

                try {

                    val header = SerializedFileInspector.inspect(bytes)

                    val extra =
                        "\n\nSERIALIZEDFILE\n" +
                        "Formato: ${header.formatVersion}\n" +
                        "Unity: ${header.unityVersion ?: "não identificado"}\n" +
                        "Plataforma: ${header.targetPlatform ?: "não identificada"}\n" +
                        "Endian: ${header.endian}\n" +
                        "Metadata: ${human(header.metadataSize)}\n" +
                        "Data offset: ${header.dataOffset}\n" +
                        "Type tree: ${header.enableTypeTree ?: "não identificado"}"

                    assetInfo.text = assetInfo.text.toString() + extra

                    status.text = "Cabeçalho SerializedFile interpretado"

                } catch (e: Exception) {

                    assetInfo.text =
                        assetInfo.text.toString() +
                        "\n\nCabeçalho não validado: ${e.message}"
                }
            }

            if (
                kind.startsWith("Imagem PNG") ||
                kind.startsWith("Imagem JPEG") ||
                kind.startsWith("Imagem WebP") ||
                kind.startsWith("Imagem BMP") ||
                kind.startsWith("Imagem GIF")
            ) {

                val bitmap = BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size
                )

                if (bitmap != null) {

                    val preview = ImageView(this).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER

                        setPadding(
                            dp(8),
                            dp(8),
                            dp(8),
                            dp(8)
                        )
                    }

                    AlertDialog.Builder(this)
                        .setTitle(
                            "Pré-visualização • " +
                            "${bitmap.width} × ${bitmap.height}"
                        )
                        .setView(preview)
                        .setPositiveButton("FECHAR", null)
                        .show()

                } else {

                    Toast.makeText(
                        this,
                        "Formato reconhecido, mas não foi possível decodificar a imagem.",
                        Toast.LENGTH_LONG
                    ).show()
                }

            } else if (
                kind.contains("Texture2D") ||
                kind.contains("SerializedFile")
            ) {

                Toast.makeText(
                    this,
                    "Estrutura Unity detectada. A decodificação interna ainda será implementada.",
                    Toast.LENGTH_LONG
                ).show()
            }

        } catch (e: Exception) {

            status.text = "Falha na análise"
            assetInfo.text = e.message ?: "Erro desconhecido"
        }
    }

    private fun detectFormat(
        bytes: ByteArray,
        path: String
    ): String {

        fun u(index: Int): Int {
            return bytes[index].toInt() and 255
        }

        val extension = path
            .substringAfterLast('.', "")
            .lowercase()

        if (
            bytes.size >= 8 &&
            u(0) == 137 &&
            u(1) == 80 &&
            u(2) == 78 &&
            u(3) == 71
        ) {
            return "Imagem PNG"
        }

        if (
            bytes.size >= 3 &&
            u(0) == 255 &&
            u(1) == 216 &&
            u(2) == 255
        ) {
            return "Imagem JPEG"
        }

        if (
            bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return "Imagem WebP"
        }

        if (
            bytes.size >= 2 &&
            String(bytes, 0, 2, Charsets.US_ASCII) == "BM"
        ) {
            return "Imagem BMP"
        }

        if (
            bytes.size >= 6 &&
            (
                String(bytes, 0, 6, Charsets.US_ASCII) == "GIF87a" ||
                String(bytes, 0, 6, Charsets.US_ASCII) == "GIF89a"
            )
        ) {
            return "Imagem GIF"
        }

        if (
            bytes.size >= 4 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "DDS "
        ) {
            return "Textura DDS (não pré-visualizada)"
        }

        if (
            bytes.size >= 12 &&
            String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
        ) {
            return "Contêiner ISO-BMFF"
        }

        if (
            bytes.size >= 4 &&
            u(0) == 0xAB &&
            u(1) == 0x4B &&
            u(2) == 0x54 &&
            u(3) == 0x58
        ) {
            return "Textura KTX (não pré-visualizada)"
        }

        if (
            extension in listOf(
                "png",
                "jpg",
                "jpeg",
                "webp",
                "bmp",
                "gif"
            )
        ) {
            return "Possível imagem .$extension (assinatura não confirmada)"
        }

        if (
            extension == "ress" ||
            path.contains("texture", true) ||
            path.contains("image", true)
        ) {
            return "Possível recurso de textura / Texture2D"
        }

        if (bytes.size >= 4) {

            val bigEndian =
                (u(0).toLong() shl 24) or
                (u(1).toLong() shl 16) or
                (u(2).toLong() shl 8) or
                u(3).toLong()

            if (
                extension in listOf(
                    "assets",
                    "assetbundle",
                    "resource"
                ) &&
                bigEndian in 16..bytes.size.toLong()
            ) {
                return "Possível SerializedFile Unity"
            }
        }

        return "Binário desconhecido"
    }

    private fun prepareExport() {

        val node = selectedNode ?: return
        val parsedBundle = parsed ?: return
        val currentParser = parser ?: return

        try {

            status.text = "Extraindo ${node.path}…"

            val bytes = currentParser.extractNode(
                parsedBundle,
                node
            )

            pendingExport = bytes

            val safeName = node.path
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .ifBlank { "asset.bin" }
                .replace(
                    Regex("[^A-Za-z0-9._-]"),
                    "_"
                )

            pendingName = safeName

            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, safeName)
            }

            startActivityForResult(intent, 101)

            status.text = "Asset pronto para salvar"

        } catch (e: Exception) {

            status.text = "Falha na extração"

            Toast.makeText(
                this,
                e.message ?: "Erro",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}

