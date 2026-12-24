package app.pocketfoundry.core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings
import app.pocketfoundry.core.system.TAG
import app.pocketfoundry.core.system.untarXz
import java.io.File

object Runtime {
    @Volatile private var bundledVersion: String? = null

    fun version(context: Context): String =
        bundledVersion ?: asset(context, "runtime.version").also { bundledVersion = it }

    private fun asset(context: Context, name: String) =
        context.assets.open(name).bufferedReader().use { it.readText() }.trim()

    fun misplaced(context: Context): String? {
        val built = asset(context, "runtime.prefix")
        val here = Paths(context).prefix
        return if (File(built).canonicalPath == here.canonicalPath) null else "built for $built, unpacked at $here"
    }

    fun isInstalled(context: Context): Boolean {
        val stamp = Paths(context).runtimeVersion
        return stamp.exists() && stamp.readText().trim() == version(context)
    }

    @Synchronized
    fun prepare(context: Context) {
        val paths = Paths(context)
        if (!isInstalled(context)) install(context, paths)
        paths.home.mkdirs()
        paths.logs.mkdirs()
        migrateWriteData(paths)
        writeProperties(paths)
        writeResolvConf(context, paths)
        writeFrameRate(context)
    }

    /** write-data переехал в Android/media/<pkg>/Factorio. Переносим старый приватный,
     *  не удаляя оригинал и не перезаписывая существующее. Один раз, по маркеру. */
    private fun migrateWriteData(paths: Paths) {
        paths.gameData.mkdirs(); paths.mods.mkdirs(); paths.saves.mkdirs()
        val marker = File(paths.gameData, ".migrated")
        val old = File(paths.files, "factorio")
        if (marker.exists() || old.path == paths.gameData.path || !old.isDirectory) return
        old.walkTopDown().forEach { src ->
            val dst = File(paths.gameData, src.relativeTo(old).path)
            if (src.isDirectory) dst.mkdirs()
            else if (!dst.exists()) {
                dst.parentFile?.mkdirs()
                runCatching { src.copyTo(dst, overwrite = false) }
                    .onFailure { Log.w(TAG, "write-data migration: ${src.name}", it) }
            }
        }
        runCatching { marker.createNewFile() }
        Log.i(TAG, "write-data now at ${paths.gameData.path}")
    }

    private fun install(context: Context, paths: Paths) {
        paths.prefix.deleteRecursively()
        context.assets.open("runtime.tar.xz").use { untarXz(it, paths.files) }
        paths.tmp.mkdirs()
        paths.runtimeVersion.writeText(version(context))
    }

    val properties: Map<String, String> by lazy {
        val property = Regex("""\[([^\]]*)]: \[(.*)]""")
        runCatching {
            ProcessBuilder("/system/bin/getprop").start().inputStream.bufferedReader().useLines { output ->
                output.mapNotNull { property.matchEntire(it)?.destructured }
                    .associate { (name, value) -> name to value }
            }
        }.onFailure { Log.w(TAG, "Couldn't read Android's properties", it) }.getOrDefault(emptyMap())
    }

    val vndk: String get() = properties["ro.vndk.version"].orEmpty()

    private fun writeProperties(paths: Paths) {
        paths.androidProperties.writeText(properties.entries.joinToString("") { "${it.key}=${it.value}\n" })
    }

    private fun writeResolvConf(context: Context, paths: Paths) {
        val servers = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm.activeNetwork?.let { cm.getLinkProperties(it)?.dnsServers }.orEmpty().mapNotNull { it.hostAddress }
        }.onFailure { Log.w(TAG, "Couldn't read the DNS servers", it) }.getOrDefault(emptyList())
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        paths.resolvConf.writeText(servers.joinToString("") { "nameserver $it\n" })
    }

    fun setFrameRate(context: Context, fps: Int) {
        Settings(context).frameRate = fps
        writeFrameRate(context)
    }

    private fun writeFrameRate(context: Context) {
        val file = Paths(context).frameRate
        if (file.parentFile?.isDirectory == true) file.writeText("${Settings(context).frameRate}\n")
    }
}
