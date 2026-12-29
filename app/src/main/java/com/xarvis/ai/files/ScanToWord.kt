package com.xarvis.ai.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKit
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A scanned PDF or a photo of a page → a Word file (Rex, 29 Dec 2026). Everything happens on the phone,
 * also without internet: these files hold passports, so no page ever goes to a cloud brain.
 */
object ScanToWord {

    const val MAX_PAGES = 40
    const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    class Result(val docx: ByteArray, val text: String, val typed: List<Int>, val kept: List<Int>, val unsure: List<String>, val notes: List<String>, val more: Int)

    /** [allTyped]: certificates too become text. [onPage] gets "page 2 of 9". */
    suspend fun convert(context: Context, uri: Uri, allTyped: Boolean, onPage: (String) -> Unit): Result = withContext(Dispatchers.IO) {
        val pages = mutableListOf<OfficeFiles.ScanPage>()
        val typed = mutableListOf<Int>()
        val kept = mutableListOf<Int>()
        val unsure = mutableListOf<String>()
        val typedText = StringBuilder()
        val keptText = StringBuilder()
        val more = eachPage(context, uri, onPage) { n, page ->
            val (upright, lines) = readUpright(page)
            val raw = lines.joinToString("\n") { it.text }
            val parts = if (ScanLayout.isUnreadable(lines) || (!allTyped && ScanLayout.isOfficial(lines))) emptyList() else ScanLayout.parts(lines, upright.width)
            if (parts.isEmpty()) {
                kept += n
                keptText.append(raw).append('\n')
                val cut = trim(upright)
                val out = ByteArrayOutputStream()
                cut.compress(Bitmap.CompressFormat.JPEG, 88, out)
                pages += OfficeFiles.ScanPage.Picture(out.toByteArray(), cut.width, cut.height)
                if (cut !== upright) cut.recycle()
            } else {
                typed += n
                pages += OfficeFiles.ScanPage.Typed(parts)
                typedText.append(ScanLayout.text(parts)).append("\n\n")
                lines.filter { it.sure < 0.5f && it.text.count(Char::isLetterOrDigit) >= 4 }.take(3).forEach { unsure += "page $n: \"${it.text.take(60)}\"" }
            }
            if (upright !== page) upright.recycle()
        }
        if (pages.isEmpty()) throw UnreadableFile("There are no pages in that file.")
        Result(
            OfficeFiles.scanDocx(pages), typedText.toString().trim().ifEmpty { keptText.toString().trim() }, typed, kept,
            unsure.take(6), ScanCheck.notes(typedText.toString(), keptText.toString()), more,
        )
    }

    /** Only the words of a scanned PDF, for a question about it; "" when there are none. */
    suspend fun text(context: Context, uri: Uri, maxPages: Int = 20): String = withContext(Dispatchers.IO) {
        val out = StringBuilder()
        eachPage(context, uri, {}, maxPages) { n, page ->
            val (upright, lines) = readUpright(page)
            if (lines.isNotEmpty()) out.append("[page $n]\n").append(ScanLayout.text(ScanLayout.parts(lines, upright.width))).append("\n\n")
            if (upright !== page) upright.recycle()
        }
        out.toString().trim()
    }

    /** Is most of a PDF's own text in a script the reader here doesn't know (Hindi, Arabic)? */
    fun otherScript(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        return letters.length > 40 && letters.count { it.code < 0x250 } < letters.length / 2
    }

    /** Hands every page to [onBitmap] as a picture; returns how many pages were left out. */
    private suspend fun eachPage(context: Context, uri: Uri, onPage: (String) -> Unit, max: Int = MAX_PAGES, onBitmap: (Int, Bitmap) -> Unit): Int {
        val name = DocumentReader.displayName(context, uri)
        val isPhoto = context.contentResolver.getType(uri).orEmpty().startsWith("image/") ||
            name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp")
        // PdfRenderer needs a real file it can jump around in.
        val copy = File.createTempFile("scan", null, context.cacheDir)
        try {
            (context.contentResolver.openInputStream(uri) ?: throw UnreadableFile("I couldn't open \"$name\". Try picking it again."))
                .use { from -> copy.outputStream().use { from.copyTo(it) } }
            if (isPhoto) {
                onPage("page 1 of 1")
                val photo = photo(copy) ?: throw UnreadableFile("I couldn't open the picture \"$name\".")
                onBitmap(1, photo)
                photo.recycle()
                return 0
            }
            ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val pdf = try {
                    PdfRenderer(fd)
                } catch (e: SecurityException) {
                    throw UnreadableFile("\"$name\" is locked with a password, so I can't read it.")
                } catch (e: java.io.IOException) {
                    throw UnreadableFile("I couldn't open the PDF \"$name\" (damaged file).")
                }
                pdf.use {
                    val count = minOf(it.pageCount, max)
                    for (i in 0 until count) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        onPage("page ${i + 1} of $count")
                        val bitmap = it.openPage(i).use { p ->
                            val scale = LONG_SIDE.toFloat() / maxOf(p.width, p.height)
                            Bitmap.createBitmap((p.width * scale).toInt().coerceAtLeast(1), (p.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also { b ->
                                b.eraseColor(Color.WHITE)
                                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            }
                        }
                        onBitmap(i + 1, bitmap)
                        bitmap.recycle()
                    }
                    return it.pageCount - count
                }
            }
        } finally {
            copy.delete()
        }
    }

    private fun photo(file: File): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / (sample * 2) >= LONG_SIDE) sample *= 2
        val b = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val turn = runCatching { androidx.exifinterface.media.ExifInterface(file).rotationDegrees }.getOrDefault(0)
        return if (turn == 0) b else turned(b, turn).also { b.recycle() }
    }

    private fun turned(b: Bitmap, degrees: Int): Bitmap =
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

    /** The page's lines; a page scanned sideways or upside down is turned first. */
    private fun readUpright(page: Bitmap): Pair<Bitmap, List<ScanLine>> {
        val first = read(page)
        val words = first.first.filter { it.text.length >= 5 }
        val turn = first.second
        if (words.isEmpty() || turn == 0) return page to first.first
        val b = turned(page, turn)
        val again = read(b).first
        return if (again.sumOf { it.text.length } >= first.first.sumOf { it.text.length } * 7 / 10) b to again else { b.recycle(); page to first.first }
    }

    /** The lines and by how much the page must be turned to stand upright (0, 90, 180, 270). */
    private fun read(b: Bitmap): Pair<List<ScanLine>, Int> {
        val lines = Tasks.await(reader.process(InputImage.fromBitmap(b, 0)), 60, TimeUnit.SECONDS).textBlocks.flatMap { it.lines }
        val angles = lines.filter { it.text.length >= 5 }.map { it.angle }.sorted()
        val angle = angles.getOrElse(angles.size / 2) { 0f }
        val turn = ((Math.round(-angle / 90f) * 90) % 360 + 360) % 360
        return lines.mapNotNull { l ->
            val r = l.boundingBox ?: return@mapNotNull null
            ScanLine(l.text, r.left, r.top, r.right, r.bottom, l.confidence)
        } to turn
    }

    /** Without the white edge around a photo that sits in the middle of the page. */
    private fun trim(b: Bitmap): Bitmap {
        val step = 4
        val row = IntArray(b.width)
        var top = -1; var bottom = 0; var left = b.width; var right = 0
        for (y in 0 until b.height step step) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            var any = 0
            for (x in 0 until b.width step step) {
                val c = row[x]
                if (Color.red(c) < 245 || Color.green(c) < 245 || Color.blue(c) < 245) { any++; if (x < left) left = x; if (x > right) right = x }
            }
            if (any > 0) { if (top < 0) top = y; bottom = y }
        }
        if (top < 0) return b
        val m = 12
        val x0 = (left - m).coerceAtLeast(0); val y0 = (top - m).coerceAtLeast(0)
        val w = (right + m).coerceAtMost(b.width) - x0; val h = (bottom + m).coerceAtMost(b.height) - y0
        return if (w < b.width / 4 || h < b.height / 10 || (w > b.width * 0.96 && h > b.height * 0.96)) b else Bitmap.createBitmap(b, x0, y0, w, h)
    }

    private val reader by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** ML Kit starts itself with the app, except when Android started XARVIS before the first unlock. */
    fun prepare(context: Context) {
        runCatching { MlKit.initialize(context.applicationContext) }
    }

    private const val LONG_SIDE = 2400

    /** What XARVIS says with the finished file. */
    fun report(r: Result): String = buildString {
        val pages = r.typed.size + r.kept.size
        append("Here's the Word file, sir: ${if (pages == 1) "1 page" else "all $pages pages, in the same order"}.")
        if (r.typed.isNotEmpty()) append("\n• Typed again, you can edit it: ${list(r.typed)}.")
        if (r.kept.isNotEmpty()) append("\n• Kept as pictures: ${list(r.kept)} (certificates, IDs and letters lose their value when retyped; say \"change everything to text in Word\" if you want them typed).")
        if (r.more > 0) append("\n• The file is long: the last ${r.more} pages are not in it.")
        val look = r.notes + r.unsure.map { "I wasn't sure of $it." }
        if (r.typed.isNotEmpty()) append("\n\nPlease read it through once before you send it, above all names, numbers and dates. Photos inside a typed page are not copied.")
        if (look.isNotEmpty()) append("\nLook at these:\n" + look.joinToString("\n") { "• $it" })
    }

    private fun list(n: List<Int>) = (if (n.size == 1) "page " else "pages ") + n.joinToString(", ")
}
