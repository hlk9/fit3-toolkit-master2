package dev.fit3.koreader

import android.content.Context

data class KoReaderConfig(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    val nextPath: String = DEFAULT_NEXT_PATH,
    val prevPath: String = DEFAULT_PREV_PATH,
    val lightPath: String = DEFAULT_LIGHT_PATH,
    val deviceAddress: String = "",
    val deviceName: String = "",
) {
    fun buildUrl(path: String): String {
        val cleanHost = normalizeHost(host)
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return "http://$cleanHost:$port$cleanPath"
    }

    fun nextUrl(): String = buildUrl(nextPath)
    fun prevUrl(): String = buildUrl(prevPath)
    fun lightUrl(): String = buildUrl(lightPath)

    companion object {
        const val DEFAULT_HOST = "192.168.0.114"
        const val DEFAULT_PORT = 8080
        const val DEFAULT_NEXT_PATH = "/koreader/event/GotoViewRel/1"
        const val DEFAULT_PREV_PATH = "/koreader/event/GotoViewRel/-1"
        const val DEFAULT_LIGHT_PATH = "/koreader/event/ToggleFrontlight"

        fun normalizeHost(raw: String): String =
            raw.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .trimEnd('/')
    }
}

object AppPrefs {
    private const val PREFS_NAME = "fit3_koreader_prefs"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    private const val KEY_NEXT_PATH = "next_path"
    private const val KEY_PREV_PATH = "prev_path"
    private const val KEY_LIGHT_PATH = "light_path"
    private const val KEY_DEVICE_ADDR = "device_address"
    private const val KEY_DEVICE_NAME = "device_name"

    fun load(context: Context): KoReaderConfig {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return KoReaderConfig(
            host = sp.getString(KEY_HOST, KoReaderConfig.DEFAULT_HOST) ?: KoReaderConfig.DEFAULT_HOST,
            port = sp.getInt(KEY_PORT, KoReaderConfig.DEFAULT_PORT),
            nextPath = sp.getString(KEY_NEXT_PATH, KoReaderConfig.DEFAULT_NEXT_PATH)
                ?: KoReaderConfig.DEFAULT_NEXT_PATH,
            prevPath = sp.getString(KEY_PREV_PATH, KoReaderConfig.DEFAULT_PREV_PATH)
                ?: KoReaderConfig.DEFAULT_PREV_PATH,
            lightPath = sp.getString(KEY_LIGHT_PATH, KoReaderConfig.DEFAULT_LIGHT_PATH)
                ?: KoReaderConfig.DEFAULT_LIGHT_PATH,
            deviceAddress = sp.getString(KEY_DEVICE_ADDR, "") ?: "",
            deviceName = sp.getString(KEY_DEVICE_NAME, "") ?: "",
        )
    }

    fun saveServer(
        context: Context,
        host: String,
        port: Int,
        nextPath: String = KoReaderConfig.DEFAULT_NEXT_PATH,
        prevPath: String = KoReaderConfig.DEFAULT_PREV_PATH,
        lightPath: String = KoReaderConfig.DEFAULT_LIGHT_PATH,
    ) {
        val cleanHost = KoReaderConfig.normalizeHost(host)
        val cleanNext = nextPath.trim().ifEmpty { KoReaderConfig.DEFAULT_NEXT_PATH }
        val cleanPrev = prevPath.trim().ifEmpty { KoReaderConfig.DEFAULT_PREV_PATH }
        val cleanLight = lightPath.trim().ifEmpty { KoReaderConfig.DEFAULT_LIGHT_PATH }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_HOST, cleanHost)
            .putInt(KEY_PORT, port)
            .putString(KEY_NEXT_PATH, if (cleanNext.startsWith("/")) cleanNext else "/$cleanNext")
            .putString(KEY_PREV_PATH, if (cleanPrev.startsWith("/")) cleanPrev else "/$cleanPrev")
            .putString(KEY_LIGHT_PATH, if (cleanLight.startsWith("/")) cleanLight else "/$cleanLight")
            .apply()
    }

    fun saveDevice(context: Context, address: String, name: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_DEVICE_ADDR, address)
            .putString(KEY_DEVICE_NAME, name)
            .apply()
    }
}
