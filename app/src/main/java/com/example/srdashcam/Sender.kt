package com.example.srdashcam

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 车机发送模式（2.3 新增）：手机算感知，帧推送到可配置服务器，车机网页显示。
 *
 * 协议（与 artifact feng-wei-srche-ji-ban 的 pushframe schema 对齐）：
 *  - POST {base}/startsession  无参（发空 JSON {}）→ 返回 {code, token}
 *  - POST {base}/pushframe     {code, token, frame:{ts, speedKmh, model, inferMs,
 *                                objects:[{cls,score,lat,fwd,dist}],
 *                                lane:{left:{m,b,conf}|null, right:{...}|null}|null}}
 *  - POST {base}/stopsession   {code, token}
 *
 * base 由用户在设置里填（SharedPreferences 存，见 MainActivity），默认空 = 未配置，
 * 不内置任何公开地址。HttpURLConnection 后台单线程，推送节流约 400ms，
 * 上一帧未发完时新帧直接丢弃（只保最新，不排队积压）。状态/失败如实回调界面。
 *
 * lane 的 m/b：网页端拟合坐标系未公开验证，此处按「x_px = m*y_px + b、
 * 参考帧 720x720」换算（nearX/farX 归一化 → 像素后两点求 m/b），并钳制到
 * schema 范围 m∈[-3,3]、b∈[-400,720]。若网页端坐标系不同，车道线在车机端
 * 位置会偏，需按网页端实际定义修正 REF_W/REF_H——此换算未验证。
 */
class Sender(
    /** 状态回调（已切回主线程）：status 文案，code 配对码（无则 null）。 */
    private val onStatus: (status: String, code: String?) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var isActive: Boolean = false
        private set
    @Volatile private var baseUrl: String = ""
    @Volatile private var code: String? = null
    @Volatile private var token: String? = null
    @Volatile private var pushInFlight = false
    @Volatile private var lastPushAtMs = 0L
    @Volatile private var failCount = 0

    /** 开始发送：base 为空直接报未配置，不发任何请求。 */
    fun start(base: String) {
        val normalized = normalizeBase(base)
        if (normalized.isEmpty()) {
            report("未配置服务器地址：点「服务器」填写后再开", null)
            return
        }
        baseUrl = normalized
        isActive = true
        failCount = 0
        report("正在连接服务器…", null)
        executor.execute {
            try {
                val resp = postJson("$baseUrl/startsession", JSONObject())
                val c = resp?.opt("code")?.toString()?.takeIf { it.isNotBlank() }
                val t = resp?.opt("token")?.toString()?.takeIf { it.isNotBlank() }
                if (c == null || t == null) {
                    isActive = false
                    report("开会话失败：服务器未返回 code/token", null)
                    return@execute
                }
                code = c
                token = t
                report("发送中 · 车机输入配对码查看", c)
            } catch (e: Exception) {
                isActive = false
                report("连接失败：${e.message ?: e.javaClass.simpleName}", null)
            }
        }
    }

    /** 停止发送并通知服务器结束会话（失败也本地停，不阻塞界面）。 */
    fun stop() {
        val wasActive = isActive
        isActive = false
        val c = code; val t = token; val base = baseUrl
        code = null; token = null
        if (wasActive && c != null && t != null && base.isNotEmpty()) {
            executor.execute {
                try {
                    postJson(
                        "$base/stopsession",
                        JSONObject().put("code", c).put("token", t)
                    )
                } catch (_: Exception) {
                    // 服务器不可达时本地已停，不再报错打扰
                }
            }
        }
        report("车机发送已关", null)
    }

    /**
     * 推送一帧（约 400ms 节流；会话未建立/上一帧未发完则丢弃本帧）。
     * frame 由 [buildFrame] 按 schema 构造。
     */
    fun pushFrame(frame: JSONObject) {
        if (!isActive) return
        val c = code ?: return
        val t = token ?: return
        val now = System.currentTimeMillis()
        if (now - lastPushAtMs < PUSH_INTERVAL_MS || pushInFlight) return
        lastPushAtMs = now
        pushInFlight = true
        val base = baseUrl
        executor.execute {
            try {
                val body = JSONObject().put("code", c).put("token", t).put("frame", frame)
                postJson("$base/pushframe", body)
                if (failCount > 0) {
                    failCount = 0
                    report("发送中 · 车机输入配对码查看", c)
                }
            } catch (e: Exception) {
                failCount++
                report(
                    "推送失败（连续${failCount}次）：${e.message ?: e.javaClass.simpleName}",
                    c
                )
            } finally {
                pushInFlight = false
            }
        }
    }

    fun shutdown() {
        stop()
        executor.shutdown()
    }

    private fun report(status: String, codeValue: String?) {
        mainHandler.post { onStatus(status, codeValue) }
    }

    /** POST JSON，2xx 返回解析后的 JSONObject（无 body 返回空对象），非 2xx 抛异常带状态码。 */
    private fun postJson(urlStr: String, body: JSONObject): JSONObject? {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body.toString())
            }
            val status = conn.responseCode
            val text = try {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } catch (_: Exception) {
                ""
            }
            if (status !in 200..299) {
                throw IllegalStateException("HTTP $status ${text.take(80)}")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val PUSH_INTERVAL_MS = 400L
        // lane m/b 换算参考帧（未验证，见类注释）
        private const val REF_W = 720f
        private const val REF_H = 720f
        private const val FAR_Y_NORM = 0.45f // 与 LaneDetector ROI_TOP 一致

        /** 规范化 base：去尾斜杠；无 scheme 时按局域网 http 补齐。空串 = 未配置。 */
        fun normalizeBase(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
            return s
        }

        /**
         * 按 pushframe schema 构造 frame。
         * objects.lat/fwd：由检测框中心 + 单目估算距离换算（假设水平视场角约 60°），
         * 均为估算并钳制到 schema 范围 lat∈[-30,30]、fwd∈[-10,90]、dist∈[0,120]。
         * lane 两侧都未检出时为 null；单侧时另一侧 null，不编造。
         */
        fun buildFrame(
            speedKmh: Float?,
            model: String,
            inferMs: Long?,
            detections: List<Detection>,
            lanes: LaneLines?
        ): JSONObject {
            val objects = JSONArray()
            val tanHalfFov = tan(Math.toRadians(30.0)).toFloat() // HFOV≈60° 假设
            for (det in detections) {
                val dist = det.distanceM.coerceIn(0f, 120f)
                val cx = (det.box.left + det.box.right) / 2f
                val lat = ((cx - 0.5f) * 2f * dist * tanHalfFov).coerceIn(-30f, 30f)
                val fwd = sqrt((dist * dist - lat * lat).coerceAtLeast(0f))
                    .coerceIn(-10f, 90f)
                objects.put(
                    JSONObject()
                        .put("cls", det.labelEn)
                        .put("score", det.confidence.coerceIn(0f, 1f).toDouble())
                        .put("lat", lat.toDouble())
                        .put("fwd", fwd.toDouble())
                        .put("dist", dist.toDouble())
                )
            }
            val frame = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("speedKmh", speedKmh?.toDouble() ?: JSONObject.NULL)
                .put("model", model)
                .put("inferMs", inferMs ?: JSONObject.NULL)
                .put("objects", objects)
            if (lanes == null || (lanes.left == null && lanes.right == null)) {
                frame.put("lane", JSONObject.NULL)
            } else {
                frame.put(
                    "lane", JSONObject()
                        .put("left", lanes.left?.let { laneToMb(it) } ?: JSONObject.NULL)
                        .put("right", lanes.right?.let { laneToMb(it) } ?: JSONObject.NULL)
                )
            }
            return frame
        }

        /** LaneLine（归一化 near/far x）→ 网页端 {m,b,conf}，坐标系假设见类注释（未验证）。 */
        private fun laneToMb(line: LaneLine): JSONObject {
            val xNear = line.nearX * REF_W
            val yNear = REF_H
            val xFar = line.farX * REF_W
            val yFar = FAR_Y_NORM * REF_H
            val m = ((xNear - xFar) / (yNear - yFar)).coerceIn(-3f, 3f)
            val b = (xNear - m * yNear).coerceIn(-400f, 720f)
            return JSONObject()
                .put("m", m.toDouble())
                .put("b", b.toDouble())
                .put("conf", line.confidence.coerceIn(0f, 1f).toDouble())
        }
    }
}
