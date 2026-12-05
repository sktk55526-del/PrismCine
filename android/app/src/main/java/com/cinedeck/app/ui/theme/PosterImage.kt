package com.cinedeck.app.ui.theme

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.Coil
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

object PosterImageLoader {

    @Volatile
    private var initialized = false

    /**
     * 配置全局高速海报加载器：
     * - 同域名并发从默认 5 提升至 16（一屏海报同时下载不排队）
     * - 开启 150MB 本地磁盘缓存 + 25% 内存缓存
     * - 自动附带浏览器 User-Agent，避免图床限速
     */
    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            val dispatcher = Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 16
            }
            val okHttp = OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val builder = orig.newBuilder()
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
                        )
                    if (orig.url.host.contains("doubanio.com", ignoreCase = true)) {
                        builder.header("Referer", "https://movie.douban.com/")
                    }
                    chain.proceed(builder.build())
                }
                .build()

            val loader = ImageLoader.Builder(appCtx)
                .okHttpClient(okHttp)
                .memoryCache {
                    MemoryCache.Builder(appCtx)
                        .maxSizePercent(0.25)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(appCtx.cacheDir, "poster_disk_cache"))
                        .maxSizeBytes(150L * 1024L * 1024L)
                        .build()
                }
                .respectCacheHeaders(false)
                .crossfade(160)
                .build()

            Coil.setImageLoader(loader)
            initialized = true
        }
    }

    /** 后台静默预加载前 N 张海报到内存与磁盘缓存 */
    fun prefetch(context: Context, urls: List<String>, maxCount: Int = 18) {
        val loader = Coil.imageLoader(context)
        urls.asSequence()
            .filter { it.startsWith("http") }
            .distinct()
            .take(maxCount)
            .forEach { url ->
                val req = ImageRequest.Builder(context)
                    .data(url)
                    .size(320, 480)
                    .precision(Precision.INEXACT)
                    .diskCachePolicy(CachePolicy.ENABLED)
                    .memoryCachePolicy(CachePolicy.ENABLED)
                    .build()
                loader.enqueue(req)
            }
    }
}

@Composable
fun CinePosterImage(
    url: String,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    if (!url.startsWith("http")) return
    val context = LocalContext.current
    AsyncImage(
        model = ImageRequest.Builder(context)
            .data(url)
            .size(320, 480)
            .precision(Precision.INEXACT)
            .crossfade(160)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .build(),
        contentDescription = contentDescription,
        contentScale = ContentScale.Crop,
        modifier = modifier
    )
}
