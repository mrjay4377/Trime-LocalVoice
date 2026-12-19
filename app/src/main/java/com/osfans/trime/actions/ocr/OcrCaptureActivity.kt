// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.actions.ocr

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.osfans.trime.ime.voice.TtsController
import timber.log.Timber
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 全屏拍照识字：整个屏幕就是相机取景/相册画面，识别结果留在本页编辑，
 * 点「上屏」才把文字送回输入法。识别完不再自动切回键盘。
 */
class OcrCaptureActivity : AppCompatActivity() {
    private companion object {
        const val REQ_CAMERA = 0xC201
        const val REQ_PICK = 0xC202
        const val MAX_IMAGE_SIDE = 4096
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var bottomBar: LinearLayout
    private lateinit var resultPanel: ScrollView
    private lateinit var resultEdit: EditText
    private lateinit var shutterButton: Button
    private lateinit var modelButton: Button
    private lateinit var rotateButton: Button

    private var imageCapture: ImageCapture? = null
    private var previewUseCase: Preview? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var cameraExecutor: ExecutorService

    /** 当前取景旋转（相对设备自然方向，0/90/180/270）。点旋转按钮每次 +90°。 */
    private var viewRotation = Surface.ROTATION_0

    private var modelsReady = false
    private var recognizing = false

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全屏：盖住状态栏，黑色底
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
        cameraExecutor = Executors.newSingleThreadExecutor()
        // 每次进入都是一次新会话：清掉上次可能残留的挂起结果。
        OcrCaptureBridge.clear()
        buildViews()
        checkModels()
        if (hasCameraPermission()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @SuppressLint("SetTextI18n")
    private fun buildViews() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(18, 18, 18)) }

        previewView =
            PreviewView(this).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
        root.addView(previewView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 顶栏：返回 / 标题 / 模型
        val topBar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(32), dp(12), dp(8))
                setBackgroundColor(0x99000000.toInt())
            }
        val back =
            Button(this).apply {
                text = "✕"
                textSize = 18f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { finish() }
            }
        val title =
            TextView(this).apply {
                text = "拍照识字"
                setTextColor(Color.WHITE)
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { gravity = Gravity.CENTER_HORIZONTAL }
            }
        rotateButton =
            Button(this).apply {
                text = "↻ 旋转"
                textSize = 13f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { rotateCamera() }
            }
        modelButton =
            Button(this).apply {
                text = "模型"
                textSize = 13f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { showModelMenu() }
            }
        topBar.addView(back, LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT))
        topBar.addView(title)
        topBar.addView(rotateButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        topBar.addView(modelButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(topBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        statusText =
            TextView(this).apply {
                text = "对准文字，点拍照识别"
                setTextColor(Color.WHITE)
                textSize = 13f
                setBackgroundColor(0x99000000.toInt())
                setPadding(dp(12), dp(6), dp(12), dp(6))
                gravity = Gravity.CENTER
            }
        root.addView(statusText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { topMargin = dp(86) })

        // 底栏：相册 / 拍照 / 全部重识
        bottomBar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(16), dp(16), dp(40))
                setBackgroundColor(0xCC000000.toInt())
            }
        val album =
            Button(this).apply {
                text = "相册"
                textSize = 15f
                setOnClickListener { pickGallery() }
            }
        shutterButton =
            Button(this).apply {
                text = "拍照"
                textSize = 18f
                setOnClickListener { takePhoto() }
            }
        val whole =
            Button(this).apply {
                text = "全图重识"
                textSize = 14f
                setOnClickListener { recognizeLastFull() }
            }
        bottomBar.addView(album, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottomBar.addView(shutterButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
        bottomBar.addView(whole, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bottomBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // 结果面板：整图识别后留在本页编辑
        resultEdit =
            EditText(this).apply {
                textSize = 16f
                setTextColor(Color.rgb(30, 30, 30))
                setBackgroundColor(Color.WHITE)
                gravity = Gravity.TOP
                setPadding(dp(12), dp(12), dp(12), dp(12))
                minHeight = dp(160)
            }
        val commit =
            Button(this).apply {
                text = "上屏"
                textSize = 16f
                setOnClickListener { commitResult() }
            }
        val copy =
            Button(this).apply {
                text = "复制"
                textSize = 14f
                setOnClickListener {
                    copyText(resultEdit.text.toString())
                    toast("已复制")
                }
            }
        val speak =
            Button(this).apply {
                text = "朗读"
                textSize = 14f
                setOnClickListener {
                    val text = resultEdit.text.toString()
                    if (text.isNotBlank() && !TtsController.speak(applicationContext, text)) toast("朗读不可用")
                }
            }
        val backToCamera =
            Button(this).apply {
                text = "重拍"
                textSize = 14f
                setOnClickListener { hideResult() }
            }
        val actions =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(commit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
                addView(copy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(speak, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(backToCamera, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
        val resultCard =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(245, 245, 245))
                setPadding(dp(12), dp(12), dp(12), dp(12))
                addView(resultEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)))
                addView(actions, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        resultPanel =
            ScrollView(this).apply {
                setBackgroundColor(Color.rgb(30, 30, 30))
                visibility = View.GONE
                addView(resultCard, FrameLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        root.addView(resultPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            statusText.text = "需要相机权限才能拍照，可用相册选图"
        }
    }

    private fun startCamera() {
        if (imageCapture != null) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener(
            {
                val provider = runCatching { future.get() }.getOrNull()
                if (provider == null) {
                    statusText.text = "相机无法启动，可用相册选图"
                    return@addListener
                }
                cameraProvider = provider
                bindCamera(provider)
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    /** 用当前 [viewRotation] 绑定相机：取景画面与拍照输出方向一致。 */
    private fun bindCamera(provider: ProcessCameraProvider) {
        val preview =
            Preview.Builder()
                .setTargetRotation(viewRotation)
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        imageCapture =
            ImageCapture.Builder()
                .setTargetRotation(viewRotation)
                .build()
        previewUseCase = preview
        runCatching {
            provider.unbindAll()
            provider.bindToLifecycle(this, androidx.camera.core.CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
        }.onFailure {
            Timber.w(it, "ocr capture: bind camera failed")
            statusText.text = "相机无法启动，可用相册选图"
        }
    }

    /**
     * 「旋转」按键：把取景画面转向 90°（0→90→180→270→0）。
     * CameraX 的 targetRotation 让取景预览和拍照输出一起转，拍照时无需再按 exif 旋转。
     */
    private fun rotateCamera() {
        viewRotation =
            when (viewRotation) {
                Surface.ROTATION_0 -> Surface.ROTATION_90
                Surface.ROTATION_90 -> Surface.ROTATION_180
                Surface.ROTATION_180 -> Surface.ROTATION_270
                else -> Surface.ROTATION_0
            }
        // setTargetRotation 可在已绑定的 use case 上直接调用，无需重新 bind。
        previewUseCase?.targetRotation = viewRotation
        imageCapture?.targetRotation = viewRotation
        toast("画面已旋转")
    }

    private fun takePhoto() {
        val capture = imageCapture
        if (capture == null) {
            toast("相机还没准备好")
            return
        }
        if (!modelsReady) {
            statusText.text = "模型未就绪，先点右上角「模型」下载"
            return
        }
        statusText.text = "拍照中…"
        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bitmap = image.toBitmapOrNull()
                    val rotation = image.imageInfo.rotationDegrees
                    image.close()
                    if (bitmap == null) {
                        runOnUiThread { statusText.text = "这张照片读不出来，再拍一次" }
                        return
                    }
                    val upright = rotateBitmap(bitmap, rotation)
                    runOnUiThread { recognize(upright) }
                }

                override fun onError(exception: ImageCaptureException) {
                    Timber.w(exception, "ocr capture: take picture failed")
                    runOnUiThread { statusText.text = "拍照失败，再试一次" }
                }
            },
        )
    }

    private fun pickGallery() {
        OcrPermissionActivity.pickCallback = { uri -> loadGalleryImage(uri) }
        runCatching {
            val picker =
                if (Build.VERSION.SDK_INT >= 33) {
                    Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                } else {
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
                }
            startActivityForResult(picker, REQ_PICK)
        }.onFailure {
            OcrPermissionActivity.pickCallback = null
            Timber.w(it, "ocr capture: launch picker failed")
            toast("打不开相册")
        }
    }

    @Deprecated("startActivityForResult 仍是拿到系统选择器结果最直接的方式")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK) return
        val uri = if (resultCode == RESULT_OK) data?.data else null
        if (uri == null) {
            OcrPermissionActivity.pickCallback = null
            return
        }
        // OcrPermissionActivity 的回调是给面板用的；这里直接自己解码，先清掉避免误触
        OcrPermissionActivity.pickCallback = null
        loadGalleryImage(uri)
    }

    private fun loadGalleryImage(uri: Uri) {
        val bitmap =
            runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(input, null, bounds)
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    var sample = 1
                    while (longest / (sample * 2) >= MAX_IMAGE_SIDE) sample *= 2
                    contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    }
                }
            }.getOrNull()
        if (bitmap == null) {
            toast("这张图片读不出来，换一张试试")
            return
        }
        lastFullBitmap = bitmap
        recognize(bitmap)
    }

    private var lastFullBitmap: Bitmap? = null

    private fun recognizeLastFull() {
        val bitmap = lastFullBitmap
        if (bitmap == null) {
            toast("还没有拍过照片")
            return
        }
        recognize(bitmap)
    }

    private fun recognize(bitmap: Bitmap) {
        if (recognizing) {
            toast("正在识别，稍等一下")
            return
        }
        if (!modelsReady) {
            statusText.text = "模型未就绪，先点右上角「模型」下载"
            return
        }
        lastFullBitmap = bitmap
        recognizing = true
        hideResult(showCamera = false)
        statusText.text = "识别中…（整幅画面）"
        val appContext = applicationContext
        cameraExecutor.execute {
            // 先等模型就绪（首次可能要下载 ~31MB），再识别整幅画面。
            // ensureReady 内部已把 cls/beam/deskew 强制关掉，走 v146 的纯贪心路径。
            var ready = OcrRecognizer.isReady()
            if (!ready) ready = OcrRecognizer.ensureReady(appContext)
            val text = if (ready) OcrRecognizer.recognize(bitmap, false) else null
            val error = if (!ready) OcrRecognizer.lastError else null
            runOnUiThread {
                recognizing = false
                if (text.isNullOrBlank()) {
                    statusText.text = if (error != null) "识别不可用：$error" else "整幅画面里没认出文字，换个角度再拍"
                    previewView.visibility = View.VISIBLE
                    bottomBar.visibility = View.VISIBLE
                } else {
                    // 用户选定：关掉全屏页，回键盘显示 v146 那种可编辑深灰卡片。
                    // 文字挂到桥接，Activity finish 后键盘回来由 Service 取走显示卡片。
                    OcrCaptureBridge.showCard(text)
                    toast("识别完成")
                    finish()
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showResult(text: String) {
        statusText.text = "识别完成 · 可编辑后上屏"
        previewView.visibility = View.GONE
        bottomBar.visibility = View.GONE
        resultEdit.setText(text)
        resultEdit.setSelection(text.length)
        resultPanel.visibility = View.VISIBLE
    }

    private fun hideResult(showCamera: Boolean = true) {
        resultPanel.visibility = View.GONE
        if (showCamera) {
            previewView.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            statusText.text = "对准文字，点拍照识别"
        }
    }

    private fun commitResult() {
        val text = resultEdit.text.toString()
        if (text.isBlank()) {
            toast("没有可上屏的文字")
            return
        }
        OcrCaptureBridge.commit(text)
        finish()
    }

    private fun copyText(text: String) {
        runCatching {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("ocr-result", text))
        }.onFailure { Timber.w(it, "ocr capture: copy failed") }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- 模型

    private fun checkModels() {
        val entry = OcrModelStore.entry(this)
        modelsReady = entry.ready
        modelButton.text = if (modelsReady) "模型✓" else "下载模型"
        if (!modelsReady) {
            statusText.text = "第一次使用需要下载识别模型（约31MB），点右上角「模型」安装"
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showModelMenu() {
        if (modelsReady) {
            statusText.text = "识别模型已安装（含方向模型）"
            return
        }
        installModels()
    }

    @SuppressLint("SetTextI18n")
    private fun installModels() {
        if (recognizing) return
        modelButton.isEnabled = false
        statusText.text = "下载识别模型 0%…"
        OcrModelStore.downloadProgress = { current, total, name ->
            val percent = if (total > 0) (current * 100 / total).toInt() else 0
            runOnUiThread { statusText.text = "下载 $name $percent%" }
        }
        cameraExecutor.execute {
            val entry = OcrModelStore.ensureInstalled(applicationContext)
            OcrModelStore.ensureCls(applicationContext)
            val ready = OcrRecognizer.ensureReady(applicationContext)
            runOnUiThread {
                OcrModelStore.downloadProgress = null
                modelButton.isEnabled = true
                modelsReady = entry.ready && ready
                modelButton.text = if (modelsReady) "模型✓" else "重试下载"
                statusText.text = if (modelsReady) "模型已就绪，对准文字点拍照" else "模型安装失败，点「重试下载」再试"
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        OcrPermissionActivity.pickCallback = null
        OcrModelStore.downloadProgress = null
        cameraProvider?.unbindAll()
        cameraExecutor.shutdown()
    }
}

private fun ImageProxy.toBitmapOrNull(): Bitmap? = runCatching { toBitmap() }.getOrNull()

private fun rotateBitmap(source: Bitmap, degrees: Int): Bitmap {
    if (degrees == 0) return source
    val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
    return runCatching {
        Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }.getOrElse { source }
}
