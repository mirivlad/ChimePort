package top.mirv.chimeport

internal data class UpdateRelease(val version: String, val code: Long, val notes: String) {
    val tag get() = "android-v$version"
    val asset get() = "ChimePort-android-$code.apk"
}

internal object UpdatePolicy {
    private val tagPattern = Regex("android-v([0-9]+\\.[0-9]+\\.[0-9]+)")
    private val apkPattern = Regex("ChimePort-android-([1-9][0-9]{0,9})\\.apk")
    fun candidate(tag: String, assets: List<String>, notes: String): UpdateRelease? {
        val version = tagPattern.matchEntire(tag)?.groupValues?.get(1) ?: return null
        val code = assets.mapNotNull { apkPattern.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
            .singleOrNull() ?: return null
        if (code > 2100000000L || "SHA256SUMS.txt" !in assets) return null
        return UpdateRelease(version, code, notes.take(12000))
    }
    fun newer(installed: Long, releases: List<UpdateRelease>): UpdateRelease? =
        releases.filter { it.code > installed }.maxByOrNull { it.code }

    fun checksum(text: String, asset: String): String? {
        val matches = text.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[1].removePrefix("*") == asset &&
                parts[0].matches(Regex("[a-fA-F0-9]{64}"))) parts[0].lowercase() else null
        }.toList()
        return matches.singleOrNull()
    }

    fun allowedDownloadHost(host: String) = host in setOf(
        "github.com", "api.github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"
    )
}
