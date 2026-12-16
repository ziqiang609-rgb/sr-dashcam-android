package com.example.srdashcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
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
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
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
 * SR 行车记录仪：左侧 SR 俯视图（真实检测），右侧摄像头实景 + 检测框，
 * 底部控制栏（录制/锁定/分段时长/片段/感知开关），顶部状态与水印信息。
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

    // ---------- UI ----------
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0F14.toInt())
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 10, 24, 10)
        }
        statusText = TextView(this).apply {
            text = "SR行车记录仪 · 单摄像头感知，距离为单目估算，不能替代驾驶判断"
            setTextColor(0xFFC8DCF0.toInt()); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        modelStatsText = TextView(this).apply {
            text = ""
            setTextColor(0xFF9FD8FF.toInt()); textSize = 14f
            setPadding(16, 0, 16, 0)
        }
        speedText = TextView(this).apply {
            text = "-- km/h"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 22f
        }
        topBar.addView(statusText); topBar.addView(modelStatsText); topBar.addView(speedText)
        root.addView(topBar)

        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        srView = SrView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.38f)
        }
        val previewFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.62f)
        }
        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        overlayView = OverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        watermarkText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
            setShadowLayer(6f, 0f, 0f, 0xFF000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { setMargins(20, 0, 0, 16) }
        }
        previewFrame.addView(previewView)
        previewFrame.addView(overlayView)
        previewFrame.addView(watermarkText)
        middle.addView(srView); middle.addView(previewFrame)
        root.addView(middle)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 12, 16, 16)
        }
        recordButton = controlButton("● 开始录制") { toggleRecording() }
        val lockButton = controlButton("🔒 紧急锁定") { lockCurrent() }
        segmentButton = controlButton("分段 2分钟") { cycleSegmentMinutes() }
        detectButton = controlButton("实时感知 开") { toggleDetect() }
        modelButton = controlButton("模型 Lite2") { showModelPicker() }
        soundButton = controlButton("提示音 开") { toggleAlertSound() }
        val clipsButton = controlButton("片段") { showClips() }
        listOf(recordButton, lockButton, segmentButton, detectButton, modelButton, soundButton, clipsButton)
            .forEach { controls.addView(it) }
        root.addView(controls)

        setContentView(root)
    }

    private fun controlButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(8, 0, 8, 0) }
            setOnClickListener { onClick() }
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
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy -> analyzeFrame(proxy) }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA,
                    preview, analysis, videoCapture
                )
                if (detector?.isReady == true) {
                    statusText.text = "实时感知中 · 单摄像头估算距离，不能替代驾驶判断"
                }
            } catch (e: Exception) {
                statusText.text = "摄像头启动失败：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        try {
            if (!detectEnabled || detector?.isReady != true) return
            val now = System.currentTimeMillis()
            if (now - lastDetectAt < 300) return // 节流约 3fps 推理
            lastDetectAt = now
            val bitmap = imageProxyToBitmap(proxy) ?: return
            val detections = detector!!.detect(bitmap)
            bitmap.recycle()
            val modelName = detector!!.currentModel.displayName
            val inferenceMs = detector!!.lastInferenceMs
            runOnUiThread {
                overlayView.detections = detections
                srView.detections = detections
                modelStatsText.text = "$modelName · ${inferenceMs}ms · 检出${detections.size}"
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
        statusText.text = "录制中 · 每段 $segmentMinutes 分钟循环，保留最近 6 段未锁定"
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
            statusText.text = "已停止录制，片段在「片段」里回放/保存"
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
        segmentButton.text = "分段 $segmentMinutes 分钟"
        if (recording != null) scheduleSegmentRotation()
    }

    private fun toggleDetect() {
        detectEnabled = !detectEnabled
        detectButton.text = if (detectEnabled) "实时感知 开" else "实时感知 关"
        if (!detectEnabled) {
            overlayView.detections = emptyList()
            srView.detections = emptyList()
            clearFrontVehicleAlert()
        }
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
    }

    /**
     * 本车道前方最近车辆过近预警（距离为单目估算，仅作提醒）：
     * 黄：距离<12m 或 TTC<2.5s；红：距离<6m 或 TTC<1.5s（TTC≈距离/自车速度）。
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
        if (distM >= 3.5f) extremeCloseLatched = false
        if (level == 0 || !alertSoundEnabled) {
            if (level == 0) lastBeepLevel = 0
            return
        }
        val now = System.currentTimeMillis()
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
        modelButton.text = "模型 $name"
        modelStatsText.text = name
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
                    updateModelButton()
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
        speedText.text = speedKmh?.let { "${it.toInt()} km/h" } ?: "-- km/h"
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
        detector?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val PREFS_NAME = "sr_dashcam"
        private const val PREF_MODEL_ID = "model_id"
        private const val PREF_ALERT_SOUND = "alert_sound"
        private val FRONT_VEHICLE_LABELS = setOf("car", "truck", "bus", "motorcycle")
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
    }
}
