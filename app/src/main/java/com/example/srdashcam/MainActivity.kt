package com.example.srdashcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.YuvImage
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * SR 行车记录仪 2.3（天神之眼风味竖屏界面）：
 * 深色全屏 SR 感知（真实检测 + 经典 CV 车道线，检不出不画假线）+ 顶部中央
 * 「SR 感知中」徽章 + 左上大号 GPS 车速 + 左右半透明参数卡
 * （左：模型/推理耗时/检出数；右：前车距离估算/前车速估算）+ 右下摄像头小窗
 * （实景 + 检测框 + 水印）+ 底部按钮（录制/锁定/分段/感知/模型/提示音/片段/
 * 车机发送/服务器）。车机发送：手机算感知、帧推送到可配置服务器供车机网页显示。
 * 只显示感知，不控制车辆；无定位车速显示 --，距离/前车速均为估算并标注。
 */
class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: OverlayView
    private lateinit var srView: SrView
    private lateinit var statusText: TextView
    private lateinit var watermarkText: TextView
    private lateinit var speedText: TextView
    private lateinit var recordButton: Button
    private lateinit var detectButton: Button
    private lateinit var segmentButton: Button
    private lateinit var modelButton: Button
    private lateinit var soundButton: Button
    private lateinit var modelStatsText: TextView
    private lateinit var gpsPillText: TextView
    private lateinit var leftModelText: TextView
    private lateinit var frontDistText: TextView
    private lateinit var frontSpeedText: TextView
    private lateinit var frontStateText: TextView
    private lateinit var alertBanner: TextView
    private lateinit var badgeText: TextView
    private lateinit var laneText: TextView
    private lateinit var senderButton: Button
    private lateinit var senderPanel: LinearLayout
    private lateinit var senderCodeText: TextView
    private lateinit var senderStatusText: TextView
    private var lastDetectCount: Int? = null

    // 车道线（经典 CV）与车机发送
    private val laneDetector = LaneDetector()
    // lazy：回调里要读 sender.isActive，避免初始化期自引用
    private val sender: Sender by lazy { Sender { status, code ->
        if (::senderStatusText.isInitialized) {
            senderStatusText.text = status
            senderCodeText.text = code ?: ""
            senderCodeText.visibility = if (code.isNullOrBlank()) View.GONE else View.VISIBLE
            senderPanel.visibility =
                if (sender.isActive || code != null) View.VISIBLE else View.GONE
            if (::senderButton.isInitialized) {
                senderButton.text = if (sender.isActive) "车机发送 开" else "车机发送 关"
            }
        } }
    }

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var detector: Detector? = null
    @Volatile private var detectEnabled = true
    @Volatile private var lastDetectAt = 0L

    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var currentSegmentFile: File? = null
    private var lockCurrentSegment = false
    private var segmentMinutes = 2
    private val segmentHandler = Handler(Looper.getMainLooper())
    private var segmentRunnable: Runnable? = null
    private var recordingStartedAt = 0L

    private lateinit var clipStore: ClipStore
    private var locationManager: LocationManager? = null
    @Volatile private var speedKmh: Float? = null

    // 前车过近提示音
    @Volatile private var alertSoundEnabled = true
    private var toneGenerator: ToneGenerator? = null
    private val alertHandler = Handler(Looper.getMainLooper())
    private var lastBeepAtMs = 0L
    private var lastBeepLevel = 0
    private var extremeCloseLatched = false // 静止极近(<3m)只鸣一次，进出区间重置
    @Volatile private var lastLocation: Location? = null

    // 前车速估算：由估算距离变化率 + 自车 GPS 车速推算（见 updateFrontEstimate）
    private var lastFrontDistM: Float? = null
    private var lastFrontSampleAtMs = 0L
    private var frontSpeedEstKmh: Float? = null
    private var shownFrontDistM: Float? = null

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateWatermark()
            clockHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        clipStore = ClipStore(this)
        buildUi()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        alertSoundEnabled = prefs.getBoolean(PREF_ALERT_SOUND, true)
        updateSoundButton()
        val savedModelId = prefs.getString(PREF_MODEL_ID, Detector.DEFAULT_MODEL_ID)
            ?: Detector.DEFAULT_MODEL_ID
        detector = Detector(this, savedModelId)
        updateModelButton()
        if (detector?.isReady != true) {
            statusText.text = "感知模型加载失败：${detector?.loadError ?: "未知"}（录像功能可用，可点「模型」换一个）"
        }

        if (hasPermissions()) {
            startCamera()
            startLocation()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQ_PERMISSIONS)
        }
        clockHandler.post(clockRunnable)
    }

    // ---------- UI（2.3 天神之眼风味深色竖屏） ----------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pillBg(color: Int, radiusDp: Int = 24): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "2.3"
    } catch (_: Exception) {
        "2.3"
    }

    private fun buildUi() {
        val heightDp = resources.displayMetrics.heightPixels /
            resources.displayMetrics.density
        // 参数卡位置随屏高微调，保证小屏上不与摄像头小窗/按钮重叠
        val cardTopDp = (heightDp * 0.32f).toInt().coerceIn(228, 262)

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF050A14.toInt())
        }

        // 全屏轨迹带背景（感知显示）
        srView = SrView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(srView)

        // 左上：感知状态 + 大号 GPS 车速 + 来源/版本胶囊
        val topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        }
        statusText = TextView(this).apply {
            text = "● 感知中"
            setTextColor(0xFF5FD68B.toInt()); textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        speedText = TextView(this).apply {
            text = "--"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 76f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        val speedUnit = TextView(this).apply {
            text = " km/h"
            setTextColor(0xFF9FB4D8.toInt()); textSize = 18f
            setPadding(0, 0, 0, dp(12))
        }
        speedRow.addView(speedText); speedRow.addView(speedUnit)
        gpsPillText = TextView(this).apply {
            text = "无定位 · v${appVersion()}"
            setTextColor(0xFFD6E4F8.toInt()); textSize = 12f
            background = pillBg(0xB3121E33.toInt(), 14)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        laneText = TextView(this).apply {
            text = "车道线：未检出"
            setTextColor(0xFFD6E4F8.toInt()); textSize = 12f
            background = pillBg(0xB3121E33.toInt(), 14)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        topLeft.addView(statusText); topLeft.addView(speedRow)
        topLeft.addView(gpsPillText); topLeft.addView(laneText)
        root.addView(topLeft)

        // 顶部中央「SR 感知中」徽章（状态随感知开关/模型如实变化）
        badgeText = TextView(this).apply {
            text = "SR 感知中"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            background = pillBg(0xCC1E6FE8.toInt(), 20)
            setPadding(dp(18), dp(6), dp(18), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(16) }
        }
        root.addView(badgeText)

        // 车机发送面板：配对码大字 + 状态（发送时显示，徽章下方居中）
        senderPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = pillBg(0xD9121E33.toInt(), 18)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(58) }
        }
        senderCodeText = TextView(this).apply {
            text = ""
            setTextColor(0xFFFFFFFF.toInt()); textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        senderStatusText = TextView(this).apply {
            text = ""
            setTextColor(0xFFBFD2F0.toInt()); textSize = 12f
            gravity = Gravity.CENTER
        }
        senderPanel.addView(senderCodeText); senderPanel.addView(senderStatusText)
        root.addView(senderPanel)

        // 左参数卡：模型名 / 推理耗时 / 检出数（真实值）
        val leftCard = cardLayout(Gravity.TOP or Gravity.START, cardTopDp)
        leftCard.addView(cardTitle("模型", alignEnd = false))
        leftModelText = cardValue("Lite2", alignEnd = false)
        leftCard.addView(leftModelText)
        modelStatsText = cardSub("推理 -- ms · 检出 --", alignEnd = false)
        leftCard.addView(modelStatsText)
        root.addView(leftCard)

        // 右参数卡：前车距离估算 / 前车速估算（算不出显示 --，不模拟填充）
        val rightCard = cardLayout(Gravity.TOP or Gravity.END, cardTopDp)
        rightCard.addView(cardTitle("前车距离估算", alignEnd = true))
        frontDistText = cardValue("-- m", alignEnd = true)
        rightCard.addView(frontDistText)
        frontSpeedText = cardSub("前车速估算 -- km/h", alignEnd = true)
        rightCard.addView(frontSpeedText)
        frontStateText = cardSub("未检测到前车", alignEnd = true)
        rightCard.addView(frontStateText)
        root.addView(rightCard)

        // 前车过近横幅（参数卡下方居中，平时隐藏）
        alertBanner = TextView(this).apply {
            visibility = View.GONE
            setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(7), dp(16), dp(7))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(cardTopDp + 122) }
        }
        root.addView(alertBanner)

        // 右下摄像头小窗：实景 + 检测框 + 水印（竖屏 3:4，贴近直立画面比例）
        val previewFrame = FrameLayout(this).apply {
            background = pillBg(0xFF10151F.toInt(), 14)
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(dp(108), dp(144),
                Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(14), dp(134))
            }
        }
        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // TextureView 模式：小窗圆角裁剪与竖屏旋转都按普通 View 处理
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        overlayView = OverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        watermarkText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 10f
            setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
            maxLines = 2
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { setMargins(dp(6), 0, dp(6), dp(5)) }
        }
        previewFrame.addView(previewView)
        previewFrame.addView(overlayView)
        previewFrame.addView(watermarkText)
        root.addView(previewFrame)

        // 底部按钮两行：一行录制/锁定（大），一行其余功能，一屏可见
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recordButton = controlButton(
            "● 开始录制", weight = 1.35f, heightDp = 52,
            bg = 0xE6E5484D.toInt(), fg = 0xFFFFFFFF.toInt(), sizeSp = 16f
        ) { toggleRecording() }
        val lockButton = controlButton(
            "🔒 紧急锁定", weight = 1f, heightDp = 52,
            bg = 0xD92A3B5C.toInt(), fg = 0xFFFFFFFF.toInt(), sizeSp = 16f
        ) { lockCurrent() }
        row1.addView(recordButton); row1.addView(lockButton)
        controls.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        segmentButton = smallButton("分段2分") { cycleSegmentMinutes() }
        detectButton = smallButton("感知 开") { toggleDetect() }
        modelButton = smallButton("模型Lite2") { showModelPicker() }
        soundButton = smallButton("提示音 开") { toggleAlertSound() }
        val clipsButton = smallButton("片段") { showClips() }
        listOf(segmentButton, detectButton, modelButton, soundButton, clipsButton)
            .forEach { row2.addView(it) }
        controls.addView(row2)

        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        senderButton = smallButton("车机发送 关") { toggleSender() }
        val serverButton = smallButton("服务器设置") { showServerSettings() }
        row3.addView(senderButton); row3.addView(serverButton)
        controls.addView(row3)
        root.addView(controls)

        setContentView(root)
    }

    private fun cardLayout(cardGravity: Int, topDp: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xA6121E33.toInt(), 18) // 半透明深色卡
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(dp(140),
                ViewGroup.LayoutParams.WRAP_CONTENT, cardGravity).apply {
                topMargin = dp(topDp)
                if (cardGravity and Gravity.END != 0) rightMargin = dp(16) else leftMargin = dp(16)
            }
        }

    private fun cardTitle(text: String, alignEnd: Boolean): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFF8FA5C8.toInt()); textSize = 12f
        if (alignEnd) textAlignment = View.TEXT_ALIGNMENT_TEXT_END
    }

    private fun cardValue(text: String, alignEnd: Boolean): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFFFFFFFF.toInt()); textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
        if (alignEnd) textAlignment = View.TEXT_ALIGNMENT_TEXT_END
    }

    private fun cardSub(text: String, alignEnd: Boolean): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0xFFBFD2F0.toInt()); textSize = 13f
        setPadding(0, dp(3), 0, 0)
        if (alignEnd) textAlignment = View.TEXT_ALIGNMENT_TEXT_END
    }

    private fun controlButton(
        text: String, weight: Float, heightDp: Int, bg: Int, fg: Int, sizeSp: Float,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(fg)
        typeface = Typeface.DEFAULT_BOLD
        background = pillBg(bg, 26)
        isAllCaps = false
        setSingleLine(true)
        setPadding(dp(4), 0, dp(4), 0)
        layoutParams = LinearLayout.LayoutParams(0, dp(heightDp), weight)
            .apply { setMargins(dp(4), 0, dp(4), 0) }
        setOnClickListener { onClick() }
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button =
        controlButton(
            text, weight = 1f, heightDp = 44,
            bg = 0xC7121E33.toInt(), fg = 0xFFE4EEFC.toInt(), sizeSp = 12.5f,
            onClick = onClick
        )

    /** 顶部感知状态：只写真实状态（感知中/未检测到目标/感知已关），不写控制类文案。 */
    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        if (detector?.isReady != true) return // 模型失败原因已写在状态行，不覆盖
        val rec = if (recording != null) "录制中 · " else ""
        statusText.text = when {
            !detectEnabled -> "● ${rec}感知已关"
            lastDetectCount == null -> "● ${rec}感知中"
            lastDetectCount == 0 -> "● ${rec}感知中 · 未检测到目标"
            else -> "● ${rec}感知中 · 检出$lastDetectCount"
        }
        statusText.setTextColor(
            if (detectEnabled) 0xFF5FD68B.toInt() else 0xFF8FA5C8.toInt()
        )
        if (::badgeText.isInitialized) {
            badgeText.text = if (detectEnabled) "SR 感知中" else "SR 感知已关"
            badgeText.background = pillBg(
                if (detectEnabled) 0xCC1E6FE8.toInt() else 0xCC3A4A66.toInt(), 20
            )
        }
    }

    // ---------- 权限 ----------
    private fun hasPermissions(): Boolean = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        val cameraGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted) {
            startCamera(); startLocation()
        } else {
            statusText.text = "未授予摄像头权限，无法预览/录制。请在系统设置中允许摄像头。"
            Toast.makeText(this, "需要摄像头权限才能使用行车记录仪", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- 相机 ----------
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            // 竖屏锁定：预览/分析/录制统一目标旋转为当前显示方向（竖屏 ROTATION_0），
            // 分析帧再按 rotationDegrees 校正为直立图，检测框坐标与小窗画面同向
            @Suppress("DEPRECATION")
            val rotation = windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
            val preview = Preview.Builder()
                .setTargetRotation(rotation)
                .build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
            val analysis = ImageAnalysis.Builder()
                .setTargetRotation(rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy -> analyzeFrame(proxy) }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder).also {
                it.targetRotation = rotation
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA,
                    preview, analysis, videoCapture
                )
                refreshStatus()
            } catch (e: Exception) {
                statusText.text = "摄像头启动失败：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        try {
            if (!detectEnabled) return
            val now = System.currentTimeMillis()
            if (now - lastDetectAt < 300) return // 节流约 3fps 推理
            lastDetectAt = now
            val bitmap = imageProxyToBitmap(proxy) ?: return
            // 车道线经典 CV（内部再节流约 250ms）；模型未就绪时车道线仍可检
            val lanes = laneDetector.detect(bitmap)
            val det = detector
            val detections = if (det?.isReady == true) det.detect(bitmap) else emptyList()
            bitmap.recycle()
            val modelName = det?.currentModel?.displayName ?: "--"
            val inferenceMs = det?.lastInferenceMs ?: 0L
            // 车机发送：节流在 Sender 内（约 400ms），未开时直接跳过
            if (sender.isActive) {
                sender.pushFrame(
                    Sender.buildFrame(
                        speedKmh = speedKmh,
                        model = modelName,
                        inferMs = if (det?.isReady == true) inferenceMs else null,
                        detections = detections,
                        lanes = lanes
                    )
                )
            }
            runOnUiThread {
                overlayView.detections = detections
                srView.detections = detections
                srView.laneLines = lanes
                laneText.text = "车道线：${lanes?.statusText ?: "未检出"}"
                leftModelText.text = modelName
                modelStatsText.text = "推理 ${inferenceMs}ms · 检出${detections.size}"
                lastDetectCount = detections.size
                refreshStatus()
                evaluateFrontVehicleAlert(detections)
            }
        } catch (_: Exception) {
        } finally {
            proxy.close()
        }
    }

    /** YUV_420_888 → Bitmap（经 NV21/JPEG 中转，兼容性优先），并按旋转角校正。 */
    private fun imageProxyToBitmap(proxy: ImageProxy): Bitmap? {
        val planes = proxy.planes
        if (planes.size < 3) return null
        val ySize = planes[0].buffer.remaining()
        val uSize = planes[1].buffer.remaining()
        val vSize = planes[2].buffer.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        planes[0].buffer.get(nv21, 0, ySize)
        planes[2].buffer.get(nv21, ySize, vSize)
        planes[1].buffer.get(nv21, ySize + vSize, uSize)
        val yuv = YuvImage(nv21, ImageFormat.NV21, proxy.width, proxy.height, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, proxy.width, proxy.height), 80, out)
        val bytes = out.toByteArray()
        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val rotation = proxy.imageInfo.rotationDegrees
        if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) { bitmap.recycle(); bitmap = rotated }
        }
        return bitmap
    }

    // ---------- 录制 ----------
    private fun toggleRecording() {
        if (recording != null) stopRecording(userInitiated = true) else startRecording()
    }

    private fun startRecording() {
        val capture = videoCapture ?: run {
            Toast.makeText(this, "摄像头尚未就绪", Toast.LENGTH_SHORT).show(); return
        }
        val file = clipStore.newSegmentFile()
        currentSegmentFile = file
        lockCurrentSegment = false
        val options = FileOutputOptions.Builder(file).build()
        var pending = capture.output.prepareRecording(this, options)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            if (event is VideoRecordEvent.Finalize) {
                onSegmentFinalized(file, event.hasError())
            }
        }
        recordingStartedAt = System.currentTimeMillis()
        recordButton.text = "■ 停止录制"
        refreshStatus()
        scheduleSegmentRotation()
    }

    private fun scheduleSegmentRotation() {
        segmentRunnable?.let { segmentHandler.removeCallbacks(it) }
        val r = Runnable {
            // 到时停当前段，Finalize 回调里自动开下一段（若仍在录制状态）
            recording?.stop()
        }
        segmentRunnable = r
        segmentHandler.postDelayed(r, segmentMinutes * 60_000L)
    }

    private fun onSegmentFinalized(file: File, hasError: Boolean) {
        var saved = file
        if (lockCurrentSegment && file.exists()) {
            saved = clipStore.lockFile(file)
            lockCurrentSegment = false
        }
        if (saved.exists() && saved.length() > 0) {
            clipStore.writeMetadata(saved, watermarkLine())
        } else if (hasError) {
            Toast.makeText(this, "片段保存失败", Toast.LENGTH_SHORT).show()
        }
        clipStore.pruneUnlocked(keep = 6)

        val wasRecording = recording != null
        recording = null
        currentSegmentFile = null
        if (wasRecording && !userStoppedRecording) {
            // 分段轮换：自动开始下一段
            startRecording()
        } else {
            userStoppedRecording = false
            recordButton.text = "● 开始录制"
            refreshStatus()
        }
    }

    @Volatile private var userStoppedRecording = false

    private fun stopRecording(userInitiated: Boolean) {
        userStoppedRecording = userInitiated
        segmentRunnable?.let { segmentHandler.removeCallbacks(it) }
        recording?.stop()
    }

    private fun lockCurrent() {
        if (recording == null) {
            Toast.makeText(this, "当前未在录制", Toast.LENGTH_SHORT).show(); return
        }
        lockCurrentSegment = true
        Toast.makeText(this, "当前片段已锁定，不会被循环覆盖", Toast.LENGTH_SHORT).show()
        // 立即切段，让锁定片段尽快落盘
        segmentRunnable?.let { segmentHandler.removeCallbacks(it) }
        recording?.stop()
    }

    private fun cycleSegmentMinutes() {
        segmentMinutes = when (segmentMinutes) { 1 -> 2; 2 -> 3; else -> 1 }
        segmentButton.text = "分段${segmentMinutes}分"
        if (recording != null) scheduleSegmentRotation()
    }

    private fun toggleDetect() {
        detectEnabled = !detectEnabled
        detectButton.text = if (detectEnabled) "感知 开" else "感知 关"
        if (!detectEnabled) {
            overlayView.detections = emptyList()
            srView.detections = emptyList()
            srView.laneLines = null
            laneText.text = "车道线：未检出"
            lastDetectCount = null
            modelStatsText.text = "推理 -- ms · 检出 --"
            clearFrontVehicleAlert()
            frontStateText.text = "感知已关"
        }
        refreshStatus()
    }

    // ---------- 前车过近提示音 ----------
    private fun updateSoundButton() {
        if (::soundButton.isInitialized) {
            soundButton.text = if (alertSoundEnabled) "提示音 开" else "提示音 关"
        }
    }

    private fun toggleAlertSound() {
        alertSoundEnabled = !alertSoundEnabled
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(PREF_ALERT_SOUND, alertSoundEnabled).apply()
        updateSoundButton()
        if (alertSoundEnabled) beep(1) // 开启时短鸣一声确认音量
    }

    private fun clearFrontVehicleAlert() {
        srView.alertLevel = 0
        srView.alertDistanceM = null
        overlayView.alertLevel = 0
        lastBeepLevel = 0
        extremeCloseLatched = false
        lastFrontDistM = null
        frontSpeedEstKmh = null
        shownFrontDistM = null
        if (::frontDistText.isInitialized) {
            frontDistText.text = "-- m"
            frontSpeedText.text = "前车速估算 -- km/h"
            frontStateText.text = "未检测到前车"
            alertBanner.visibility = View.GONE
        }
    }

    /**
     * 前车速估算：前车速 ≈ 自车 GPS 车速 + 估算距离变化率×3.6。
     * 无自车速、样本间隔异常或距离跳变（疑似换目标）时返回 null 显示 --，
     * 不用模拟值填充；结果做指数平滑抑制单目距离抖动。
     */
    private fun updateFrontEstimate(distM: Float, nowMs: Long): Float? {
        val prevDist = lastFrontDistM
        val egoKmh = speedKmh
        var est = frontSpeedEstKmh
        if (egoKmh == null) {
            est = null
        } else if (prevDist != null) {
            val dtSec = (nowMs - lastFrontSampleAtMs) / 1000f
            val jumpM = distM - prevDist
            when {
                kotlin.math.abs(jumpM) >= 15f -> est = null // 疑似换目标，重新积累
                dtSec in 0.15f..2.0f -> {
                    val relMs = jumpM / dtSec
                    if (relMs in -25f..25f) {
                        val raw = (egoKmh + relMs * 3.6f).coerceIn(0f, 200f)
                        val prevEst = est
                        est = if (prevEst == null) raw else prevEst * 0.65f + raw * 0.35f
                    }
                }
            }
        }
        lastFrontDistM = distM
        lastFrontSampleAtMs = nowMs
        frontSpeedEstKmh = est
        return est
    }

    /**
     * 本车道前方最近车辆：右卡显示距离估算/前车速估算；过近时预警
     * （距离为单目估算，仅作提醒）：黄：距离<12m 或 TTC<2.5s；
     * 红：距离<6m 或 TTC<1.5s（TTC≈距离/自车速度）。
     * 同等级蜂鸣至少间隔 1s，升级立即鸣；车速<5km/h 不鸣（排队不吵），
     * 但距离极近<3m 时短鸣一次（离开区间后才可再鸣）。
     */
    private fun evaluateFrontVehicleAlert(detections: List<Detection>) {
        val front = detections
            .filter { it.inOwnLane && it.labelEn in FRONT_VEHICLE_LABELS }
            .minByOrNull { it.distanceM }
        if (front == null) {
            clearFrontVehicleAlert()
            return
        }
        val distM = front.distanceM
        val now = System.currentTimeMillis()
        val frontSpeedEst = updateFrontEstimate(distM, now)
        shownFrontDistM = distM
        frontDistText.text = "${distM.toInt()} m"
        frontSpeedText.text = frontSpeedEst?.let {
            "前车速估算 ${it.toInt()} km/h"
        } ?: "前车速估算 -- km/h"
        frontStateText.text = "本车道前车"

        val speed = speedKmh ?: 0f
        val speedMs = speed / 3.6f
        val ttcSec = if (speedMs > 0.5f) distM / speedMs else Float.MAX_VALUE
        val level = when {
            distM < 6f || ttcSec < 1.5f -> 2
            distM < 12f || ttcSec < 2.5f -> 1
            else -> 0
        }
        srView.alertLevel = level
        srView.alertDistanceM = if (level > 0) distM else null
        overlayView.alertLevel = level
        if (level > 0) {
            alertBanner.text = if (level == 2) {
                "⚠ 前车过近 · 估算${distM.toInt()}m"
            } else {
                "前车较近 · 估算${distM.toInt()}m"
            }
            alertBanner.background = pillBg(
                if (level == 2) 0xE6E5484D.toInt() else 0xE6E8A13A.toInt(), 18
            )
            alertBanner.visibility = View.VISIBLE
        } else {
            alertBanner.visibility = View.GONE
        }
        if (distM >= 3.5f) extremeCloseLatched = false
        if (level == 0 || !alertSoundEnabled) {
            if (level == 0) lastBeepLevel = 0
            return
        }
        if (speed < 5f) {
            // 静止/低速：只在极近<3m 时短鸣一次
            if (distM < 3f && !extremeCloseLatched) {
                extremeCloseLatched = true
                beep(1)
                lastBeepAtMs = now
                lastBeepLevel = level
            }
            return
        }
        val escalated = level > lastBeepLevel
        if (escalated || now - lastBeepAtMs >= 1000L) {
            beep(level)
            lastBeepAtMs = now
            lastBeepLevel = level
        }
    }

    /** 蜂鸣：黄=一声短鸣，红=三声急促连鸣。 */
    private fun beep(level: Int) {
        try {
            val tg = toneGenerator ?: ToneGenerator(AudioManager.STREAM_ALARM, 100)
                .also { toneGenerator = it }
            if (level >= 2) {
                repeat(3) { i ->
                    alertHandler.postDelayed({
                        try { tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 160) }
                        catch (_: Exception) {}
                    }, i * 220L)
                }
            } else {
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
            }
        } catch (_: Exception) {
            // 无音频设备/被系统拒绝时静默，视觉红闪仍在
        }
    }

    // ---------- 识别模型切换 ----------
    private fun updateModelButton() {
        val name = detector?.currentModel?.displayName ?: "Lite2"
        modelButton.text = "模型$name"
        leftModelText.text = name
        modelStatsText.text = "推理 -- ms · 检出 --"
    }

    private fun showModelPicker() {
        val models = Detector.MODELS
        val currentIdx = models.indexOfFirst { it.id == detector?.currentModel?.id }
        val items = models.map { it.description }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择识别模型（切换即时生效）")
            .setSingleChoiceItems(items, currentIdx) { dialog, which ->
                dialog.dismiss()
                switchModel(models[which].id)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun switchModel(modelId: String) {
        val det = detector ?: return
        if (det.currentModel.id == modelId && det.isReady) return
        modelStatsText.text = "模型切换中…"
        // 与推理共用单线程 executor，天然串行，不会和 detect 并发
        analysisExecutor.execute {
            val error = det.switchModel(modelId)
            runOnUiThread {
                if (error == null) {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(PREF_MODEL_ID, modelId).apply()
                    overlayView.detections = emptyList()
                    srView.detections = emptyList()
                    lastDetectCount = null
                    clearFrontVehicleAlert()
                    updateModelButton()
                    refreshStatus()
                    Toast.makeText(
                        this, "已切换到 ${det.currentModel.description}",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    updateModelButton()
                    Toast.makeText(
                        this, "模型切换失败：$error（继续用 ${det.currentModel.displayName}）",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // ---------- 车机发送模式 ----------
    private fun senderBase(): String =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(PREF_SENDER_BASE, "") ?: ""

    private fun toggleSender() {
        if (sender.isActive) {
            sender.stop()
            return
        }
        val base = senderBase()
        if (Sender.normalizeBase(base).isEmpty()) {
            Toast.makeText(this, "未配置服务器地址，先填写", Toast.LENGTH_SHORT).show()
            showServerSettings()
            return
        }
        senderPanel.visibility = View.VISIBLE
        senderStatusText.text = "正在连接服务器…"
        sender.start(base)
    }

    /** 服务器地址设置：存 SharedPreferences；改完若正在发送需关开一次生效。 */
    private fun showServerSettings() {
        val input = EditText(this).apply {
            setText(senderBase())
            hint = "如 http://192.168.1.10:8080（占位示例，填你的服务器）"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("车机发送服务器地址")
            .setMessage("手机把感知帧推送到该地址，车机网页输入配对码显示。留空 = 未配置。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val value = input.text.toString().trim()
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(PREF_SENDER_BASE, value).apply()
                Toast.makeText(
                    this,
                    if (value.isEmpty()) "已清空（未配置）"
                    else if (sender.isActive) "已保存，关开一次「车机发送」生效"
                    else "已保存，点「车机发送」开始",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 片段列表 ----------
    private fun showClips() {
        val clips = clipStore.listClips()
        if (clips.isEmpty()) {
            Toast.makeText(this, "暂无片段", Toast.LENGTH_SHORT).show(); return
        }
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        val items = clips.map {
            "${if (it.locked) "🔒 " else ""}${fmt.format(Date(it.lastModified))} · " +
                "${it.sizeBytes / 1024 / 1024}MB · ${it.fileName}"
        }
        val listView = ListView(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, items)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("录制片段（点按操作）")
            .setView(listView)
            .setNegativeButton("关闭", null)
            .create()
        listView.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            showClipActions(clips[position])
        }
        dialog.show()
    }

    private fun showClipActions(clip: Clip) {
        val file = File(clipStore.clipsDir, clip.fileName)
        AlertDialog.Builder(this)
            .setTitle(clip.fileName)
            .setItems(arrayOf("回放", "保存到相册", "删除")) { _, which ->
                when (which) {
                    0 -> playClip(file)
                    1 -> {
                        val ok = clipStore.saveToGallery(file)
                        Toast.makeText(
                            this,
                            if (ok) "已保存到相册 Movies/SR行车记录仪" else "保存失败",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> {
                        file.delete()
                        File(clipStore.clipsDir, file.nameWithoutExtension + ".txt").delete()
                        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun playClip(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "没有可用的视频播放器", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- 定位/水印 ----------
    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        try {
            locationManager?.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, this
            )
        } catch (_: Exception) {
        }
        try {
            locationManager?.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER, 2000L, 0f, this
            )
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        lastLocation = location
        speedKmh = if (location.hasSpeed()) location.speed * 3.6f else null
        // SR 动感：真实 GPS 车速驱动地面滚动；无速度则静止
        if (::srView.isInitialized) srView.speedKmh = speedKmh
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun watermarkLine(): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val speed = speedKmh?.let { "${it.toInt()} km/h" } ?: "-- km/h"
        val loc = lastLocation?.let {
            " %.5f,%.5f".format(it.latitude, it.longitude)
        } ?: ""
        return "$ts  $speed$loc"
    }

    private fun updateWatermark() {
        // GPS 超过 5 秒无更新视为信号丢失：车速清零，SR 动感停下，不编造速度
        val loc = lastLocation
        if (loc != null && System.currentTimeMillis() - loc.time > 5000L) {
            speedKmh = null
            if (::srView.isInitialized) srView.speedKmh = null
        }
        watermarkText.text = watermarkLine()
        speedText.text = speedKmh?.let { "${it.toInt()}" } ?: "--"
        gpsPillText.text = if (speedKmh != null) {
            "GPS 车速 · v${appVersion()}"
        } else {
            "无定位 · v${appVersion()}"
        }
        // 前车数据超过 2.5 秒无新样本（感知停滞等）：清掉右卡/预警，不留旧值
        if (shownFrontDistM != null &&
            System.currentTimeMillis() - lastFrontSampleAtMs > 2500L
        ) {
            clearFrontVehicleAlert()
        }
        if (recording != null) {
            val sec = (System.currentTimeMillis() - recordingStartedAt) / 1000
            recordButton.text = "■ 停止录制 ${sec / 60}:${"%02d".format(sec % 60)}"
        }
    }

    // ---------- 生命周期 ----------
    override fun onPause() {
        super.onPause()
        if (recording != null) {
            stopRecording(userInitiated = true)
            Toast.makeText(this, "切到后台，录制已停止并保存", Toast.LENGTH_LONG).show()
            statusText.text = "录制因切后台已停止并保存，回到前台可重新开始"
        }
    }

    override fun onDestroy() {
        clockHandler.removeCallbacks(clockRunnable)
        segmentRunnable?.let { segmentHandler.removeCallbacks(it) }
        locationManager?.removeUpdates(this)
        alertHandler.removeCallbacksAndMessages(null)
        toneGenerator?.release()
        toneGenerator = null
        sender.shutdown()
        detector?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val PREFS_NAME = "sr_dashcam"
        private const val PREF_MODEL_ID = "model_id"
        private const val PREF_ALERT_SOUND = "alert_sound"
        private const val PREF_SENDER_BASE = "sender_base"
        private val FRONT_VEHICLE_LABELS = setOf("car", "truck", "bus", "motorcycle")
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
    }
}
