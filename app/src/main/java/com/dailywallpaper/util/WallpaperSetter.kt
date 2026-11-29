package com.dailywallpaper.util

import android.app.WallpaperManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.math.max

/**
 * 壁纸设置 + "是否真的生效"的校验。
 *
 * 背景：不少机型（小米 / 华为 / 荣耀 / OPPO / vivo / 三星等自带桌面）和第三方桌面
 * 会接受 WallpaperManager 写入而不抛任何异常，但桌面显示的仍是旧壁纸——原因是
 * 主题壁纸引擎自管壁纸、桌面缓存了旧图，或当前桌面正被动态壁纸接管。
 * 老实现「不抛异常就当成功」于是出现"提示设置成功，壁纸却没换"。
 *
 * 现在流程：
 * 1. 依次尝试 4 条写入路径（setBitmap / 老式 setBitmap / setStream 单 SYSTEM / SYSTEM|LOCK）；
 * 2. 每条之后都用 WallpaperManager.getWallpaperId 是否变化 + 回读图指纹比对来确认生效；
 * 3. 锁屏单独写、单独校验，锁屏失败不影响主屏结论；
 * 4. 检测当前是否在跑动态壁纸（它会盖住静态壁纸，是"看起来没换"的常见真凶）；
 * 5. 校验不过时给出「走系统壁纸界面」的兜底通道（ACTION_ATTACH_DATA + FileProvider）。
 */
object WallpaperSetter {

    private const val TAG = "WallpaperSetter"

    /** 一次设置的完整结果 */
    data class ApplyResult(
        val systemApplied: Boolean,
        val lockApplied: Boolean,
        val liveWallpaper: String?,
        val message: String,
        /** 诊断明细（各写入路径的成败、尺寸、壁纸 id），用于"长按设为壁纸"排查 */
        val detail: String = ""
    ) {
        val applied: Boolean get() = systemApplied
    }

    /**
     * 设置壁纸并校验。调用方应放在后台线程（内部有短 sleep 等待系统落盘）。
     */
    fun applyWallpaper(context: Context, imageFile: File): ApplyResult {
        if (!imageFile.isFile || imageFile.length() <= 0L) {
            return ApplyResult(false, false, null, "壁纸文件不存在", "壁纸文件不存在或为空")
        }
        val wm = try {
            WallpaperManager.getInstance(context)
        } catch (t: Throwable) {
            return ApplyResult(
                false, false, null,
                "系统壁纸服务不可用：${t.javaClass.simpleName}",
                "WallpaperManager 获取失败：$t"
            )
        }

        val live = liveWallpaperName(context, wm)
        val target = desiredSize(context, wm)

        val bitmap = decodeForWallpaper(imageFile, target.first, target.second)
            ?: return ApplyResult(
                false, false, live,
                "图片解码失败，无法设置",
                "图片解码失败：${imageFile.absolutePath}"
            )

        val sourceSig = signature(bitmap)
        val beforeSystem = wallpaperId(wm, WallpaperManager.FLAG_SYSTEM)
        val failures = mutableListOf<String>()

        // ---------- 主屏：多路径写入，每条都校验 ----------
        var applied = false

        if (!applied) {
            applied = trySetBitmap(wm, bitmap, WallpaperManager.FLAG_SYSTEM)
            if (!applied) failures += "setBitmap(FLAG_SYSTEM) 未生效"
        }
        if (!applied) {
            // 部分 ROM 对 which 参数处理有 bug，只认老接口
            applied = tryLegacySetBitmap(wm, bitmap)
            if (!applied) failures += "setBitmap(legacy) 未生效"
        }
        if (!applied) {
            applied = trySetStream(wm, imageFile, WallpaperManager.FLAG_SYSTEM)
            if (!applied) failures += "setStream(FLAG_SYSTEM) 未生效"
        }
        if (!applied) {
            applied = trySetStream(
                wm, imageFile,
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            )
            if (!applied) failures += "setStream(FLAG_SYSTEM|LOCK) 未生效"
        }

        // 系统落盘是异步的，最后再等一拍确认一次
        if (!applied) {
            applied = confirm(wm, beforeSystem, sourceSig, waitRounds = 6, firstDelay = 250)
            if (!applied) failures += "回读校验未通过（id 未变且指纹不一致）"
        }

        // ---------- 锁屏：单独写，失败不影响主屏结论 ----------
        var lockApplied = false
        if (applied) {
            val beforeLock = wallpaperId(wm, WallpaperManager.FLAG_LOCK)
            lockApplied = tryLock(wm, bitmap) || confirm(
                wm, beforeLock, sourceSig, waitRounds = 3, firstDelay = 150,
                which = WallpaperManager.FLAG_LOCK
            )
        }

        failures.forEach { Log.w(TAG, it) }

        // 动态壁纸在跑时，静态壁纸写得再成功也看不见——不能报"已换好"
        val visibleApplied = applied && live == null
        val message = buildMessage(visibleApplied, applied, lockApplied, live)
        val detail = buildDetail(context, target, beforeSystem, wm, live, applied, lockApplied, failures)
        Log.i(TAG, "applyWallpaper: wrote=$applied visible=$visibleApplied lock=$lockApplied live=$live")
        if (bitmap.isRecycled.not()) bitmap.recycle()
        return ApplyResult(visibleApplied, lockApplied && visibleApplied, live, message, detail)
    }

    /** 系统期望的壁纸尺寸（回退屏幕分辨率） */
    private fun desiredSize(context: Context, wm: WallpaperManager): Pair<Int, Int> {
        var w = try {
            wm.desiredMinimumWidth
        } catch (_: Throwable) {
            0
        }
        var h = try {
            wm.desiredMinimumHeight
        } catch (_: Throwable) {
            0
        }
        if (w <= 0 || h <= 0) {
            val dm = context.resources.displayMetrics
            w = dm.widthPixels
            h = dm.heightPixels
        }
        return w to h
    }

    /** 兼容通道：把图片交给系统/各 ROM 自己的壁纸界面去设置，兼容性最好 */
    fun compatIntent(context: Context, imageFile: File): Intent? {
        val uri = try {
            FileProvider.getUriForFile(context, authority(context), imageFile)
        } catch (t: Throwable) {
            Log.w(TAG, "FileProvider 不可用，回退系统选择器", t)
            return null
        }

        val base = Intent(Intent.ACTION_ATTACH_DATA).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            setDataAndType(uri, MIME)
            putExtra("mimeType", MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("wallpaper", uri)
        }
        val handlers = try {
            context.packageManager.queryIntentActivities(
                base, PackageManager.MATCH_DEFAULT_ONLY
            )
        } catch (t: Throwable) {
            emptyList()
        }
        if (handlers.isEmpty()) {
            Log.w(TAG, "没有应用能处理 ACTION_ATTACH_DATA(image/*)")
            return null
        }
        return Intent.createChooser(base, "设为壁纸").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** 最后兜底：打开系统壁纸设置界面（用户从相库/壁纸列表里自己选） */
    fun pickerIntent(): Intent =
        Intent(Intent.ACTION_SET_WALLPAPER).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    // ---------------- 内部实现 ----------------

    private const val MIME = "image/*"

    private fun authority(context: Context) = "${context.packageName}.fileprovider"

    /** 按系统期望的尺寸解码：既避免 4K 大图整块占内存，也避免写入后系统拉伸失真 */
    private fun decodeForWallpaper(file: File, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2
        }
        var bmp = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null

        // 明显大于目标尺寸时缩到"刚好铺满"，减少写入耗时和内存峰值
        if (bmp.width > targetW * 2 || bmp.height > targetH * 2) {
            val ratio = max(
                targetW.toFloat() / bmp.width,
                targetH.toFloat() / bmp.height
            )
            val outW = (bmp.width * ratio).toInt().coerceAtLeast(targetW)
            val outH = (bmp.height * ratio).toInt().coerceAtLeast(targetH)
            val scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true)
            if (scaled !== bmp) {
                bmp.recycle()
                bmp = scaled
            }
        }
        return bmp
    }

    @Suppress("DEPRECATION")
    private fun trySetBitmap(wm: WallpaperManager, bmp: Bitmap, which: Int): Boolean = try {
        val before = wallpaperId(wm, which)
        wm.setBitmap(bmp, null, true, which)
        confirm(wm, before, signature(bmp), waitRounds = 4, firstDelay = 120, which = which)
    } catch (t: Throwable) {
        Log.w(TAG, "setBitmap(which=$which) 失败：${t.javaClass.simpleName} ${t.message}")
        false
    }

    @Suppress("DEPRECATION")
    private fun tryLegacySetBitmap(wm: WallpaperManager, bmp: Bitmap): Boolean = try {
        val before = wallpaperId(wm, WallpaperManager.FLAG_SYSTEM)
        wm.setBitmap(bmp)
        confirm(wm, before, signature(bmp), waitRounds = 4, firstDelay = 120)
    } catch (t: Throwable) {
        Log.w(TAG, "legacy setBitmap 失败：${t.javaClass.simpleName} ${t.message}")
        false
    }

    private fun trySetStream(wm: WallpaperManager, file: File, which: Int): Boolean = try {
        val before = wallpaperId(wm, which and WallpaperManager.FLAG_SYSTEM)
        FileInputStream(file).use { input ->
            // setStream(InputStream, Rect visibleCropHint, boolean allowBackup, int which)
            wm.setStream(input, null, true, which)
        }
        // 流式写入拿不到原始 bitmap，这里只靠 id 变化判断
        confirmIdOnly(wm, before, waitRounds = 4, firstDelay = 120)
    } catch (t: Throwable) {
        Log.w(TAG, "setStream(which=$which) 失败：${t.javaClass.simpleName} ${t.message}")
        false
    }

    private fun tryLock(wm: WallpaperManager, bmp: Bitmap): Boolean = try {
        val before = wallpaperId(wm, WallpaperManager.FLAG_LOCK)
        wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_LOCK)
        confirm(wm, before, signature(bmp), waitRounds = 3, firstDelay = 150,
            which = WallpaperManager.FLAG_LOCK)
    } catch (t: Throwable) {
        Log.w(TAG, "锁屏设置失败（不影响主屏）：${t.javaClass.simpleName} ${t.message}")
        false
    }

    private fun wallpaperId(wm: WallpaperManager, which: Int): Int = try {
        wm.getWallpaperId(which)
    } catch (t: Throwable) {
        -1
    }

    /** 轮询等待：id 变了 或 回读的图与源图指纹接近，即认定生效 */
    private fun confirm(
        wm: WallpaperManager,
        beforeId: Int,
        sourceSig: GridSig,
        waitRounds: Int,
        firstDelay: Long,
        which: Int = WallpaperManager.FLAG_SYSTEM
    ): Boolean {
        var delay = firstDelay
        repeat(waitRounds) {
            if (idChanged(wm, beforeId, which)) return true
            SystemClockSleep(delay)
            delay = (delay + 150).coerceAtMost(500)
        }
        if (idChanged(wm, beforeId, which)) return true
        // id 没变时再看图上是不是我们那张（少数 ROM 的 id 恒为 -1 或从不变）
        return wallpaperLooksLike(wm, sourceSig, which)
    }

    private fun confirmIdOnly(
        wm: WallpaperManager,
        beforeId: Int,
        waitRounds: Int,
        firstDelay: Long
    ): Boolean {
        var delay = firstDelay
        repeat(waitRounds) {
            if (idChanged(wm, beforeId, WallpaperManager.FLAG_SYSTEM)) return true
            SystemClockSleep(delay)
            delay = (delay + 150).coerceAtMost(500)
        }
        return idChanged(wm, beforeId, WallpaperManager.FLAG_SYSTEM)
    }

    private fun idChanged(wm: WallpaperManager, beforeId: Int, which: Int): Boolean {
        val now = wallpaperId(wm, which)
        if (now < 0 && beforeId < 0) return false   // 系统一直不报 id，交给图像比对
        return now != beforeId
    }

    /** 回读系统壁纸，与源图 16×16 灰度指纹比对 */
    private fun wallpaperLooksLike(
        wm: WallpaperManager,
        sourceSig: GridSig,
        which: Int
    ): Boolean {
        return try {
            // WallpaperManager.getBitmap() 在新 SDK 已不可用，统一用 getDrawable(which) 取回
            val drawable = if (which == WallpaperManager.FLAG_LOCK) {
                wm.getDrawable(WallpaperManager.FLAG_LOCK)
            } else {
                wm.getDrawable(WallpaperManager.FLAG_SYSTEM)
            }
            val current = (drawable as? BitmapDrawable)?.bitmap ?: return false
            similar(sourceSig, signature(current))
        } catch (t: Throwable) {
            Log.w(TAG, "回读壁纸失败：${t.javaClass.simpleName}")
            false
        }
    }

    /** 当前桌面是否被动态壁纸接管（动态壁纸会盖住静态壁纸，是"设了却没变"的常见原因） */
    private fun liveWallpaperName(context: Context, wm: WallpaperManager): String? {
        return try {
            val info = wm.wallpaperInfo ?: return null
            val label = try {
                info.loadLabel(context.packageManager)?.toString()?.trim()
            } catch (t: Throwable) {
                null
            }
            val fallback = "${info.packageName}/${info.serviceName}"
            if (!label.isNullOrBlank()) label else fallback
        } catch (t: Throwable) {
            null
        }
    }

    private fun buildMessage(
        visibleApplied: Boolean,
        wrote: Boolean,
        lockApplied: Boolean,
        live: String?
    ): String {
        val sb = StringBuilder()
        when {
            visibleApplied && lockApplied -> sb.append("已设置为主屏与锁屏壁纸（已回读校验生效）")
            visibleApplied -> sb.append("主屏壁纸已更换（锁屏未单独生效）")
            wrote -> {
                sb.append("壁纸已写入系统，但当前桌面正在运行动态壁纸：")
                sb.append(live ?: "动态壁纸")
                sb.append("。动态壁纸会完全盖住静态壁纸，所以看起来像没换。")
            }
            else -> sb.append("系统没有真正应用这张壁纸")
        }
        if (!visibleApplied && live.isNullOrBlank() && !wrote) {
            sb.append("（多属于桌面/主题的壁纸管理策略拦截，用系统方式设置可以绕开）")
        }
        return sb.toString()
    }

    /** 诊断明细：机型、桌面、尺寸、动态壁纸、壁纸 id 前后、各路径成败 */
    private fun buildDetail(
        context: Context,
        target: Pair<Int, Int>,
        beforeSystemId: Int,
        wm: WallpaperManager,
        live: String?,
        wrote: Boolean,
        lockApplied: Boolean,
        failures: List<String>
    ): String {
        val sb = StringBuilder()
        sb.append("机型：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("系统：Android ").append(Build.VERSION.RELEASE)
        sb.append("（SDK ").append(Build.VERSION.SDK_INT).append("）\n")
        sb.append("桌面：").append(homePackage(context)).append('\n')
        sb.append("期望壁纸尺寸：").append(target.first).append('x').append(target.second).append('\n')
        sb.append("动态壁纸：").append(live ?: "无").append('\n')
        sb.append("壁纸 id(SYSTEM)：").append(beforeSystemId)
        sb.append(" → ").append(wallpaperId(wm, WallpaperManager.FLAG_SYSTEM)).append('\n')
        sb.append("壁纸 id(LOCK)：").append(wallpaperId(wm, WallpaperManager.FLAG_LOCK)).append('\n')
        sb.append("主屏写入：").append(if (wrote) "系统已接受" else "系统未接受").append('\n')
        sb.append("锁屏写入：").append(if (lockApplied) "已生效" else "未单独生效").append('\n')
        if (failures.isNotEmpty()) sb.append("路径明细：").append(failures.joinToString("；"))
        return sb.toString()
    }

    /** 当前默认桌面（HOME）包名 */
    private fun homePackage(context: Context): String {
        return try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val info = context.packageManager
                .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            info?.activityInfo?.packageName ?: "未知"
        } catch (t: Throwable) {
            "未知"
        }
    }

    // ---- 图像指纹（16×16 灰度，抗尺寸/裁剪差异） ----

    private class GridSig(val cells: IntArray)

    private fun signature(bmp: Bitmap): GridSig {
        val scaled = Bitmap.createScaledBitmap(bmp, SIG_SIZE, SIG_SIZE, true)
        val cells = IntArray(SIG_SIZE * SIG_SIZE)
        val row = IntArray(SIG_SIZE)
        for (y in 0 until SIG_SIZE) {
            scaled.getPixels(row, 0, SIG_SIZE, 0, y, SIG_SIZE, 1)
            for (x in 0 until SIG_SIZE) {
                val c = row[x]
                cells[y * SIG_SIZE + x] =
                    (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            }
        }
        if (scaled !== bmp) scaled.recycle()
        return GridSig(cells)
    }

    private fun similar(a: GridSig, b: GridSig): Boolean {
        if (a.cells.size != b.cells.size) return false
        var sum = 0
        for (i in a.cells.indices) sum += abs(a.cells[i] - b.cells[i])
        return sum / a.cells.size < SIMILAR_THRESHOLD
    }

    private const val SIG_SIZE = 16
    private const val SIMILAR_THRESHOLD = 12

    private fun SystemClockSleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
