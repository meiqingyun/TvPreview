package com.player.tv

import android.content.Context
import android.os.StatFs
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 远程目录自动同步管理器。
 *
 * 应用连接服务器成功后，后台把远程指定目录（默认 D:\梅砚兮英语舞蹈）增量同步到
 * 电视应用存储的 media/梅砚兮英语舞蹈 下，断网后可在离线页面直接浏览播放。
 *
 * 增量与删除策略：
 * 1. 本地已存在且大小一致的远程文件直接跳过；
 * 2. 本地文件被用户手动删除时，索引仍保留，下次同步检测到「本地不存在但远程未变化」则跳过，
 *    避免删除后又被自动下载回来；远程文件更新（大小/修改时间变化）时才重新下载；
 * 3. 同步索引持久化在 tvstore/sync/index.json。
 */
class SyncManager(
    private val context: Context,
    private val local: LocalServer,
    private val toast: (String) -> Unit
) {

    companion object {
        private const val TAG = "SyncManager"
        /** 远程同步目录配置键 */
        private const val KEY_SYNC_DIR = "sync_dir"
        /** 默认同步的 PC 目录 */
        private const val DEFAULT_SYNC_DIR = "D:\\梅砚兮英语舞蹈"
        /** 电视本地对应的子目录名 */
        private const val LOCAL_SUBDIR = "梅砚兮英语舞蹈"
        /** 同步时预留的存储空间，避免写满电视存储 */
        private const val RESERVE_BYTES = 300L * 1024 * 1024
        /** 单次同步最多处理文件数，防止异常目录导致失控 */
        private const val MAX_FILES = 3000
        /** 递归深度上限 */
        private const val MAX_DEPTH = 8
    }

    private val prefs = context.getSharedPreferences("media_tv_prefs", Context.MODE_PRIVATE)

    /** 电视本地保存同步文件的目录 */
    val syncDir: File = File(local.mediaDir, LOCAL_SUBDIR)

    /** 同步索引文件 */
    private val indexFile = File(local.rootDir, "sync/index.json")

    /** 是否正在同步，用于防止重复触发 */
    @Volatile
    private var running = false

    /** 远程文件描述 */
    private data class RemoteFile(
        val path: String,
        val name: String,
        val size: Long,
        val mtime: Long
    )

    /**
     * 连接服务器成功后调用，后台线程执行增量同步。
     * baseUrl 为服务器根地址，token 为登录令牌。
     */
    fun start(baseUrl: String, token: String) {
        if (running || baseUrl.isBlank() || token.isBlank()) return
        running = true
        Thread {
            try {
                doSync(baseUrl.trimEnd('/'), token)
            } catch (e: Exception) {
                Log.w(TAG, "sync failed: ${e.message}")
            } finally {
                running = false
            }
        }.start()
    }

    /**
     * 判断某个远程文件地址是否位于同步目录内。
     * 页面播放时用它跳过重复的自动缓存（同步已覆盖该文件）。
     */
    fun isSyncedPath(url: String): Boolean {
        return try {
            val decoded = java.net.URLDecoder.decode(url, "UTF-8")
            decoded.contains(LOCAL_SUBDIR)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 同步主流程：递归收集远程文件，逐个比对本地状态并增量下载。
     */
    private fun doSync(base: String, token: String) {
        val remoteRoot = prefs.getString(KEY_SYNC_DIR, DEFAULT_SYNC_DIR) ?: DEFAULT_SYNC_DIR
        val remoteFiles = ArrayList<RemoteFile>()
        try {
            collectRemote(base, remoteRoot, token, 0, remoteFiles)
        } catch (e: Exception) {
            Log.w(TAG, "collect remote failed: ${e.message}")
            return
        }
        if (remoteFiles.isEmpty()) return

        syncDir.mkdirs()
        val index = loadIndex()
        var added = 0
        var updated = 0
        var skipped = 0
        var failed = 0
        var noSpace = false

        for (rf in remoteFiles) {
            val rel = localRel(rf.path, remoteRoot)
            if (rel.isBlank()) continue
            val target = File(syncDir, rel)
            val rec = index.optJSONObject(rf.path)

            // 本地已存在且大小一致：无需下载，补记录索引
            if (target.exists() && target.length() == rf.size) {
                skipped++
                if (rec == null) {
                    index.put(rf.path, recordOf(rel, rf))
                    saveIndex(index)
                }
                continue
            }
            // 本地不存在但远程未变化：视为用户手动删除，跳过不再恢复
            if (!target.exists() && rec != null &&
                rec.optLong("size") == rf.size && rec.optLong("mtime") == rf.mtime
            ) {
                skipped++
                continue
            }
            // 空间不足则停止本轮同步，剩余文件下次继续
            if (freeBytes() < rf.size + RESERVE_BYTES) {
                noSpace = true
                break
            }
            try {
                target.parentFile?.mkdirs()
                if (download(base, rf, target, token)) {
                    index.put(rf.path, recordOf(rel, rf))
                    saveIndex(index)
                    if (rec == null) added++ else updated++
                } else {
                    failed++
                }
            } catch (e: Exception) {
                failed++
                Log.w(TAG, "download failed ${rf.name}: ${e.message}")
            }
        }

        if (added > 0 || updated > 0 || failed > 0 || noSpace) {
            val sb = StringBuilder("自动同步完成：新增 $added，更新 $updated")
            if (skipped > 0) sb.append("，跳过 $skipped")
            if (failed > 0) sb.append("，失败 $failed")
            if (noSpace) sb.append("（存储不足，已暂停）")
            toast(sb.toString())
        }
    }

    /**
     * 递归收集远程目录下的所有文件（深度与数量有限制）。
     */
    private fun collectRemote(
        base: String,
        dir: String,
        token: String,
        depth: Int,
        out: MutableList<RemoteFile>
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_FILES) return
        val json = remoteList(base, dir, token) ?: return
        json.optJSONArray("files")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_FILES) break
                val o = arr.optJSONObject(i) ?: continue
                val path = o.optString("path")
                if (path.isBlank()) continue
                out.add(
                    RemoteFile(
                        path = path,
                        name = o.optString("name"),
                        size = o.optLong("size"),
                        mtime = o.optLong("mtime")
                    )
                )
            }
        }
        json.optJSONArray("dirs")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_FILES) break
                val d = arr.optJSONObject(i)?.optString("path") ?: continue
                if (d.isNotBlank()) collectRemote(base, d, token, depth + 1, out)
            }
        }
    }

    /** 请求服务端目录列表，失败返回 null（不中断整轮同步） */
    private fun remoteList(base: String, dir: String, token: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            val url = "$base/api/list?path=${encode(dir)}&token=${encode(token)}&_t=${System.currentTimeMillis()}"
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 20000
            val code = conn.responseCode
            if (code != 200) {
                Log.w(TAG, "list $dir -> code=$code")
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "list $dir failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 下载单个远程文件到目标路径，先写 .part 再重命名，避免中断留下损坏文件。
     */
    private fun download(base: String, rf: RemoteFile, target: File, token: String): Boolean {
        val tmp = File(target.parentFile, target.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            val url = "$base/api/file?path=${encode(rf.path)}&token=${encode(token)}"
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 30000
            if (conn.responseCode != 200) return false
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) { }
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** URL 编码，处理中文路径与空格 */
    private fun encode(s: String): String {
        return try {
            URLEncoder.encode(s, "UTF-8")
        } catch (e: Exception) {
            s
        }
    }

    /** 把远程绝对路径转换为相对同步根的子路径（统一 / 分隔） */
    private fun localRel(remotePath: String, remoteRoot: String): String {
        var rel = remotePath
        if (rel.startsWith(remoteRoot, ignoreCase = true)) {
            rel = rel.substring(remoteRoot.length)
        }
        return rel.replace('\\', '/').trimStart('/')
    }

    /** 构造索引记录 */
    private fun recordOf(rel: String, rf: RemoteFile): JSONObject {
        return JSONObject()
            .put("local", rel)
            .put("size", rf.size)
            .put("mtime", rf.mtime)
    }

    /** 读取索引（首次返回空对象） */
    private fun loadIndex(): JSONObject {
        return try {
            if (indexFile.exists()) JSONObject(indexFile.readText()) else JSONObject()
        } catch (e: Exception) {
            JSONObject()
        }
    }

    /** 保存索引 */
    private fun saveIndex(index: JSONObject) {
        try {
            indexFile.parentFile?.mkdirs()
            indexFile.writeText(index.toString())
        } catch (e: Exception) {
            Log.w(TAG, "save index failed: ${e.message}")
        }
    }

    /** 电视存储剩余可用字节数 */
    private fun freeBytes(): Long {
        return try {
            StatFs(local.rootDir.absolutePath).availableBytes
        } catch (e: Exception) {
            0L
        }
    }
}
