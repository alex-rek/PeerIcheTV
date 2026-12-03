package app.peertube.tv

import android.content.Context
import java.io.File
import okio.Path.Companion.toOkioPath

/** Disk cache housekeeping: one bounded thumbnail cache, no leftover update APKs, and a size breakdown for Settings. */
internal object AppCache {
    const val IMAGE_CACHE_DIR = "coil3_disk_cache"
    const val IMAGE_CACHE_MAX_BYTES = 100L * 1024L * 1024L
    private const val LEGACY_HTTP_CACHE_DIR = "thumbnail_http_cache"
    const val UPDATE_APK_NAME = "peertubetv-update.apk"
    private const val STALE_APK_MS = 6L * 60L * 60L * 1000L

    data class Entry(val name: String, val bytes: Long)

    @Volatile private var imageDiskCache: coil3.disk.DiskCache? = null

    /** A single disk cache instance shared by every image loader the app builds (several instances on one directory corrupt it). */
    fun imageDiskCache(context: Context): coil3.disk.DiskCache = imageDiskCache ?: synchronized(this) {
        imageDiskCache ?: run {
            val dir = File(context.applicationContext.cacheDir, IMAGE_CACHE_DIR)
            coil3.disk.DiskCache.Builder()
                .directory(dir.toOkioPath())
                .maxSizeBytes(IMAGE_CACHE_MAX_BYTES)
                .build()
                .also { imageDiskCache = it }
        }
    }

    /** Called once at startup on a background thread. */
    fun cleanupOnStart(context: Context) {
        runCatching {
            val legacy = File(context.cacheDir, LEGACY_HTTP_CACHE_DIR)
            if (legacy.exists()) {
                android.util.Log.i("AppCache", "Removing $LEGACY_HTTP_CACHE_DIR: ${sizeOf(legacy)} bytes")
                legacy.deleteRecursively()
            }
        }
        runCatching { cleanupUpdateApk(context) }
    }

    private fun cleanupUpdateApk(context: Context) {
        val apk = File(context.cacheDir, UPDATE_APK_NAME)
        if (!apk.exists()) return
        val installed = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        }.getOrDefault(Long.MAX_VALUE)
        val archive = runCatching { context.packageManager.getPackageArchiveInfo(apk.path, 0) }.getOrNull()
        val archiveVersion = archive?.let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() }
        // Keep a newer APK that is still waiting for the installer; drop it once installed, unreadable or old.
        val alreadyInstalled = archiveVersion == null || archiveVersion <= installed
        val stale = System.currentTimeMillis() - apk.lastModified() > STALE_APK_MS
        if (alreadyInstalled || stale) {
            android.util.Log.i("AppCache", "Removing $UPDATE_APK_NAME: ${apk.length()} bytes")
            apk.delete()
        }
    }

    /** Every folder Android counts as this app's cache, including device-protected storage. */
    private fun cacheRoots(context: Context): List<Pair<String, File>> {
        val roots = mutableListOf("" to context.cacheDir, "code_cache/" to context.codeCacheDir)
        context.externalCacheDirs.filterNotNull().forEach { roots += "external/" to it }
        if (android.os.Build.VERSION.SDK_INT >= 24) runCatching {
            val de = context.createDeviceProtectedStorageContext()
            roots += "de/" to de.cacheDir
            roots += "de/code_cache/" to de.codeCacheDir
        }
        return roots.distinctBy { it.second.absolutePath }
    }

    fun usage(context: Context): List<Entry> =
        cacheRoots(context).flatMap { (prefix, root) ->
            root.listFiles().orEmpty().map { Entry(prefix + it.name, sizeOf(it)) }
        }.filter { it.bytes > 0 }.sortedByDescending { it.bytes }

    /** The cache size Android itself reports for this app (what the system settings show), or null before Android 8. */
    fun systemCacheBytes(context: Context): Long? {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        return runCatching {
            val manager = context.getSystemService(android.app.usage.StorageStatsManager::class.java)
            manager.queryStatsForPackage(android.os.storage.StorageManager.UUID_DEFAULT, context.packageName, android.os.Process.myUserHandle()).cacheBytes
        }.getOrNull()
    }

    fun clear(context: Context) {
        runCatching { coil3.SingletonImageLoader.get(context).memoryCache?.clear() }
        runCatching { imageDiskCache(context).clear() }
        cacheRoots(context).filter { !it.first.contains("code_cache") }.forEach { (_, root) ->
            root.listFiles().orEmpty().forEach { if (it.name != IMAGE_CACHE_DIR) it.deleteRecursively() }
        }
    }

    private fun sizeOf(file: File): Long =
        if (file.isDirectory) file.walkBottomUp().filter { it.isFile }.sumOf { it.length() } else file.length()

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.getDefault(), "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(java.util.Locale.getDefault(), "%d KB", (bytes + 1023) / 1024)
    }
}
