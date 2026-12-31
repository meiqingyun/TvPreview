package com.player.tv

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * TV 端本地 HTTP 服务（纯 JDK 实现，无第三方依赖）。
 *
 * 解决的场景：
 * 1. 服务器连不上时，WebView 仍有页面可加载（assets 内置离线页面），可浏览/播放本地文件；
 * 2. 手机或电脑浏览器连到电视同一网络后，通过网页把文件上传到电视应用存储；
 * 3. 在线播放远程文件时后台下载并缓存到本地，断网后从缓存离线播放。
 *
 * 接口设计尽量与 PC 端服务保持一致（/api/list、/api/file、/api/text 等），
 * 便于离线页面复用同一套前端逻辑。
 */
class LocalServer(private val context: Context) {

    companion object {
        private const val TAG = "LocalServer"
        /** 文本预览单页行数，与 PC 端保持一致 */
        private const val TEXT_PAGE_LINES = 200
        /** 单次缓存下载的保留空间（字节），避免把电视存储写满 */
        private const val RESERVE_BYTES = 256L * 1024 * 1024
        /** 本地服务端口尝试范围起点 */
        private const val PORT_START = 18080
        private const val PORT_END = 18099

        private val VIDEO_EXT = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "ts",
            "m2ts", "m4v", "mpg", "mpeg", "rmvb", "3gp"
        )
        private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic")
        private val AUDIO_EXT = setOf("mp3", "flac", "wav", "aac", "m4a", "ogg", "wma", "ape")
        private val DOC_EXT = setOf(
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "pdf", "epub",
            "rtf", "odt", "ods", "odp"
        )
        private val TEXT_EXT = setOf(
            "txt", "md", "json", "xml", "log", "csv", "yml", "yaml", "ini",
            "conf", "js", "ts", "css", "html", "htm", "py", "java", "kt",
            "c", "cpp", "h", "sh", "bat", "srt", "ass", "vtt"
        )
    }

    /** 应用存储根目录：优先外部私有目录（空间大），无外部存储时退回内部目录 */
    val rootDir: File = File(
        context.getExternalFilesDir(null) ?: context.filesDir,
        "tvstore"
    ).apply { mkdirs() }

    /** 用户上传/导入的文件目录 */
    val mediaDir: File = File(rootDir, "media").apply { mkdirs() }

    /** 远程文件缓存目录 */
    private val cacheDir: File = File(rootDir, "cache/remote").apply { mkdirs() }

    /** 视频缩略图缓存目录 */
    private val thumbDir: File = File(rootDir, "cache/thumbs").apply { mkdirs() }

    /** URL 到缓存文件名的索引（持久化，避免重复下载同一文件） */
    private val urlIndex = ConcurrentHashMap<String, String>()
    private val indexFile = File(rootDir, "cache/index.json")

    /** 后台缓存任务 */
    private val tasks = ConcurrentHashMap<String, CacheTask>()
    private val taskSeq = AtomicLong(0)

    private val pool = Executors.newFixedThreadPool(12)
    /** 缓存下载使用单线程队列：同一时间只下载一个文件，避免抢占播放带宽 */
    private val downloadPool = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private var serverSocket: ServerSocket? = null

    /** 实际监听端口，0 表示启动失败 */
    @Volatile
    var port: Int = 0
        private set

    /** 缓存任务状态 */
    data class CacheTask(
        val id: String,
        val url: String,
        val fileName: String,
        @Volatile var state: String = "running",
        @Volatile var downloaded: Long = 0,
        @Volatile var total: Long = -1
    )

    /** 内部用的 HTTP 错误，由 route 统一转换为响应状态码 */
    private class HttpError(val code: Int, override val message: String) : Exception(message)

    /**
     * 启动本地服务，返回监听端口（0 表示失败）。
     * 依次尝试 PORT_START..PORT_END，绑定 0.0.0.0 便于手机同网段访问。
     */
    fun start(): Int {
        loadIndex()
        for (p in PORT_START..PORT_END) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", p), 50)
                serverSocket = ss
                port = p
                Thread({ acceptLoop() }, "local-http").start()
                Log.i(TAG, "local server started: $p, root=${rootDir.absolutePath}")
                break
            } catch (e: Exception) {
                // 端口被占用，继续尝试下一个
            }
        }
        return port
    }

    /** 停止本地服务与后台线程池 */
    fun stop() {
        try { serverSocket?.close() } catch (e: Exception) { }
        try { pool.shutdownNow() } catch (e: Exception) { }
        try { downloadPool.shutdownNow() } catch (e: Exception) { }
    }

    /** 接收连接的主循环，每个连接交给线程池处理 */
    private fun acceptLoop() {
        val ss = serverSocket ?: return
        while (true) {
            try {
                val socket = ss.accept()
                pool.execute { handle(socket) }
            } catch (e: Exception) {
                break
            }
        }
    }

    /**
     * 处理单个 HTTP 连接：解析请求行/请求头后分发路由。
     * 每次请求使用 Connection: close，逻辑简单且电视端访问量很小。
     */
    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 20000
            val input = BufferedInputStream(socket.getInputStream())
            val out = BufferedOutputStream(socket.getOutputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            if (lines.isEmpty()) return
            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val target = reqParts[1]

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            val qIdx = target.indexOf('?')
            val rawPath = if (qIdx >= 0) target.substring(0, qIdx) else target
            val query = if (qIdx >= 0) parseQuery(target.substring(qIdx + 1)) else emptyMap()
            val path = try { URLDecoder.decode(rawPath, "UTF-8") } catch (e: Exception) { rawPath }

            try {
                route(method, path, query, headers, input, out)
            } catch (e: HttpError) {
                errorResponse(out, e.code, e.message)
            } catch (e: Exception) {
                Log.w(TAG, "route error: ${e.message}")
                errorResponse(out, 500, "内部错误")
            }
            out.flush()
        } catch (e: Exception) {
            Log.w(TAG, "handle error: ${e.message}")
        } finally {
            try { socket.close() } catch (e: Exception) { }
        }
    }

    /**
     * 路由分发：静态页面、本地文件、上传、缓存等。
     */
    private fun route(
        method: String,
        path: String,
        q: Map<String, String>,
        headers: Map<String, String>,
        input: InputStream,
        out: OutputStream
    ) {
        val headOnly = method == "HEAD"
        when {
            path == "/" || path == "/home" || path == "/index.html" -> serveAsset("www/home.html", out)
            path == "/files" -> serveAsset("www/index.html", out)
            path == "/game" -> serveAsset("www/game.html", out)
            path == "/snake" -> serveAsset("www/snake.html", out)
            path.startsWith("/tts/") -> serveAsset("www/tts/" + path.removePrefix("/tts/"), out)
            path == "/upload" || path == "/upload.html" -> serveAsset("www/upload.html", out)
            path == "/api/ping" -> jsonResponse(out, JSONObject().put("ok", true).put("app", "tv-local"))
            path == "/api/info" -> jsonResponse(out, infoJson())
            path == "/api/list" -> jsonResponse(out, listJson(q["path"] ?: ""))
            path == "/api/file" -> serveLocalFile(out, q["path"] ?: "", headers, headOnly)
            path == "/api/thumb" -> serveThumb(out, q["path"] ?: "")
            path == "/api/text" -> jsonResponse(out, textJson(q["path"] ?: "", q["page"]?.toIntOrNull() ?: 0))
            path == "/api/upload" && (method == "PUT" || method == "POST") ->
                handleUpload(input, out, q, headers)
            path == "/api/delete" -> jsonResponse(out, deleteJson(q["path"] ?: ""))
            path == "/api/cache" -> jsonResponse(
                out,
                enqueueCache(q["url"] ?: "", q["name"] ?: "remote", q["size"]?.toLongOrNull() ?: -1L)
            )
            path == "/api/cache/status" -> jsonResponse(out, taskJson(q["task"] ?: ""))
            path == "/api/cache/tasks" -> jsonResponse(out, allTasksJson())
            else -> throw HttpError(404, "接口不存在")
        }
    }

    // ==================== 文件浏览 ====================

    /**
     * 目录列表。path 为空时返回两个虚拟根目录（我的文件 / 远程缓存）。
     * 返回结构与 PC 端 /api/list 保持一致，前端可复用同一套渲染逻辑。
     */
    private fun listJson(path: String): JSONObject {
        val result = JSONObject()
            .put("path", path)
            .put("mode", "local")
        val dirs = ArrayList<JSONObject>()
        val files = ArrayList<JSONObject>()

        if (path.isBlank()) {
            dirs.add(JSONObject().put("name", "我的文件").put("path", "media").put("is_dir", true))
            dirs.add(JSONObject().put("name", "远程缓存").put("path", "cache/remote").put("is_dir", true))
            val arr = JSONArray()
            dirs.forEach { arr.put(it) }
            return result.put("dirs", arr).put("files", JSONArray()).put("parent", JSONObject.NULL)
        }

        val dir = resolveFile(path) ?: throw HttpError(400, "路径无效")
        if (!dir.exists()) throw HttpError(404, "目录不存在")
        if (!dir.isDirectory) throw HttpError(400, "不是目录")

        val entries = dir.listFiles() ?: emptyArray()
        for (f in entries) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                dirs.add(JSONObject().put("name", f.name).put("path", relOf(f)).put("is_dir", true))
            } else {
                val ext = f.name.substringAfterLast('.', "").lowercase()
                files.add(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", relOf(f))
                        .put("is_dir", false)
                        .put("type", detectType(ext))
                        .put("ext", ext)
                        .put("size", f.length())
                        .put("size_text", humanSize(f.length()))
                        .put("mtime", f.lastModified() / 1000)
                )
            }
        }
        dirs.sortBy { it.optString("name").lowercase() }
        files.sortBy { it.optString("name").lowercase() }

        val dirArr = JSONArray()
        dirs.forEach { dirArr.put(it) }
        val fileArr = JSONArray()
        files.forEach { fileArr.put(it) }

        val parent = if (path.contains("/")) path.substringBeforeLast("/") else ""
        return result.put("dirs", dirArr).put("files", fileArr).put("parent", parent)
    }

    /**
     * 文本分页：按行切页，单页 TEXT_PAGE_LINES 行，与 PC 端分页规则一致。
     */
    private fun textJson(path: String, page: Int): JSONObject {
        val f = resolveFile(path) ?: throw HttpError(400, "路径无效")
        if (!f.exists() || !f.isFile) throw HttpError(404, "文件不存在")
        if (f.length() > 20L * 1024 * 1024) throw HttpError(400, "文件过大，无法预览")

        val safePage = maxOf(0, page)
        val lines = ArrayList<String>()
        var total = 0
        BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
            var line = br.readLine()
            while (line != null) {
                if (total >= safePage * TEXT_PAGE_LINES && lines.size < TEXT_PAGE_LINES) lines.add(line)
                total++
                line = br.readLine()
            }
        }
        val pages = maxOf(1, (total + TEXT_PAGE_LINES - 1) / TEXT_PAGE_LINES)
        val arr = JSONArray()
        lines.forEach { arr.put(it) }
        return JSONObject()
            .put("path", path)
            .put("page", safePage)
            .put("total", pages)
            .put("lines", arr)
    }

    // ==================== 文件流（支持 Range） ====================

    /**
     * 输出本地文件内容。视频拖动进度依赖 Range 请求，必须返回 206 与 Content-Range。
     */
    private fun serveLocalFile(
        out: OutputStream,
        path: String,
        headers: Map<String, String>,
        headOnly: Boolean
    ) {
        val f = resolveFile(path) ?: throw HttpError(400, "路径无效")
        if (!f.exists() || !f.isFile) throw HttpError(404, "文件不存在")
        val total = f.length()
        val mime = mimeOf(f.name)
        val range = headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=")
            val dash = spec.indexOf('-')
            var start = 0L
            var end = total - 1
            if (dash >= 0) {
                val a = spec.substring(0, dash).trim()
                val b = spec.substring(dash + 1).trim()
                if (a.isNotEmpty()) {
                    start = a.toLongOrNull() ?: 0L
                    if (b.isNotEmpty()) end = b.toLongOrNull() ?: (total - 1)
                } else if (b.isNotEmpty()) {
                    val suffix = b.toLongOrNull() ?: 0L
                    start = maxOf(0L, total - suffix)
                    end = total - 1
                }
            }
            if (start >= total || total <= 0) {
                val msg = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(msg.toByteArray(Charsets.US_ASCII))
                return
            }
            end = minOf(end, total - 1)
            val len = end - start + 1
            val head = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: $mime\r\nContent-Length: $len\r\n" +
                "Content-Range: bytes $start-$end/$total\r\n" +
                "Accept-Ranges: bytes\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (headOnly) return
            FileInputStream(f).use { fis ->
                skipFully(fis, start)
                copyLimited(fis, out, len)
            }
        } else {
            val head = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: $total\r\n" +
                "Accept-Ranges: bytes\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (headOnly) return
            FileInputStream(f).use { copyLimited(it, out, total) }
        }
    }

    /**
     * 缩略图：图片直接返回原图；视频用 MediaMetadataRetriever 抽第一帧并缓存为 jpg。
     */
    private fun serveThumb(out: OutputStream, path: String) {
        val f = resolveFile(path) ?: throw HttpError(400, "路径无效")
        if (!f.exists() || !f.isFile) throw HttpError(404, "文件不存在")
        val ext = f.name.substringAfterLast('.', "").lowercase()
        if (ext in IMAGE_EXT) {
            serveRawFile(out, f, mimeOf(f.name))
            return
        }
        if (ext !in VIDEO_EXT) throw HttpError(404, "无缩略图")
        val key = (f.absolutePath + "_" + f.length() + "_" + f.lastModified()).hashCode().toString()
        val jpg = File(thumbDir, "$key.jpg")
        if (!jpg.exists() || jpg.length() == 0L) generateThumb(f, jpg)
        if (!jpg.exists() || jpg.length() == 0L) throw HttpError(404, "无缩略图")
        serveRawFile(out, jpg, "image/jpeg")
    }

    /** 从视频中抽取一帧生成缩略图（失败静默，前端显示图标占位） */
    private fun generateThumb(video: File, target: File) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(video.absolutePath)
            val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return
            val maxW = 640
            val bmp = if (frame.width > maxW) {
                val h = (frame.height * (maxW.toFloat() / frame.width)).toInt()
                Bitmap.createScaledBitmap(frame, maxW, maxOf(1, h), true)
            } else frame
            FileOutputStream(target).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        } catch (e: Exception) {
            Log.w(TAG, "thumb failed: ${e.message}")
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    }

    /** 输出完整文件（用于缩略图等小文件） */
    private fun serveRawFile(out: OutputStream, f: File, mime: String) {
        val len = f.length()
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: $len\r\n" +
            "Cache-Control: max-age=86400\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        FileInputStream(f).use { copyLimited(it, out, len) }
    }

    // ==================== 上传 / 删除 ====================

    /**
     * 接收原始文件流上传（PUT body 即文件内容），保存到「我的文件」目录。
     * 同名文件自动追加序号，不覆盖已有文件。
     */
    private fun handleUpload(
        input: InputStream,
        out: OutputStream,
        q: Map<String, String>,
        headers: Map<String, String>
    ) {
        val relDir = q["path"]?.takeIf { it.isNotBlank() } ?: "media"
        val dir = resolveFile(relDir) ?: throw HttpError(400, "路径无效")
        if (!dir.absolutePath.startsWith(mediaDir.absolutePath)) {
            throw HttpError(403, "只能上传到「我的文件」目录")
        }
        if (!dir.exists()) dir.mkdirs()
        if (!dir.isDirectory) throw HttpError(400, "目标不是目录")

        val rawName = q["name"] ?: "upload.bin"
        val target = uniqueFile(dir, sanitizeName(rawName))
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L

        var written = 0L
        FileOutputStream(target).use { fos ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val max = if (contentLength > 0) {
                    minOf(buf.size.toLong(), contentLength - written).toInt()
                } else {
                    buf.size
                }
                if (contentLength > 0 && max <= 0) break
                val n = input.read(buf, 0, max)
                if (n <= 0) break
                fos.write(buf, 0, n)
                written += n
                if (contentLength > 0 && written >= contentLength) break
            }
        }
        if (written <= 0) {
            target.delete()
            throw HttpError(400, "上传内容为空")
        }
        jsonResponse(
            out,
            JSONObject()
                .put("ok", true)
                .put("path", relOf(target))
                .put("name", target.name)
                .put("size", written)
                .put("size_text", humanSize(written))
        )
    }

    /** 删除本地文件（仅允许删除存储目录内的文件，防止越权） */
    private fun deleteJson(path: String): JSONObject {
        val f = resolveFile(path) ?: throw HttpError(400, "路径无效")
        if (!f.exists()) throw HttpError(404, "文件不存在")
        if (!f.isFile) throw HttpError(400, "只能删除文件")
        val ok = f.delete()
        if (!ok) throw HttpError(500, "删除失败")
        // 缓存文件被删除时同步清理 URL 索引
        val it = urlIndex.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value == f.name) {
                it.remove()
            }
        }
        saveIndex()
        return JSONObject().put("ok", true)
    }

    // ==================== 远程文件缓存 ====================

    /**
     * 加入缓存队列。同一 URL 已缓存或正在下载时直接返回状态，避免重复占带宽。
     * 返回 {"state": started|running|exists|no_space, "task": id, "name": 文件名}
     */
    fun enqueueCache(url: String, name: String, expectedSize: Long = -1L): JSONObject {
        if (url.isBlank()) throw HttpError(400, "缺少文件地址")
        urlIndex[url]?.let { existing ->
            val f = File(cacheDir, existing)
            if (f.exists() && f.length() > 0) {
                return JSONObject().put("state", "exists").put("name", existing).put("url", url)
            }
        }
        tasks.values.firstOrNull { it.url == url && it.state == "running" }?.let {
            return JSONObject().put("state", "running").put("task", it.id).put("name", it.fileName)
        }
        // 预期大小已知时先检查剩余空间，避免下载一半失败
        if (expectedSize > 0) {
            val free = StatFs(rootDir.absolutePath).availableBytes
            if (free < expectedSize + RESERVE_BYTES) {
                return JSONObject().put("state", "no_space").put("name", name)
            }
        }
        val fileName = uniqueFile(cacheDir, sanitizeName(name)).name
        val id = "t" + taskSeq.incrementAndGet()
        val task = CacheTask(id, url, fileName)
        tasks[id] = task
        downloadPool.execute { download(task) }
        return JSONObject().put("state", "started").put("task", id).put("name", fileName)
    }

    /** 后台下载远程文件到缓存目录，完成后写入 URL 索引并提示用户 */
    private fun download(task: CacheTask) {
        val tmp = File(cacheDir, task.fileName + ".part")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(task.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code !in 200..299) {
                task.state = "error"
                toast("缓存失败：${task.fileName}（HTTP $code）")
                return
            }
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            task.total = total
            if (total > 0) {
                val free = StatFs(rootDir.absolutePath).availableBytes
                if (free < total + RESERVE_BYTES) {
                    task.state = "error"
                    toast("存储空间不足，跳过缓存：${task.fileName}")
                    return
                }
            }
            BufferedInputStream(conn.inputStream).use { bis ->
                FileOutputStream(tmp).use { fos ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = bis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        task.downloaded += n
                    }
                }
            }
            val target = File(cacheDir, task.fileName)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, true)
                tmp.delete()
            }
            urlIndex[task.url] = task.fileName
            saveIndex()
            task.state = "done"
            toast("已缓存：${task.fileName}")
        } catch (e: Exception) {
            task.state = "error"
            try { tmp.delete() } catch (e2: Exception) { }
            Log.w(TAG, "cache failed: ${e.message}")
            toast("缓存失败：${task.fileName}")
        } finally {
            conn?.disconnect()
        }
    }

    /** 查询单个缓存任务进度 */
    private fun taskJson(id: String): JSONObject {
        val t = tasks[id] ?: throw HttpError(404, "任务不存在")
        return JSONObject()
            .put("task", t.id)
            .put("state", t.state)
            .put("name", t.fileName)
            .put("downloaded", t.downloaded)
            .put("total", t.total)
    }

    /** 查询全部缓存任务（供页面展示下载进度） */
    private fun allTasksJson(): JSONObject {
        val arr = JSONArray()
        tasks.values.toList().takeLast(20).forEach { t ->
            arr.put(
                JSONObject()
                    .put("task", t.id)
                    .put("state", t.state)
                    .put("name", t.fileName)
                    .put("downloaded", t.downloaded)
                    .put("total", t.total)
            )
        }
        return JSONObject().put("tasks", arr)
    }

    // ==================== 设备信息 ====================

    /**
     * 本地服务信息：局域网地址（供手机访问上传页）、存储空间、文件数量。
     */
    fun infoJson(): JSONObject {
        val stat = StatFs(rootDir.absolutePath)
        val free = stat.availableBytes
        val total = stat.totalBytes
        val ip = localIp()
        return JSONObject()
            .put("mode", "local")
            .put("localIp", ip)
            .put("port", port)
            .put("uploadUrl", "http://$ip:$port/upload")
            .put("free", free)
            .put("freeText", humanSize(free))
            .put("total", total)
            .put("totalText", humanSize(total))
            .put("mediaCount", mediaDir.listFiles()?.count { it.isFile } ?: 0)
            .put("cacheCount", cacheDir.listFiles()?.count { it.isFile } ?: 0)
            .put("root", rootDir.absolutePath)
    }

    /** 获取本机局域网 IPv4（优先 192.168/10/172 网段，其次任意非回环地址） */
    private fun localIp(): String {
        var fallback = ""
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                    if (fallback.isBlank()) fallback = ip
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ip detect failed: ${e.message}")
        }
        return if (fallback.isNotBlank()) fallback else "127.0.0.1"
    }

    // ==================== 工具方法 ====================

    /** 读取 HTTP 请求头（读到空行为止），逐字节读取避免吞掉后续二进制 body */
    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        var p3 = -1
        var p2 = -1
        var p1 = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            if (sb.length > 65536) return null
            if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
            p3 = p2
            p2 = p1
            p1 = b
        }
        return sb.toString()
    }

    /** 解析 URL 查询串为 Map（值做 URL 解码） */
    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (q.isBlank()) return map
        for (pair in q.split("&")) {
            if (pair.isBlank()) continue
            val i = pair.indexOf('=')
            val k = if (i >= 0) pair.substring(0, i) else pair
            val v = if (i >= 0) pair.substring(i + 1) else ""
            try {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (e: Exception) {
                map[k] = v
            }
        }
        return map
    }

    /** 把相对路径解析为存储目录内的 File，路径穿越直接拒绝 */
    private fun resolveFile(rel: String): File? {
        val clean = rel.replace("\\", "/").trim().trimStart('/')
        if (clean.contains("..")) return null
        val root = rootDir.canonicalFile
        val f = File(rootDir, clean).canonicalFile
        return if (f.path == root.path || f.path.startsWith(root.path + File.separator)) f else null
    }

    /** 绝对文件路径转换为相对存储根的路径（统一用 / 分隔） */
    private fun relOf(f: File): String {
        return f.absolutePath.removePrefix(rootDir.absolutePath)
            .trimStart(File.separatorChar)
            .replace('\\', '/')
    }

    /** 生成不冲突的文件名：同名时追加 (1)、(2)… */
    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (true) {
            candidate = File(dir, "$base($i)$ext")
            if (!candidate.exists()) return candidate
            i++
        }
    }

    /** 供 Activity 导入文件时使用的唯一目标文件 */
    fun uniqueMediaFile(name: String): File = uniqueFile(mediaDir, sanitizeName(name))

    /** 清理文件名中的非法字符 */
    private fun sanitizeName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim()
        return if (cleaned.isBlank()) "file" else cleaned.take(180)
    }

    /** 按扩展名判断文件类型，与 PC 端 detect_type 保持一致 */
    private fun detectType(ext: String): String {
        return when {
            ext in VIDEO_EXT -> "video"
            ext in IMAGE_EXT -> "image"
            ext in AUDIO_EXT -> "audio"
            ext in DOC_EXT -> "doc"
            ext in TEXT_EXT -> "text"
            else -> "other"
        }
    }

    /** 扩展名到 Content-Type 映射 */
    private fun mimeOf(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "ts", "m2ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            "html", "htm" -> "text/html; charset=utf-8"
            "txt", "md", "json", "xml", "log", "csv", "yml", "yaml", "ini",
            "conf", "js", "ts", "css", "py", "java", "kt", "c", "cpp", "h",
            "sh", "bat", "srt", "ass", "vtt" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }

    /** 字节数转可读大小 */
    private fun humanSize(n: Long): String {
        if (n <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = n.toDouble()
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return if (i == 0) "${v.toInt()} ${units[i]}" else String.format("%.1f %s", v, units[i])
    }

    /** 跳过指定字节数（FileInputStream.skip 可能一次跳不完） */
    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) {
                if (input.read() < 0) return
                left--
            } else {
                left -= s
            }
        }
    }

    /** 复制最多 limit 字节 */
    private fun copyLimited(input: InputStream, out: OutputStream, limit: Long): Long {
        var left = limit
        val buf = ByteArray(256 * 1024)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
        return limit - left
    }

    /** 输出 JSON 响应 */
    private fun jsonResponse(out: OutputStream, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
    }

    /** 输出错误响应（JSON 格式，字段与 PC 端 detail 对齐） */
    private fun errorResponse(out: OutputStream, code: Int, msg: String) {
        val body = JSONObject().put("detail", msg).toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            else -> "Internal Server Error"
        }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
    }

    /** 从 assets 读取内置页面并输出 */
    private fun serveAsset(assetPath: String, out: OutputStream) {
        val bytes = try {
            context.assets.open(assetPath).use { it.readBytes() }
        } catch (e: Exception) {
            throw HttpError(404, "页面不存在")
        }
        val mime = when {
            assetPath.endsWith(".html") -> "text/html; charset=utf-8"
            assetPath.endsWith(".css") -> "text/css; charset=utf-8"
            assetPath.endsWith(".js") -> "application/javascript; charset=utf-8"
            assetPath.endsWith(".wav") -> "audio/wav"
            assetPath.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
    }

    /** 加载缓存 URL 索引（应用重启后仍能识别已缓存文件） */
    private fun loadIndex() {
        try {
            if (!indexFile.exists()) return
            val o = JSONObject(indexFile.readText())
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optString(k, "")
                if (k.isNotBlank() && v.isNotBlank() && File(cacheDir, v).exists()) {
                    urlIndex[k] = v
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "load index failed: ${e.message}")
        }
    }

    /** 持久化缓存 URL 索引 */
    private fun saveIndex() {
        try {
            val o = JSONObject()
            urlIndex.forEach { (k, v) -> o.put(k, v) }
            indexFile.writeText(o.toString())
        } catch (e: Exception) {
            Log.w(TAG, "save index failed: ${e.message}")
        }
    }

    /** 主线程弹出提示 */
    private fun toast(msg: String) {
        handler.post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
    }
}
