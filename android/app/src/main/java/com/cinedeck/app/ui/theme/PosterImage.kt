package com.cinedeck.app.ui.theme

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object PosterImageLoader {

    @Volatile
    private var initialized = false

    /**
     * 极速防卡顿海报加载器：
     * - IPv4 优先 DNS：彻底避免国内宽带/电视盒子 IPv6 连接干等 5 秒超时再回退 IPv4 的问题
     * - 快速超时 (4s 建连 / 7s 读取)：单张死图绝不霸占通道拖慢整屏其他海报
     * - 单域名并发 12 / 总并发 48 + Keep-Alive 长连接复用 + 断连快速重试 1 次
     * - 兼容豆瓣 Referer 防盗链与采集站过期/自签名图片 CDN 证书
     * - RGB_565 解码（内存减半、渲染翻倍）+ 150MB 持久化磁盘缓存
     */
    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            val dispatcher = Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 12
            }

            // IPv4 优先解析，杜绝电视上 IPv6 假连通导致的 5 秒白等
            val ipv4FirstDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = Dns.SYSTEM.lookup(hostname)
                    val v4 = all.filterIsInstance<Inet4Address>()
                    val others = all.filter { it !is Inet4Address }
                    return if (v4.isNotEmpty()) v4 + others else all
                }
            }

            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = runCatching {
                SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                }
            }.getOrNull()

            val okHttpBuilder = OkHttpClient.Builder()
                .dns(ipv4FirstDns)
                .dispatcher(dispatcher)
                .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val builder = orig.newBuilder()
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36"
                        )
                        .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
                    if (orig.url.host.contains("doubanio.com", ignoreCase = true)) {
                        builder.header("Referer", "https://movie.douban.com/")
                    }
                    val req = builder.build()
                    try {
                        chain.proceed(req)
                    } catch (e: IOException) {
                        // 仅在网络重置/断连时立即换新连接重试 1 次
                        chain.proceed(req)
                    }
                }

            if (sslContext != null) {
                okHttpBuilder.sslSocketFactory(sslContext.socketFactory, trustAll)
                okHttpBuilder.hostnameVerifier { _, _ -> true }
            }

            val loader = ImageLoader.Builder(appCtx)
                .okHttpClient(okHttpBuilder.build())
                .bitmapConfig(Bitmap.Config.RGB_565)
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
                .crossfade(80)
                .build()

            Coil.setImageLoader(loader)
            initialized = true
        }
    }

    /** 仅在首页/搜索结果做极少量预加载，不与片库当前可见卡片抢带宽 */
    fun prefetch(context: Context, urls: List<String>, maxCount: Int = 6) {
        val loader = Coil.imageLoader(context)
        urls.asSequence()
            .filter { it.startsWith("http") }
            .distinct()
            .take(maxCount)
            .forEach { url ->
                val req = ImageRequest.Builder(context)
                    .data(url)
                    .size(260, 390)
                    .precision(Precision.INEXACT)
                    .bitmapConfig(Bitmap.Config.RGB_565)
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
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    if (url.isBlank()) return
    val context = LocalContext.current
    val request = remember(url) {
        ImageRequest.Builder(context)
            .data(url)
            .size(260, 390)
            .precision(Precision.INEXACT)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .crossfade(false)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = ContentScale.Crop,
        modifier = modifier
    )
}
