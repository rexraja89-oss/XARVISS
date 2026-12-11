package com.xarvis.ai.mission

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.xarvis.ai.tools.PermissionGate
import java.io.File

/**
 * The `upload` mission step (25 Nov 2026, for the YouTube channel): the phone's newest screen recording / video /
 * picture / screenshot goes to the private bridge repo's "media" release, where Claude edits it into a video.
 * Only the single newest item of the kind the mission names, only to Rex's private repo.
 */
object MediaUpload {
    private const val MAX_BYTES = 1_500L * 1024 * 1024 // GitHub takes up to 2 GB an asset
    /** 11 Dec 2026: "upload video 8" reached Rex's own big private videos. Picked by number, a video or picture
     *  over this size is refused: Claude's clips are a few MB. Screen recordings (Claude's own) and files picked
     *  by name (`upload video named …`, seen first with `list videos`) may still be big. */
    const val BY_NUMBER_MAX = 100L * 1024 * 1024

    private class Item(val uri: Uri, val name: String, val size: Long)

    fun permissionFor(what: String) =
        if (what == "recording" || what == "video") Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_MEDIA_IMAGES

    /** Uploads; a line for the report. Throws with a plain reason when it can't. */
    fun upload(c: Context, gh: BridgeRepo, missionId: String, what: String, nth: Int = 1, named: String = ""): String {
        val perm = permissionFor(what)
        if (Build.VERSION.SDK_INT >= 33 && !PermissionGate.has(c, perm)) {
            // Android's own permission box; Hands keeps XARVIS allowed to open screens from the background.
            c.startActivity(Intent(c, MissionActivity::class.java).putExtra(MissionActivity.EXTRA_ASK, perm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            throw IllegalStateException("XARVIS may not see ${if (perm.endsWith("VIDEO")) "videos" else "pictures"} yet: Android's permission box is open now (tap Allow, then upload again)")
        }
        val item = if (named.isNotBlank()) byName(c, what, named)
            else newest(c, what, nth) ?: throw IllegalStateException(if (nth == 1) "no $what found on this phone" else "there aren't $nth ${what}s on this phone")
        tooBigByNumber(what, named.isNotBlank(), item.size)?.let { throw IllegalStateException("${item.name}: $it") }
        if (item.size > MAX_BYTES) throw IllegalStateException("${item.name} is ${item.size / 1_048_576} MB, more than GitHub takes")
        val dir = File(c.cacheDir, "mission-upload").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val safe = item.name.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val file = File(dir, "$missionId-$safe")
        try {
            c.contentResolver.openInputStream(item.uri)?.use { input -> file.outputStream().use { input.copyTo(it, 1 shl 16) } }
                ?: throw IllegalStateException("Android wouldn't open ${item.name}")
            val r = gh.uploadAsset(TAG, file)
            if (!r.ok) throw IllegalStateException("GitHub upload failed: ${r.message}")
            return "uploaded ${item.name} (${"%.1f".format(file.length() / 1_048_576.0)} MB) as release \"$TAG\" asset ${file.name}"
        } finally {
            file.delete()
        }
    }

    /** Why a file picked by number is refused, or null. Pure, tested. */
    fun tooBigByNumber(what: String, byName: Boolean, size: Long): String? =
        if (byName || what == "recording" || size <= BY_NUMBER_MAX) null
        else "${size / 1_048_576} MB is too big to take by number (it may be one of Rex's own videos): check with `list ${what}s`, then `upload $what named …`"

    /** `list videos 15`: the newest N, one line each: name · size · date. Nothing is uploaded. */
    fun list(c: Context, what: String, n: Int): String {
        val perm = permissionFor(what)
        if (Build.VERSION.SDK_INT >= 33 && !PermissionGate.has(c, perm)) throw IllegalStateException("XARVIS may not see ${what}s yet")
        val (table, where, args) = query(what)
        val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED)
        val out = ArrayList<String>()
        val fmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US)
        c.contentResolver.query(table, cols, where, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
            while (out.size < n && cur.moveToNext())
                out += "${out.size + 1}. ${cur.getString(0)} · ${"%.1f".format(cur.getLong(1) / 1_048_576.0)} MB · ${fmt.format(java.util.Date(cur.getLong(2) * 1000))}"
        }
        return if (out.isEmpty()) "no ${what}s on this phone" else "newest ${what}s:\n" + out.joinToString("\n")
    }

    private fun query(what: String): Triple<Uri, String?, Array<String>?> {
        val video = what == "recording" || what == "video"
        val table = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return when (what) {
            "recording" -> Triple(table, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("%Screen recordings%"))
            "screenshot" -> Triple(table, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("%Screenshots%"))
            else -> Triple(table, null, null)
        }
    }

    /** Exactly one file whose name contains [part] (case ignored); several or none → a plain reason. */
    private fun byName(c: Context, what: String, part: String): Item {
        val (table, where0, args0) = query(what)
        val where = listOfNotNull(where0, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?").joinToString(" AND ")
        val args = (args0?.toList() ?: emptyList()) + "%$part%"
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        val found = ArrayList<Item>()
        c.contentResolver.query(table, cols, where, args.toTypedArray(), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
            while (found.size < 4 && cur.moveToNext()) {
                val id = cur.getLong(0)
                found += Item(ContentUris.withAppendedId(table, id), cur.getString(1) ?: "item-$id", cur.getLong(2))
            }
        }
        return when (found.size) {
            0 -> throw IllegalStateException("no $what named like \"$part\"")
            1 -> found[0]
            else -> throw IllegalStateException("${if (found.size > 3) "several" else found.size} ${what}s match \"$part\" (${found.take(3).joinToString { it.name }}): give more of the name")
        }
    }

    private fun newest(c: Context, what: String, nth: Int): Item? {
        val video = what == "recording" || what == "video"
        val table = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val where = when (what) {
            "recording" -> "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            "screenshot" -> "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            else -> null
        }
        val args = when (what) {
            "recording" -> arrayOf("%Screen recordings%")
            "screenshot" -> arrayOf("%Screenshots%")
            else -> null
        }
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        c.contentResolver.query(table, cols, where, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
            if (!cur.moveToPosition(nth - 1)) return null
            val id = cur.getLong(0)
            return Item(ContentUris.withAppendedId(table, id), cur.getString(1) ?: "item-$id", cur.getLong(2))
        }
        return null
    }

    const val TAG = "media"
}
