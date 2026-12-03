package app.peertube.tv

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps on-device translation models bounded. Translating video titles downloads a model
 * (tens of MB) for every language it meets; without a limit they piled up to ~900 MB on a TV.
 * We keep the [MAX_LANGUAGES] most recently used languages and delete the rest; a removed
 * language is simply downloaded again the next time it is needed.
 */
internal object TranslationModels {
    const val MAX_LANGUAGES = 6
    private const val PREFS = "translation_models"
    private const val MODELS_DIR = "com.google.mlkit.translate.models"
    private const val IN_USE_GUARD_MS = 15L * 60L * 1000L
    private const val STARTUP_DELAY_SECONDS = 30L

    @Volatile private var appContext: Context? = null
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "translation-models").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun start(context: Context) {
        appContext = context.applicationContext
        worker.schedule({ runCatching { prune() } }, STARTUP_DELAY_SECONDS, TimeUnit.SECONDS)
    }

    /** Records that these languages were just used, so they are the last to be removed. */
    fun markUsed(vararg languages: String) {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            languages.filter(String::isNotBlank).forEach { putLong(it, now) }
        }.apply()
    }

    /** Called after a model may have been downloaded. */
    fun schedulePrune() {
        worker.execute { runCatching { prune() } }
    }

    private fun prune() {
        val context = appContext ?: return
        val manager = RemoteModelManager.getInstance()
        val downloaded = Tasks.await(manager.getDownloadedModels(TranslateRemoteModel::class.java), 30, TimeUnit.SECONDS)
            .map { it.language }.toSet()
        // English is the pivot for every translation, and the interface language is the usual target.
        val protected = setOf("en", currentInterfaceTranslationLanguage(context))
        val now = System.currentTimeMillis()
        val ranked = downloaded.filter { it !in protected }.sortedByDescending { lastUsed(context, it) }
        ranked.drop(MAX_LANGUAGES)
            .filter { now - lastUsed(context, it) > IN_USE_GUARD_MS }
            .forEach { language ->
                runCatching { Tasks.await(manager.deleteDownloadedModel(TranslateRemoteModel.Builder(language).build()), 30, TimeUnit.SECONDS) }
                    .onSuccess { android.util.Log.i("TranslationModels", "Removed translation model: $language") }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(language).apply()
            }
        val kept = Tasks.await(manager.getDownloadedModels(TranslateRemoteModel::class.java), 30, TimeUnit.SECONDS).map { it.language }.toSet()
        removeOrphanFolders(context, kept)
        android.util.Log.i("TranslationModels", "Kept translation models: ${kept.sorted()}")
    }

    /**
     * ML Kit can leave a deleted language's pair folders (for example "en_ko" with its dictionaries)
     * on disk. Remove pair folders whose languages are no longer downloaded.
     */
    private fun removeOrphanFolders(context: Context, kept: Set<String>) {
        val pair = Regex("^([a-z]{2,3})_([a-z]{2,3})$")
        modelsDir(context).listFiles().orEmpty().filter { it.isDirectory }.forEach { dir ->
            val match = pair.matchEntire(dir.name)
            val languages = match?.groupValues?.drop(1)
            val orphan = languages != null && languages.any { it != "en" && it !in kept }
            if (orphan) {
                android.util.Log.i("TranslationModels", "Removing leftover translation folder: ${dir.name}")
                dir.deleteRecursively()
            }
        }
    }

    /** When the language was last used; for models downloaded before tracking began, the model folder's date. */
    private fun lastUsed(context: Context, language: String): Long {
        val recorded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(language, 0L)
        if (recorded > 0L) return recorded
        return modelsDir(context).listFiles().orEmpty()
            .filter { dir -> dir.name.split('_').contains(language) }
            .maxOfOrNull { it.lastModified() } ?: 0L
    }

    private fun modelsDir(context: Context) = File(context.noBackupFilesDir, MODELS_DIR)

    data class Usage(val bytes: Long, val languages: Int)

    fun usage(context: Context): Usage {
        val dir = modelsDir(context)
        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val languages = dir.listFiles().orEmpty().filter { it.isDirectory }
            .flatMap { it.name.split('_') }.filter { it.length in 2..3 && it != "en" }.toSet().size
        return Usage(bytes, languages)
    }
}
