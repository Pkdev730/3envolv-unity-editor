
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

data class BundleNode(val offset: Long, val size: Long, val flags: Int, val path: String)
data class StorageBlock(val uncompressedSize: Int, val compressedSize: Int, val flags: Int)

class UnityFsParser(private val data: ByteArray) {
    private var pos = 0

    private fun need(n: Int) {
        require(n >= 0 && pos.toLong() + n <= data.size.toLong()) {
            "Cabeçalho truncado."
        }
    }

    private fun i32(): Int {
        need(4)
        val v = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        pos += 4
        return v
    }

    private fun i64(): Long {
        need(8)
        val v = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.BIG_ENDIAN).long
        pos += 8
        return v
    }

    private fun cstr(): String {
        val s = pos
        while (pos < data.size && data[pos].toInt() != 0) pos++
        need(1)
        val v = String(data, s, pos - s, Charsets.UTF_8)
        pos++
        return v
    }

    private fun u16(a: ByteArray, p: Int) =
        ((a[p].toInt() and 255) shl 8) or (a[p + 1].toInt() and 255)

    private fun u32(a: ByteArray, p: Int): Long =
        ByteBuffer.wrap(a, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL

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
        val sig = cstr()
        require(sig == "UnityFS") { "Assinatura '$sig' não é UnityFS." }

        val version = i32()
        val player = cstr()
        val engine = cstr()
        val bundleSize = i64()

        val compInfo = i32()
        val uncompInfo = i32()
        val flags = i32()

        require(version in 6..10) { "Versão UnityFS $version não suportada." }
        require(bundleSize in 1..data.size.toLong()) {
            "Tamanho declarado do bundle inválido."
        }
        require(compInfo > 0 && compInfo <= data.size - pos) {
            "Tamanho dos metadados comprimidos inválido."
        }
        require(uncompInfo in 20..(64 * 1024 * 1024)) {
            "Tamanho dos metadados descomprimidos inválido."
        }

        val infoAtEnd = (flags and 0x80) != 0
        val infoStart = if (infoAtEnd) data.size - compInfo else pos

        require(infoStart >= pos && infoStart + compInfo <= data.size) {
            "Metadados fora dos limites."
        }

        val info = decompress(
            data.copyOfRange(infoStart, infoStart + compInfo),
            uncompInfo,
            flags and 0x3f
        )

        var q = 0

        fun qNeed(n: Int) {
            require(n >= 0 && q + n <= info.size) {
                "Diretório UnityFS truncado."
            }
        }

        qNeed(16)
        q += 16

        qNeed(4)
        val bc = ByteBuffer.wrap(info, q, 4).order(ByteOrder.BIG_ENDIAN).int
        q += 4

        require(bc in 0..100000) { "Quantidade de blocos inválida." }

        val blocks = ArrayList<StorageBlock>(bc)

        repeat(bc) {
            qNeed(10)

            val us = u32(info, q).toInt()
            val cs = u32(info, q + 4).toInt()
            val fl = u16(info, q + 8)

            q += 10

            require(us >= 0 && cs >= 0) { "Tamanho de bloco inválido." }
            blocks.add(StorageBlock(us, cs, fl))
        }

        qNeed(4)
        val nc = ByteBuffer.wrap(info, q, 4).order(ByteOrder.BIG_ENDIAN).int
        q += 4

        require(nc in 0..200000) { "Quantidade de arquivos inválida." }

        val nodes = ArrayList<BundleNode>(nc)

        repeat(nc) {
            qNeed(20)

            val off = ByteBuffer.wrap(info, q, 8).order(ByteOrder.BIG_ENDIAN).long
            q += 8

            val size = ByteBuffer.wrap(info, q, 8).order(ByteOrder.BIG_ENDIAN).long
            q += 8

            val nf = ByteBuffer.wrap(info, q, 4).order(ByteOrder.BIG_ENDIAN).int
            q += 4

            val st = q
            while (q < info.size && info[q].toInt() != 0) q++

            qNeed(1)

            val path = String(info, st, q - st, Charsets.UTF_8)
            q++

            require(
                off >= 0 &&
                size >= 0 &&
                off <= 512L * 1024 * 1024 &&
                size <= 512L * 1024 * 1024 &&
                off + size <= 512L * 1024 * 1024
            ) {
                "Entrada fora do limite seguro."
            }

            nodes.add(BundleNode(off, size, nf, path))
        }

        var dataStart = if (infoAtEnd) pos else infoStart + compInfo

        if ((flags and 0x200) != 0) {
            dataStart = (dataStart + 15) and -16
        }

        require(dataStart in 0..data.size) { "Início dos dados inválido." }

        val totalCompressed = blocks.sumOf { it.compressedSize.toLong() }

        require(dataStart.toLong() + totalCompressed <= data.size.toLong()) {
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

    fun extractNode(parsed: Parsed, node: BundleNode): ByteArray {
        require(node.size <= 64L * 1024 * 1024) {
            "Asset maior que 64 MB: limite desta versão."
        }

        val end = node.offset + node.size
        val out = ByteArrayOutputStream()

        var srcPos = parsed.dataStart
        var logical = 0L
        var copied = 0L

        for (block in parsed.blocks) {
            val c = block.compressedSize
            val u = block.uncompressedSize

            require(srcPos.toLong() + c <= data.size.toLong()) {
                "Bloco truncado."
            }

            val raw = decompress(
                data.copyOfRange(srcPos, srcPos + c),
                u,
                block.flags and 0x3f
            )

            val blockStart = logical
            val blockEnd = logical + u

            val from = maxOf(node.offset, blockStart)
            val to = minOf(end, blockEnd)

            if (to > from) {
                val a = (from - blockStart).toInt()
                val len = (to - from).toInt()

                out.write(raw, a, len)
                copied += len
            }

            logical = blockEnd
            srcPos += c

            if (logical >= end) break
        }

        require(copied == node.size) {
            "Não foi possível reconstruir todos os bytes do Asset."
        }

        return out.toByteArray()
    }

    private fun decompress(src: ByteArray, expected: Int, mode: Int): ByteArray {
        require(expected >= 0)

        if (mode == 0) {
            require(src.size == expected) {
                "Bloco sem compressão com tamanho divergente."
            }
            return src
        }

        if (mode == 2 || mode == 3) {
            val out = ByteArray(expected)

            val written = LZ4Factory.fastestInstance()
                .safeDecompressor()
                .decompress(src, 0, src.size, out, 0, out.size)

            require(written == expected) {
                "Tamanho descomprimido LZ4 inesperado."
            }

            return out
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

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, s: Float, c: Int, b: Boolean = false) =
        TextView(this).apply {
            text = t
            textSize = s
            setTextColor(c)
            if (b) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun space(p: LinearLayout, h: Int) {
        p.addView(View(this), LinearLayout.LayoutParams(1, dp(h)))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(15), dp(15), dp(15), dp(15))
        background = getDrawable(R.drawable.panel)
    }

    private fun button(t: String) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        background = getDrawable(R.drawable.action_button)
        layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply {
            topMargin = dp(10)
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
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        body.addView(label("3ENVOLV", 13f, green, true))
        body.addView(label("UNITY EDITOR", 27f, Color.WHITE, true))
        body.addView(label("BUNDLE & ASSET INSPECTOR  •  v0.5.0", 10f, muted))
        space(body, 18)

        val file = card()
        file.addView(label("PROJETO ATUAL", 11f, green, true))
        fileName = label(selectedName, 15f, Color.WHITE, true)
        file.addView(fileName)

        file.addView(button("ABRIR BUNDLE").apply {
            setOnClickListener { openFile() }
        })

        body.addView(file)
        space(body, 12)

        val result = card()
        result.addView(label("BUNDLE INSPECTOR", 11f, green, true))

        status = label("Aguardando arquivo…", 14f, Color.WHITE, true)
        details = label("Selecione um bundle UnityFS para analisar.", 12f, muted)

        result.addView(status)
        space(result, 6)
        result.addView(details)

        result.addView(button("LER E LISTAR ASSETS").apply {
            setOnClickListener { inspect() }
        })

        body.addView(result)
        space(body, 12)

        val assets = card()
        assets.addView(label("ASSET BROWSER", 11f, green, true))
        assets.addView(label("Toque em um item para selecioná-lo.", 12f, muted))

        nodeList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        assets.addView(nodeList)

        assetInfo = label("Nenhum Asset selecionado.", 12f, muted)
        assets.addView(assetInfo)

        assets.addView(button("ANALISAR / VISUALIZAR ASSET").apply {
            setOnClickListener { analyzeSelected() }
        })

        exportButton = button("EXPORTAR ASSET SELECIONADO").apply {
            isEnabled = false
            alpha = .4f
            setOnClickListener { prepareExport() }
        }

        assets.addView(exportButton)
        body.addView(assets)
        space(body, 14)

        body.addView(label("Processamento local • Nenhum arquivo é enviado.", 10f, muted))

        setContentView(root)
    }

    private fun openFile() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            },
            100
        )
    }

    @Deprecated("Compatibility")
    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        super.onActivityResult(r, c, d)

        if (r == 100 && c == RESULT_OK) {
            val u = d?.data ?: return

            selectedUri = u

            try {
                contentResolver.takePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }

            selectedName = queryName(u)
            selectedSize = querySize(u)

            fileName.text = selectedName
            status.text = "Arquivo selecionado"
            details.text = "Tamanho: ${human(selectedSize)}. Toque em LER E LISTAR ASSETS."

            parsed = null
            parser = null
            nodeList.removeAllViews()
            selectedNode = null
            selectedAssetBytes = null
            assetInfo.text = "Nenhum Asset selecionado."

            exportButton.isEnabled = false
            exportButton.alpha = .4f
        }

        if (r == 101 && c == RESULT_OK) {
            val u = d?.data ?: return

            try {
                val bytes = pendingExport ?: return

                contentResolver.openOutputStream(u)?.use {
                    it.write(bytes)
                } ?: error("Não foi possível salvar.")

                Toast.makeText(this, "Asset exportado!", Toast.LENGTH_LONG).show()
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

    private fun queryName(u: Uri): String {
        var n = u.lastPathSegment ?: "bundle"

        contentResolver.query(
            u,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use {
            if (it.moveToFirst()) n = it.getString(0) ?: n
        }

        return n
    }

    private fun querySize(u: Uri): Long {
        contentResolver.query(
            u,
            arrayOf(OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use {
            if (it.moveToFirst()) return it.getLong(0)
        }

        return -1
    }

    private fun human(n: Long) =
        if (n < 0) {
            "desconhecido"
        } else if (n < 1024) {
            "$n B"
        } else if (n < 1048576) {
            "%.2f KB".format(n / 1024.0)
        } else {
            "%.2f MB".format(n / 1048576.0)
        }

    private fun inspect() {
        val u = selectedUri ?: return

        try {
            status.text = "Lendo bundle…"

            val bytes = contentResolver.openInputStream(u)?.use {
                it.readBytes()
            } ?: error("Não foi possível abrir.")

            require(bytes.size <= 512 * 1024 * 1024) {
                "Bundle acima do limite de 512 MB."
            }

            val p = UnityFsParser(bytes)
            val result = p.parse()

            parser = p
            parsed = result

            nodeList.removeAllViews()
            selectedNode = null
            exportButton.isEnabled = false
            exportButton.alpha = .4f

            status.text = "UnityFS • ${result.nodes.size} entradas"

            details.text =
                "Versão: ${result.version}\n" +
                "Player: ${result.player}\n" +
                "Engine: ${result.engine}\n" +
                "Blocos: ${result.blocks.size}\n" +
                "Tamanho: ${human(result.bundleSize)}"

            result.nodes.forEach { node ->
                val row = TextView(this).apply {
                    text = "${node.path}\n${human(node.size)}  •  offset ${node.offset}"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    setPadding(dp(10), dp(10), dp(10), dp(10))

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
                        setBackgroundColor(Color.rgb(42, 54, 67))
                    },
                    LinearLayout.LayoutParams(-1, dp(1))
                )
            }
        } catch (e: Exception) {
            status.text = "Falha na leitura"
            details.text = e.message ?: "Erro desconhecido"
            parsed = null
            parser = null
            nodeList.removeAllViews()
        }
    }

    private fun analyzeSelected() {
        val n = selectedNode ?: return
        val p = parsed ?: return
        val pr = parser ?: return

        try {
            status.text = "Analisando Asset…"

            val bytes = pr.extractNode(p, n)
            selectedAssetBytes = bytes

            val kind = detectFormat(bytes, n.path)

            assetInfo.text =
                "Arquivo: ${n.path.substringAfterLast('/')}\n" +
                "Formato identificado: $kind\n" +
                "Tamanho extraído: ${human(bytes.size.toLong())}"

            status.text = "Análise concluída"

            if (kind.contains("SerializedFile")) {
                try {
                    val h = SerializedFileInspector.inspect(bytes)

                    val extra =
                        "\n\nSERIALIZEDFILE\n" +
                        "Formato: ${h.formatVersion}\n" +
                        "Unity: ${h.unityVersion ?: "não identificado"}\n" +
                        "Plataforma: ${h.targetPlatform ?: "não identificada"}\n" +
                        "Endian: ${h.endian}\n" +
                        "Metadata: ${human(h.metadataSize)}\n" +
                        "Data offset: ${h.dataOffset}\n" +
                        "Type tree: ${h.enableTypeTree ?: "não identificado"}"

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
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

                if (bitmap != null) {
                    val preview = ImageView(this).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                    }

                    AlertDialog.Builder(this)
                        .setTitle("Pré-visualização • ${bitmap.width} × ${bitmap.height}")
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
            } else if (kind.contains("Texture2D") || kind.contains("SerializedFile")) {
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

    private fun detectFormat(b: ByteArray, path: String): String {
        fun u(i: Int) = b[i].toInt() and 255

        val ext = path.substringAfterLast('.', "").lowercase()

        if (b.size >= 8 && u(0) == 137 && u(1) == 80 && u(2) == 78 && u(3) == 71) {
            return "Imagem PNG"
        }

        if (b.size >= 3 && u(0) == 255 && u(1) == 216 && u(2) == 255) {
            return "Imagem JPEG"
        }

        if (
            b.size >= 12 &&
            String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return "Imagem WebP"
        }

        if (b.size >= 2 && String(b, 0, 2, Charsets.US_ASCII) == "BM") {
            return "Imagem BMP"
        }

        if (
            b.size >= 6 &&
            (
                String(b, 0, 6, Charsets.US_ASCII) == "GIF87a" ||
                String(b, 0, 6, Charsets.US_ASCII) == "GIF89a"
            )
        ) {
            return "Imagem GIF"
        }

        if (b.size >= 4 && String(b, 0, 4, Charsets.US_ASCII) == "DDS ") {
            return "Textura DDS (não pré-visualizada)"
        }

        if (b.size >= 12 && String(b, 4, 4, Charsets.US_ASCII) == "ftyp") {
            return "Contêiner ISO-BMFF"
        }

        if (
            b.size >= 4 &&
            u(0) == 0xAB &&
            u(1) == 0x4B &&
            u(2) == 0x54 &&
            u(3) == 0x58
        ) {
            return "Textura KTX (não pré-visualizada)"
        }

        if (ext in listOf("png", "jpg", "jpeg", "webp", "bmp", "gif")) {
            return "Possível imagem .$ext (assinatura não confirmada)"
        }

        if (
            ext == "ress" ||
            path.contains("texture", true) ||
            path.contains("image", true)
        ) {
            return "Possível recurso de textura / Texture2D"
        }

        if (b.size >= 4) {
            val be =
                (u(0).toLong() shl 24) or
                (u(1).toLong() shl 16) or
                (u(2).toLong() shl 8) or
                u(3).toLong()

            if (
                ext in listOf("assets", "assetbundle", "resource") &&
                be in 16..b.size.toLong()
            ) {
                return "Possível SerializedFile Unity"
            }
        }

        return "Binário desconhecido"
    }

    private fun prepareExport() {
        val n = selectedNode ?: return
        val p = parsed ?: return
        val pr = parser ?: return

        try {
            status.text = "Extraindo ${n.path}…"

            val bytes = pr.extractNode(p, n)
            pendingExport = bytes

            val safe = n.path
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .ifBlank { "asset.bin" }
                .replace(Regex("[^A-Za-z0-9._-]"), "_")

            pendingName = safe

            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_TITLE, safe)
                },
                101
            )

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
