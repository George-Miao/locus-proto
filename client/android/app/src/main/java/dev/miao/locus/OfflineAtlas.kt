package dev.miao.locus

import android.content.Context
import java.io.IOException
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.log.Logger

internal object OfflineAtlas {
    private val localOnly = OkHttpClient.Builder().addInterceptor { throw IOException("Local atlas only") }.build()

    fun initialize(context: Context) {
        MapLibre.getInstance(context.applicationContext)
        Logger.setVerbosity(Logger.NONE)
        HttpRequestUtil.setLogEnabled(false)
        HttpRequestUtil.setPrintRequestUrlOnFailure(false)
        HttpRequestUtil.setOkHttpClient(localOnly)
    }
}
