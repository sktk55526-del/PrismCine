package com.cinedeck.app.bridge

import android.app.ActivityManager
import android.content.Context
import android.os.Build

data class DeviceAdaptationProfile(
    val brandLabel: String,
    val chipLabel: String,
    val ramGbText: String,
    val isLowRam: Boolean,
    val preferExoPlayer: Boolean,
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackStartMs: Int,
    val rebufferMs: Int,
    val lowPowerGlass: Boolean,
    val summaryText: String
)

/**
 * 电视机型、芯片与内存智能识别适配引擎：
 * - 自动识别 华为/荣耀智慧屏 (鸿鹄/海思)、小米/红米电视 (晶晨/联发科)、海信/TCL/雷鸟/索尼/当贝等设备
 * - 根据真实运存 (1.5GB/2GB vs 3GB/4GB+) 自动分配最稳的 ExoPlayer 缓冲与液态玻璃功耗档位
 */
object TvDeviceProfiler {

    fun detect(context: Context): DeviceAdaptationProfile {
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val brand = (Build.BRAND ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val hardware = (Build.HARDWARE ?: "").trim()
        val board = (Build.BOARD ?: "").trim()
        val allText = "$manufacturer $brand $model $hardware $board".lowercase()

        // 读取真实物理运存 (GB)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamBytes = memInfo.totalMem.coerceAtLeast(1024L * 1024L * 1024L)
        val ramGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        val ramGbText = String.format("%.1fGB", ramGb)
        val isLowRam = ramGb <= 2.3

        val brandLabel = when {
            allText.contains("honor") || model.startsWith("OSC", true) || model.startsWith("LRA", true) -> "荣耀智慧屏"
            allText.contains("huawei") || allText.contains("hisilicon") || allText.contains("honghu") || allText.contains("hi3751") -> "华为智慧屏"
            allText.contains("redmi") -> "红米电视"
            allText.contains("xiaomi") || allText.contains("mitv") || allText.contains("mibox") -> "小米电视"
            allText.contains("tcl") || allText.contains("ffalcon") -> "TCL / 雷鸟电视"
            allText.contains("hisense") || allText.contains("vidda") -> "海信 / Vidda 电视"
            allText.contains("sony") || allText.contains("bravia") -> "索尼 BRAVIA"
            allText.contains("skyworth") || allText.contains("coocaa") -> "创维 / 酷开电视"
            allText.contains("dangbei") -> "当贝盒子/投影"
            allText.contains("google") || allText.contains("sdk_gphone") || allText.contains("ranchu") || allText.contains("goldfish") -> "Android TV 模拟器"
            else -> "$manufacturer $model".trim().ifBlank { "Android TV 设备" }
        }

        val chipLabel = when {
            allText.contains("hi3751") || allText.contains("honghu") || allText.contains("hisilicon") -> "海思鸿鹄架构"
            allText.contains("amlogic") || allText.contains("meson") || allText.contains("t972") || allText.contains("t982") -> "晶晨 Amlogic"
            allText.contains("mtk") || allText.contains("mt5") || allText.contains("mt9") || allText.contains("mediatek") -> "联发科 MTK"
            allText.contains("rk3") || allText.contains("rockchip") -> "瑞芯微 Rockchip"
            allText.contains("sunxi") || allText.contains("allwinner") -> "全志 Allwinner"
            allText.contains("ranchu") || allText.contains("goldfish") -> "x86 虚拟平台"
            else -> hardware.ifBlank { "标准电视平台" }
        }

        val isHuaweiHonor = brandLabel.contains("华为") || brandLabel.contains("荣耀")
        val lowPowerGlass = isLowRam || isHuaweiHonor || Build.VERSION.SDK_INT < Build.VERSION_CODES.S

        // 根据内存与芯片自动分配最稳的缓冲档位：
        // - 2GB 及以下（如荣耀 X1 / 华为 SE / 红米入门款）：紧凑内存缓冲防 OOM，0.5s 秒开
        // - 3GB 及以上（小米中高端 / 旗舰电视）：大缓冲 55s，快进更丝滑
        val (minBuf, maxBuf, startMs, rebufMs) = if (isLowRam) {
            Quad(10_000, 28_000, 500, 900)
        } else {
            Quad(18_000, 55_000, 500, 1_000)
        }

        val modeTag = when {
            isHuaweiHonor -> "ExoPlayer 鸿鹄原色直出 + 轻量省内存"
            isLowRam -> "ExoPlayer 原生硬解 + 省内存防卡顿"
            else -> "ExoPlayer 原生硬解 + 大缓冲极速模式"
        }

        return DeviceAdaptationProfile(
            brandLabel = brandLabel,
            chipLabel = chipLabel,
            ramGbText = ramGbText,
            isLowRam = isLowRam,
            preferExoPlayer = true,
            minBufferMs = minBuf,
            maxBufferMs = maxBuf,
            playbackStartMs = startMs,
            rebufferMs = rebufMs,
            lowPowerGlass = lowPowerGlass,
            summaryText = "$brandLabel · $chipLabel · $ramGbText · $modeTag"
        )
    }

    private data class Quad(val a: Int, val b: Int, val c: Int, val d: Int)
}
