package com.xarvis.ai.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Searches the folders Rex gave XARVIS (☰ → Search folders; Android's own folder picker, so no
 * storage permission is needed and the installer has nothing new to object to): file names, and
 * the text inside PDF, Word, Excel, PowerPoint and text files. Text read once is kept in a small
 * cache in XARVIS's own storage, so later searches are quick. Nothing leaves the phone.
 */
class PhoneSearch(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("searchFolders", Context.MODE_PRIVATE)
    private val cache = File(appContext.filesDir, "phoneindex")

    data class Folder(val uri: String, val name: String)

    data class Found(val files: List<SavedFile>, val snippets: List<String>, val scanned: Int)

    /** [path]: the folders it's in, from the shared folder down ("Rex Comicsverse/RCU Blue Print"). */
    private class Entry(val uri: Uri, val name: String, val mime: String, val size: Long, val modified: Long, val path: String = "")

    /** A file for the linked phone that asked for it ("send me … from my S22"). */
    class Sent(val name: String, val mime: String, val bytes: ByteArray)

    /** What the linked phone gets: the files, and a line about them (what was left out, or why nothing came). */
    class ForPeer(val files: List<Sent>, val note: String)

    fun folders(): List<Folder> = prefs.getStringSet("uris", emptySet()).orEmpty().map { Folder(it, folderName(Uri.parse(it))) }
        .sortedBy { it.name.lowercase() }

    /** Keeps access to a folder Rex picked (survives restarts). */
    fun add(tree: Uri) {
        appContext.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        prefs.edit().putStringSet("uris", prefs.getStringSet("uris", emptySet()).orEmpty() + tree.toString()).apply()
    }

    fun remove(uri: String) {
        runCatching { appContext.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putStringSet("uris", prefs.getStringSet("uris", emptySet()).orEmpty() - uri).apply()
    }

    private fun folderName(tree: Uri): String =
        runCatching { DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifBlank { "Phone storage" } }
            .getOrDefault(tree.lastPathSegment ?: "Folder")

    /** Files whose names match [query], and lines inside files that mention it. */
    suspend fun search(query: String, onProgress: (String) -> Unit = {}): Found = withContext(Dispatchers.IO) {
        val words = words(query)
        val all = folders().flatMap { list(Uri.parse(it.uri)) }
        val byName = all.filter { e -> words.isNotEmpty() && nameMatches(e.name, words) }
            .sortedByDescending { it.modified }.take(MAX_FILE_CARDS)
        val snippets = mutableListOf<String>()
        val inside = mutableListOf<Entry>()
        val readable = all.filter { readableKind(it.name) && it.size in 1..MAX_READ_BYTES }.sortedByDescending { it.modified }
        val started = System.currentTimeMillis()
        for ((i, e) in readable.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (i >= MAX_READ_FILES || System.currentTimeMillis() - started > MAX_READ_MS) break
            if (i % 10 == 0) onProgress("Searching your files… ${i + 1} of ${readable.size.coerceAtMost(MAX_READ_FILES)}")
            val text = textOf(e) ?: continue
            val hits = snippetsIn(text, words)
            if (hits.isNotEmpty()) {
                inside += e
                hits.take(2).forEach { snippets += "In \"${e.name}\": $it" }
            }
            if (snippets.size >= MAX_SNIPPETS) break
        }
        val cards = (byName + inside).distinctBy { it.uri }.take(MAX_FILE_CARDS)
            .map { SavedFile(it.name, it.uri.toString(), it.mime.ifBlank { "application/octet-stream" }) }
        Found(cards, snippets.take(MAX_SNIPPETS), readable.size)
    }

    /** The most recent image files (uri + name) across all granted folders, newest first. */
    suspend fun recentImages(limit: Int): List<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        folders().flatMap { list(Uri.parse(it.uri)) }
            .filter { e ->
                e.mime.startsWith("image/") ||
                    e.name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "heic", "webp")
            }
            .sortedByDescending { it.modified }
            .take(limit)
            .map { it.uri to it.name }
    }

    /**
     * Files for a linked phone that asked for [query]: by file and folder names first (Rex names folders, e.g.
     * "Rex Comicsverse/RCU Blue Print", more than files), else files that mention it. At most [MAX_PEER_FILES]
     * and [MAX_PEER_BYTES] in all; the note says what was left out.
     */
    suspend fun forPeer(query: String, here: String): ForPeer = withContext(Dispatchers.IO) {
        val folders = folders()
        if (folders.isEmpty()) return@withContext ForPeer(
            emptyList(), "XARVIS on $here may only look in folders you've shared with it, and there aren't any yet. " +
                "On $here, open ☰ → Search folders → ADD FOLDER and pick the folder it's in (once).",
        )
        val words = words(query)
        if (words.isEmpty()) return@withContext ForPeer(emptyList(), "say what the file is called, sir.")
        val all = folders.flatMap { f -> list(Uri.parse(f.uri), f.name) }
        var picked = all.filter { pathMatches(it.path, it.name, words) }
            .sortedWith(compareBy<Entry>({ if (nameMatches(it.name, words)) 0 else 1 }, { it.path.count { c -> c == '/' } }, { it.path.lowercase() }, { it.name.lowercase() }))
        if (picked.isEmpty() && words.size >= 2) {
            // The shared folder may sit below some of the words ("RCU Blue Print" shared, not "Rex Comicsverse").
            val scored = all.map { it to matchCount(it.path, it.name, words) }
            val best = scored.maxOfOrNull { it.second } ?: 0
            if (best * 5 >= words.size * 3) picked = scored.filter { it.second == best }.map { it.first }
                .sortedWith(compareBy<Entry>({ it.path.count { c -> c == '/' } }, { it.path.lowercase() }, { it.name.lowercase() }))
        }
        if (picked.isEmpty()) {
            val inside = search(query).files.map { it.uri }.toSet()
            picked = all.filter { it.uri.toString() in inside }
        }
        if (picked.isEmpty()) return@withContext ForPeer(
            emptyList(), "nothing called \"$query\" in the folders shared with XARVIS (" + folders.joinToString(", ") { it.name } + ").",
        )
        val out = mutableListOf<Sent>()
        var bytes = 0L
        var tooBig = 0
        for (e in picked) {
            if (out.size >= MAX_PEER_FILES) break
            if (e.size > MAX_PEER_BYTES || bytes + e.size > MAX_PEER_BYTES) { tooBig++; continue }
            val data = runCatching { appContext.contentResolver.openInputStream(e.uri)?.use { it.readBytes() } }.getOrNull() ?: continue
            bytes += data.size
            out += Sent(e.name, e.mime.ifBlank { "application/octet-stream" }, data)
        }
        val left = picked.size - out.size
        val note = when {
            out.isEmpty() && tooBig > 0 -> "the matching files are too big to send over the link (over ${MAX_PEER_BYTES / 1_000_000} MB)."
            out.isEmpty() -> "I found the files but couldn't read them."
            left > 0 -> "$left more matched but weren't sent (at most $MAX_PEER_FILES files / ${MAX_PEER_BYTES / 1_000_000} MB at a time) — ask with more of the name."
            else -> ""
        }
        ForPeer(out, note)
    }

    /** Every file under [tree], depth-first, up to [MAX_LISTED]; [rootName] starts each file's folder path. */
    private fun list(tree: Uri, rootName: String = ""): List<Entry> {
        val out = mutableListOf<Entry>()
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return out
        val pending = ArrayDeque(listOf(Triple(rootId, 0, rootName)))
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        while (pending.isNotEmpty() && out.size < MAX_LISTED) {
            val (id, depth, path) = pending.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            try {
                appContext.contentResolver.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val childId = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2).orEmpty()
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < MAX_DEPTH && !name.startsWith(".")) pending += Triple(childId, depth + 1, if (path.isEmpty()) name else "$path/$name")
                        } else {
                            out += Entry(DocumentsContract.buildDocumentUriUsingTree(tree, childId), name, mime, c.getLong(3), c.getLong(4), path)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't list a folder", e)
            }
        }
        return out
    }

    /** The file's text, from the cache when the file hasn't changed. */
    private suspend fun textOf(e: Entry): String? {
        val key = sha1("${e.uri}|${e.modified}|${e.size}")
        val cached = File(cache, "$key.txt")
        if (cached.exists()) return cached.readText().ifBlank { null }
        val text = try {
            DocumentReader.read(appContext, e.uri, scans = false).text
        } catch (x: Exception) {
            "" // unreadable (scanned PDF, locked...): remember that too
        }
        runCatching { cache.mkdirs(); cached.writeText(text) }
        return text.ifBlank { null }
    }

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "XarvisPhoneSearch"
        private const val MAX_LISTED = 5000
        private const val MAX_DEPTH = 8
        private const val MAX_READ_FILES = 300
        private const val MAX_READ_MS = 40_000L
        private const val MAX_READ_BYTES = 8L * 1024 * 1024
        private const val MAX_FILE_CARDS = 8
        private const val MAX_SNIPPETS = 8
        const val MAX_PEER_FILES = 10
        /** Over the link in one answer (the relay and Tailscale on mobile data); a single file is capped at 25 MB elsewhere. */
        const val MAX_PEER_BYTES = 15_000_000L

        private val FILLER = setOf(
            "the", "a", "an", "my", "in", "on", "of", "for", "to", "and", "or", "file", "files", "folder", "phone",
            "find", "search", "show", "me", "is", "what", "where", "which", "from", "with", "please", "document", "documents",
        )

        /** The words of a search worth matching ("my passport number" -> passport, number). */
        fun words(query: String): List<String> =
            query.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length > 1 && it !in FILLER }.distinct()

        fun nameMatches(name: String, words: List<String>): Boolean {
            val n = name.lowercase()
            return words.all { n.contains(it) }
        }

        /**
         * Every word is in the file's name or the folders it's in ([path]); "blueprint" also finds "Blue Print"
         * and the other way round (spaces, dots and underscores don't count).
         */
        fun pathMatches(path: String, name: String, words: List<String>): Boolean {
            if (words.isEmpty()) return false
            val hay = "$path/$name".lowercase()
            val squashed = hay.replace(Regex("""[^\p{L}\p{N}]+"""), "")
            val joined = words.joinToString("")
            return words.all { hay.contains(it) || squashed.contains(it) } || (words.size > 1 && squashed.contains(joined))
        }

        /** How many of [words] are in the file's name or folders. */
        fun matchCount(path: String, name: String, words: List<String>): Int {
            val hay = "$path/$name".lowercase()
            val squashed = hay.replace(Regex("""[^\p{L}\p{N}]+"""), "")
            return words.count { hay.contains(it) || squashed.contains(it) }
        }

        fun readableKind(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in setOf("pdf", "docx", "xlsx", "pptx", "txt", "csv", "md", "json", "html", "htm", "xml", "log")

        /**
         * Lines of [text] that mention the search: all its words on one line first, else any of the
         * rarer (longer) ones. Each with a little of the line after it, for context.
         */
        fun snippetsIn(text: String, words: List<String>): List<String> {
            if (words.isEmpty()) return emptyList()
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            fun around(i: Int) = (lines[i] + (lines.getOrNull(i + 1)?.let { " / $it" } ?: "")).take(240)
            val all = lines.indices.filter { i -> words.all { lines[i].lowercase().contains(it) } }
            if (all.isNotEmpty()) return all.take(3).map(::around)
            if (words.size == 1) return emptyList()
            val key = words.filter { it.length >= 4 }
            return lines.indices.filter { i -> key.any { lines[i].lowercase().contains(it) } }.take(2).map(::around)
        }
    }
}
