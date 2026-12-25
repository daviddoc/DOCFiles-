package es.doc.docfilesplus

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Crear como en DOCFiles: «uno/dos/tres.md» crea las carpetas que falten y el archivo; con una
 * barra al final, solo carpetas. La extensión decide qué lleva dentro. Sin Android, para probarlo.
 */
object Create {
    class Made(
        /** Lo primero que no existía: basta con quitarlo para deshacer. */
        val first: String,
        val target: String,
        val isDir: Boolean,
    )

    private val old = mapOf("doc" to "docx", "xls" to "xlsx", "ppt" to "pptx")
    private fun isFolder(text: String) = text.trim().replace('\\', '/').endsWith("/")
    private fun parts(text: String) = text.trim().replace('\\', '/').removeSuffix("/").split('/').map { it.trim() }

    /** Motivo por el que no se puede crear, o null. */
    fun problem(text: String): String? {
        if (text.isBlank()) return "Escribe un nombre"
        val parts = parts(text)
        if (parts.any { it.isEmpty() }) return "Falta un nombre entre las barras"
        parts.firstNotNullOfOrNull(Paths::problem)?.let { return it }
        val better = old[Paths.extension(parts.last())]
        return if (better != null && !isFolder(text)) "Usa .$better: es el formato actual" else null
    }

    /** Qué se va a crear, para enseñarlo mientras se escribe. */
    fun describe(text: String): String {
        if (text.isBlank()) return "nota.md   ·   carpeta/   ·   uno/dos/tres.docx"
        problem(text)?.let { return it }
        val parts = parts(text)
        val last = parts.last()
        val kind = if (isFolder(text)) "Carpeta" else when (val ext = Paths.extension(last)) {
            "" -> "Archivo sin extensión (con / al final, carpeta):"
            "docx" -> "Documento de Word"
            "xlsx" -> "Libro de Excel"
            "pptx" -> "Presentación de PowerPoint"
            "md", "markdown" -> "Documento Markdown"
            "txt" -> "Texto"
            "csv" -> "Tabla CSV"
            "json" -> "Archivo JSON"
            "html", "htm" -> "Página HTML"
            else -> "Archivo .$ext"
        }
        return (parts.dropLast(1).map { "$it /" } + "$kind «$last»").joinToString(" ")
    }

    /** Crea [text] dentro de [folder]. Nunca pisa nada; si falla, quita las carpetas que había creado. */
    fun run(disk: Disk, folder: String, text: String, temp: File): Made {
        problem(text)?.let { throw IOException(it) }
        val parts = parts(text)
        val isDir = isFolder(text)
        var at = folder
        var first: String? = null
        try {
            parts.forEachIndexed { i, name ->
                val last = i == parts.lastIndex
                // Dentro de algo recién creado no hay nada que mirar.
                val there = if (first != null) null else disk.list(at).firstOrNull { it.name.equals(name, true) }
                if (last && there != null) throw IOException("Ya hay algo que se llama «${there.name}»")
                if (there != null && !there.isDir) throw IOException("«${there.name}» es un archivo, no una carpeta")
                val next = Paths.join(at, there?.name ?: name)
                if (there == null) {
                    if (last && !isDir) {
                        try {
                            temp.writeBytes(content(name))
                            disk.store(temp, next, Watch())
                        } finally {
                            temp.delete()
                        }
                    } else {
                        disk.makeFolder(next)
                    }
                    if (first == null) first = next
                }
                at = next
            }
        } catch (e: IOException) {
            first?.let { runCatching { disk.remove(it, true) } }
            throw e
        }
        return Made(first!!, at, isDir)
    }

    /** Un documento de Office no puede estar vacío: tiene que llevar su estructura. */
    fun content(name: String): ByteArray = when (Paths.extension(name)) {
        "docx" -> Blank.docx()
        "xlsx" -> Blank.xlsx()
        "pptx" -> Blank.pptx()
        "json" -> "{}\n".toByteArray()
        "html", "htm" -> {
            val title = name.substringBeforeLast('.').replace("&", "&amp;").replace("<", "&lt;")
            """
            <!DOCTYPE html>
            <html lang="es">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>$title</title>
            </head>
            <body>

            </body>
            </html>

            """.trimIndent().toByteArray()
        }
        else -> ByteArray(0)
    }
}

/** Documentos de Office en blanco, con lo mínimo que piden Word, Excel y PowerPoint. */
private object Blank {
    private const val HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
    private const val OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006"
    private const val PACKAGE = "http://schemas.openxmlformats.org/package/2006"
    private const val TYPE = "application/vnd.openxmlformats-officedocument"

    private fun zip(vararg files: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, text) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write((HEAD + text).toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun types(vararg parts: Pair<String, String>) = "[Content_Types].xml" to
        "<Types xmlns=\"$PACKAGE/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
        "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
        parts.joinToString("") { (name, type) -> "<Override PartName=\"/$name\" ContentType=\"$TYPE.$type+xml\"/>" } + "</Types>"

    private fun rels(name: String, vararg to: Pair<String, String>) = name to
        "<Relationships xmlns=\"$PACKAGE/relationships\">" +
        to.mapIndexed { i, (type, target) -> "<Relationship Id=\"rId${i + 1}\" Type=\"$OFFICE/relationships/$type\" Target=\"$target\"/>" }.joinToString("") +
        "</Relationships>"

    fun docx(): ByteArray {
        val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\""
        return zip(
            types("word/document.xml" to "wordprocessingml.document.main", "word/styles.xml" to "wordprocessingml.styles",
                "word/settings.xml" to "wordprocessingml.settings"),
            rels("_rels/.rels", "officeDocument" to "word/document.xml"),
            rels("word/_rels/document.xml.rels", "styles" to "styles.xml", "settings" to "settings.xml"),
            // Sin la versión 15, Word lo toma por un documento de 2007 y avisa de que el formato es antiguo.
            "word/settings.xml" to "<w:settings $w><w:defaultTabStop w:val=\"708\"/><w:compat><w:compatSetting w:name=\"compatibilityMode\" " +
                "w:uri=\"http://schemas.microsoft.com/office/word\" w:val=\"15\"/></w:compat></w:settings>",
            "word/document.xml" to "<w:document $w><w:body><w:p/><w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>" +
                "<w:pgMar w:top=\"1417\" w:right=\"1701\" w:bottom=\"1417\" w:left=\"1701\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr></w:body></w:document>",
            "word/styles.xml" to "<w:styles $w><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Calibri\" w:cs=\"Calibri\"/>" +
                "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"es-ES\"/></w:rPr></w:rPrDefault>" +
                "<w:pPrDefault><w:pPr><w:spacing w:after=\"160\" w:line=\"259\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>" +
                "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/><w:qFormat/></w:style>" +
                (1..3).joinToString("") {
                    "<w:style w:type=\"paragraph\" w:styleId=\"Ttulo$it\"><w:name w:val=\"heading $it\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/>" +
                        "<w:pPr><w:keepNext/><w:spacing w:before=\"${280 - it * 40}\" w:after=\"80\"/><w:outlineLvl w:val=\"${it - 1}\"/></w:pPr>" +
                        "<w:rPr><w:b/><w:sz w:val=\"${36 - it * 4}\"/></w:rPr></w:style>"
                } + "</w:styles>",
        )
    }

    fun xlsx(): ByteArray {
        val x = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
        return zip(
            types(
                "xl/workbook.xml" to "spreadsheetml.sheet.main", "xl/worksheets/sheet1.xml" to "spreadsheetml.worksheet",
                "xl/styles.xml" to "spreadsheetml.styles",
            ),
            rels("_rels/.rels", "officeDocument" to "xl/workbook.xml"),
            rels("xl/_rels/workbook.xml.rels", "worksheet" to "worksheets/sheet1.xml", "styles" to "styles.xml"),
            "xl/workbook.xml" to "<workbook $x xmlns:r=\"$OFFICE/relationships\"><fileVersion appName=\"xl\" lastEdited=\"7\" lowestEdited=\"7\" rupBuild=\"22228\"/><sheets><sheet name=\"Hoja1\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/worksheets/sheet1.xml" to "<worksheet $x><sheetData/></worksheet>",
            "xl/styles.xml" to "<styleSheet $x><fonts count=\"1\"><font><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font></fonts>" +
                "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>" +
                "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
                "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
                "<cellXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/></cellXfs>" +
                "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>",
        )
    }

    fun pptx(): ByteArray {
        val ns = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:r=\"$OFFICE/relationships\" " +
            "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\""
        val group = "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"
        fun box(id: Int, name: String, kind: String, at: String, text: String) =
            "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"$name\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph $kind/></p:nvPr></p:nvSpPr>" +
                "<p:spPr>$at</p:spPr><p:txBody><a:bodyPr/><a:lstStyle/><a:p>${if (text.isEmpty()) "<a:endParaRPr lang=\"es-ES\"/>" else "<a:r><a:rPr lang=\"es-ES\"/><a:t>$text</a:t></a:r>"}</a:p></p:txBody></p:sp>"
        fun at(x: Int, y: Int, w: Int, h: Int) = "<a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$w\" cy=\"$h\"/></a:xfrm>"
        val title = at(1524000, 1122363, 9144000, 2387600)
        val subtitle = at(1524000, 3602038, 9144000, 1655762)
        fun level(size: Int) = "<a:lvl1pPr algn=\"l\"><a:defRPr sz=\"$size\"><a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill><a:latin typeface=\"+mn-lt\"/></a:defRPr></a:lvl1pPr>"
        fun color(name: String, hex: String) = "<a:$name><a:srgbClr val=\"$hex\"/></a:$name>"
        val fill = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>"
        val font = "<a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/>"
        return zip(
            types(
                "ppt/presentation.xml" to "presentationml.presentation.main", "ppt/slideMasters/slideMaster1.xml" to "presentationml.slideMaster",
                "ppt/slideLayouts/slideLayout1.xml" to "presentationml.slideLayout", "ppt/slides/slide1.xml" to "presentationml.slide",
                "ppt/theme/theme1.xml" to "theme",
            ),
            rels("_rels/.rels", "officeDocument" to "ppt/presentation.xml"),
            rels("ppt/_rels/presentation.xml.rels", "slideMaster" to "slideMasters/slideMaster1.xml", "slide" to "slides/slide1.xml", "theme" to "theme/theme1.xml"),
            rels("ppt/slideMasters/_rels/slideMaster1.xml.rels", "slideLayout" to "../slideLayouts/slideLayout1.xml", "theme" to "../theme/theme1.xml"),
            rels("ppt/slideLayouts/_rels/slideLayout1.xml.rels", "slideMaster" to "../slideMasters/slideMaster1.xml"),
            rels("ppt/slides/_rels/slide1.xml.rels", "slideLayout" to "../slideLayouts/slideLayout1.xml"),
            "ppt/presentation.xml" to "<p:presentation $ns><p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>" +
                "<p:sldIdLst><p:sldId id=\"256\" r:id=\"rId2\"/></p:sldIdLst><p:sldSz cx=\"12192000\" cy=\"6858000\"/><p:notesSz cx=\"6858000\" cy=\"9144000\"/></p:presentation>",
            "ppt/slideMasters/slideMaster1.xml" to "<p:sldMaster $ns><p:cSld><p:bg><p:bgRef idx=\"1001\"><a:schemeClr val=\"bg1\"/></p:bgRef></p:bg><p:spTree>$group" +
                box(2, "Título", "type=\"title\"", at(838200, 365125, 10515600, 1325563) + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom>", "Título") +
                box(3, "Texto", "type=\"body\" idx=\"1\"", at(838200, 1825625, 10515600, 4351338) + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom>", "Texto") +
                "</p:spTree></p:cSld><p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
                "<p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst>" +
                "<p:txStyles><p:titleStyle>${level(4400)}</p:titleStyle><p:bodyStyle>${level(2800)}</p:bodyStyle><p:otherStyle>${level(1800)}</p:otherStyle></p:txStyles></p:sldMaster>",
            "ppt/slideLayouts/slideLayout1.xml" to "<p:sldLayout $ns type=\"title\" preserve=\"1\"><p:cSld name=\"Diapositiva de título\"><p:spTree>$group" +
                box(2, "Título", "type=\"ctrTitle\"", title, "Título") + box(3, "Subtítulo", "type=\"subTitle\" idx=\"1\"", subtitle, "Subtítulo") +
                "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>",
            "ppt/slides/slide1.xml" to "<p:sld $ns><p:cSld><p:spTree>$group" + box(2, "Título", "type=\"ctrTitle\"", "", "") +
                box(3, "Subtítulo", "type=\"subTitle\" idx=\"1\"", "", "") + "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>",
            "ppt/theme/theme1.xml" to "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" name=\"En blanco\"><a:themeElements><a:clrScheme name=\"En blanco\">" +
                "<a:dk1><a:sysClr val=\"windowText\" lastClr=\"000000\"/></a:dk1><a:lt1><a:sysClr val=\"window\" lastClr=\"FFFFFF\"/></a:lt1>" +
                color("dk2", "44546A") + color("lt2", "E7E6E6") + color("accent1", "4472C4") + color("accent2", "ED7D31") + color("accent3", "A5A5A5") +
                color("accent4", "FFC000") + color("accent5", "5B9BD5") + color("accent6", "70AD47") + color("hlink", "0563C1") + color("folHlink", "954F72") +
                "</a:clrScheme><a:fontScheme name=\"En blanco\"><a:majorFont>$font</a:majorFont><a:minorFont>$font</a:minorFont></a:fontScheme>" +
                "<a:fmtScheme name=\"En blanco\"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst>" +
                "<a:lnStyleLst>${"<a:ln w=\"6350\">$fill<a:prstDash val=\"solid\"/></a:ln>".repeat(3)}</a:lnStyleLst>" +
                "<a:effectStyleLst>${"<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)}</a:effectStyleLst>" +
                "<a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>",
        )
    }
}
