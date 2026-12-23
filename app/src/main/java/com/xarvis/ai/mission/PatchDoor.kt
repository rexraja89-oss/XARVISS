package com.xarvis.ai.mission

import org.json.JSONObject

/**
 * Who may fetch what through [PatchProvider] (pure, PatchDoorTest). `games.json` in Rex's private bridge repo lists his
 * own games: `{"<package>": {"repo": "owner/name", "branch": "patches", "cert": "<sha-256 of the app's signing certificate>"}}`.
 */
object PatchDoor {
    class Door(val owner: String, val repo: String, val branch: String)

    private val FILE = Regex("""latest|f/[0-9a-f]{64}""")
    private val BRANCH = Regex("""[A-Za-z0-9._-]{1,60}""")

    /** Only the signed list and pieces named by their fingerprint: no other file of the repo can be asked for. */
    fun file(path: String?): String? = path?.trim('/')?.takeIf { FILE.matches(it) }

    /** The caller's entry, only for an app on Rex's list, signed with the listed key, in the bridge owner's own repos. */
    fun find(games: String, pkg: String?, certs: List<String>, bridgeOwner: String): Door? {
        val e = runCatching { JSONObject(games).optJSONObject(pkg ?: return null) }.getOrNull() ?: return null
        val cert = e.optString("cert").replace(":", "").lowercase()
        if (cert.length != 64 || certs.none { it.equals(cert, ignoreCase = true) }) return null
        val (owner, name) = Mission.split(e.optString("repo")) ?: return null
        val branch = e.optString("branch").ifBlank { "patches" }
        if (!owner.equals(bridgeOwner, ignoreCase = true) || !BRANCH.matches(branch)) return null
        return Door(owner, name, branch)
    }
}
