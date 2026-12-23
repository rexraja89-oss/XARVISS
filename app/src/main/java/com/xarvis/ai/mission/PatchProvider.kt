package com.xarvis.ai.mission

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.xarvis.ai.XarvisApp
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/**
 * Small updates for Rex's own games on this phone (24 Dec 2026: "a update notice inside the game… only patches"). A game
 * without internet asks `content://com.xarvis.ai.patches/latest` or `/f/<sha-256>`; XARVIS fetches that one file from the
 * game's private repo with Rex's GitHub key and hands it over, never the key. Read only; who may ask: [PatchDoor].
 */
class PatchProvider : ContentProvider() {
    @Volatile private var games: Pair<Long, String>? = null

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val file = PatchDoor.file(uri.path) ?: throw FileNotFoundException("no such file")
        val pkg = callingPackage ?: throw FileNotFoundException("who is asking?")
        val app = context!!.applicationContext as XarvisApp
        val certs = certs(pkg)
        try {
            val token = app.core.githubKey() ?: throw FileNotFoundException("no GitHub key here")
            val (owner, name) = Mission.split(MissionBridge.repo(app)) ?: throw FileNotFoundException("no bridge repo here")
            val now = System.currentTimeMillis()
            val list = games?.takeIf { now - it.first in 0..600_000 }?.second
                ?: BridgeRepo(token, owner, name).text("games.json").also { games = now to it }
            val door = PatchDoor.find(list, pkg, certs, owner) ?: throw FileNotFoundException("not one of Rex's games")
            val bytes = BridgeRepo(token, door.owner, door.repo).bytes(file, door.branch)
            val tmp = File.createTempFile("patch", null, app.cacheDir)
            try {
                tmp.writeBytes(bytes)
                return ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally {
                tmp.delete() // the open file stays readable
            }
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: Exception) {
            throw FileNotFoundException(e.message ?: "couldn't fetch it")
        }
    }

    private fun certs(pkg: String): List<String> = runCatching {
        val info = context!!.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
        info?.apkContentsSigners.orEmpty().map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }.getOrDefault(emptyList())

    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
