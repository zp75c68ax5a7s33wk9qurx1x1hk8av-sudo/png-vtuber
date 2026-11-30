package com.pngtuber.overlay

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import java.io.File
import kotlin.math.abs

// Giao diện: nền #111, hai nửa màn hình (trên/dưới, hoặc trái/phải khi xoay ngang), bấm để chọn ảnh.
// Giữ 0.6 giây để ẩn 2 ảnh, lúc ẩn bấm vào màn hình để chọn ảnh/video làm nền (video lặp, tắt tiếng).
class MainActivity : Activity() {

    companion object {
        private const val REQ_BG = 3
        private const val LONG_PRESS_MS = 600L
        private const val KEY_HIDDEN = "hidden"
    }

    private val views = arrayOfNulls<ImageView>(3)
    private lateinit var root: FrameLayout
    private lateinit var halves: LinearLayout
    private lateinit var bgContainer: FrameLayout
    private lateinit var bgImage: ImageView
    private lateinit var bgTexture: TextureView

    // Trạng thái ẩn/hiện 2 ảnh và xử lý cử chỉ giữ / chạm
    private var hidden = false
    private val handler = Handler(Looper.getMainLooper())
    private val slop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var longPressFired = false
    private val longPress = Runnable {
        longPressFired = true
        hidden = !hidden
        updateHidden()
    }

    // Video nền
    private var player: MediaPlayer? = null
    private var playerReady = false
    private var surface: Surface? = null
    private var videoW = 0
    private var videoH = 0
    private var bgIsVideo = false

    private val quit = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { finishAndRemoveTask() }
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
            surface = Surface(st)
            if (hidden) openVideo()
            applyCover()
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
            applyCover()
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            releasePlayer()
            surface?.release()
            surface = null
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    // Một listener duy nhất cho cả màn hình: giữ để ẩn/hiện, chạm để chọn ảnh hoặc nền
    private val touch = View.OnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                moved = false
                longPressFired = false
                handler.postDelayed(longPress, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                    moved = true
                    handler.removeCallbacks(longPress)
                }
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                if (!moved && !longPressFired) onTap(e.x, e.y)
            }
            MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(longPress)
        }
        true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        hidden = savedInstanceState?.getBoolean(KEY_HIDDEN, false) ?: false
        hideStatusBar()

        root = FrameLayout(this).apply { setBackgroundColor(0xFF111111.toInt()) }

        // Video nằm dưới, ảnh nền nằm trên; cả hai chỉ hiện khi đang ẩn 2 ảnh
        bgTexture = TextureView(this).apply { surfaceTextureListener = textureListener }
        bgImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        bgContainer = FrameLayout(this).apply {
            visibility = View.GONE
            addView(bgTexture, FrameLayout.LayoutParams(-1, -1))
            addView(bgImage, FrameLayout.LayoutParams(-1, -1))
        }

        halves = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        val pad = (8 * resources.displayMetrics.density).toInt()
        for (n in 1..2) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(pad, pad, pad, pad)
                contentDescription = "Chọn ảnh $n"
            }
            val lp = if (land) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f)
            halves.addView(iv, lp)
            views[n] = iv
            BitmapFactory.decodeFile(imgFile(n).path)?.let { iv.setImageBitmap(it) }
        }

        root.addView(bgContainer, FrameLayout.LayoutParams(-1, -1))
        root.addView(halves, FrameLayout.LayoutParams(-1, -1))
        root.setOnTouchListener(touch)
        setContentView(root)

        val f = IntentFilter(OverlayService.ACTION_QUIT)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(quit, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(quit, f)

        loadBackground()
        updateHidden()

        if (savedInstanceState == null) startOverlay(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar() // hệ thống có thể hiện lại thanh khi chạm/vuốt
    }

    override fun onResume() {
        super.onResume()
        startOverlay(false) // chỉ tự chạy khi đã đủ quyền, không mở cài đặt lặp lại
        syncVideo()
    }

    override fun onPause() {
        player?.takeIf { it.isPlaying }?.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_HIDDEN, hidden)
    }

    override fun onDestroy() {
        releasePlayer()
        handler.removeCallbacks(longPress)
        unregisterReceiver(quit)
        super.onDestroy()
    }

    // Ẩn thanh trạng thái (giờ, pin). Vẽ tràn vào vùng khuyết camera ở cạnh ngắn.
    @Suppress("DEPRECATION")
    private fun hideStatusBar() {
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.statusBars())
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    private fun imgFile(n: Int) = File(filesDir, "img$n.png")

    private fun onTap(x: Float, y: Float) {
        if (hidden) {
            pickBackground()
            return
        }
        val n = if (halves.orientation == LinearLayout.HORIZONTAL) {
            if (x < root.width / 2f) 1 else 2
        } else {
            if (y < root.height / 2f) 1 else 2
        }
        pick(n)
    }

    private fun pick(n: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(i, n)
    }

    private fun pickBackground() {
        val i = Intent(Intent.ACTION_GET_CONTENT)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            .addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(i, REQ_BG)
    }

    private fun updateHidden() {
        halves.visibility = if (hidden) View.GONE else View.VISIBLE
        bgContainer.visibility = if (hidden) View.VISIBLE else View.GONE
        syncVideo()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            1, 2 -> {
                val bmp = decode(uri) ?: return
                imgFile(requestCode).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                views[requestCode]?.setImageBitmap(bmp)
                startOverlay(true)
            }
            REQ_BG -> saveBackground(uri)
        }
    }

    private fun decode(uri: Uri): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / s > 1024) s *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = s }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) }
    } catch (e: Exception) { null }

    // Lưu nền: ảnh thành bg.png, video thành bg.mp4 (chỉ giữ một loại)
    private fun saveBackground(uri: Uri) {
        releasePlayer()
        val isVideo = contentResolver.getType(uri)?.startsWith("video") == true
        if (isVideo) {
            Thread {
                val ok = try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        File(filesDir, "bg.mp4").outputStream().use { input.copyTo(it) }
                    } != null
                } catch (e: Exception) { false }
                runOnUiThread {
                    if (ok) {
                        File(filesDir, "bg.png").delete()
                        loadBackground()
                    }
                }
            }.start()
        } else {
            val bmp = decode(uri) ?: return
            File(filesDir, "bg.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            File(filesDir, "bg.mp4").delete()
            loadBackground()
        }
    }

    private fun loadBackground() {
        releasePlayer()
        val png = File(filesDir, "bg.png")
        val mp4 = File(filesDir, "bg.mp4")
        bgIsVideo = !png.exists() && mp4.exists()
        if (png.exists()) {
            bgImage.setImageBitmap(BitmapFactory.decodeFile(png.path))
            bgImage.visibility = View.VISIBLE
        } else {
            bgImage.setImageDrawable(null)
            bgImage.visibility = View.GONE
        }
        syncVideo()
    }

    // Đang ẩn thì phát video nền, hiện lại thì tạm dừng
    private fun syncVideo() {
        if (!bgIsVideo) return
        if (hidden) {
            val p = player
            if (p == null) openVideo()
            else if (playerReady && !p.isPlaying) p.start()
        } else {
            player?.takeIf { it.isPlaying }?.pause()
        }
    }

    private fun openVideo() {
        val s = surface ?: return
        val f = File(filesDir, "bg.mp4")
        if (!bgIsVideo || !f.exists() || player != null) return
        val mp = MediaPlayer()
        try {
            mp.setDataSource(f.path)
            mp.setSurface(s)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoW = w
                videoH = h
                applyCover()
            }
            mp.setOnPreparedListener { p ->
                playerReady = true
                applyCover()
                if (hidden) p.start()
            }
            mp.prepareAsync()
            player = mp
        } catch (e: Exception) {
            mp.release()
        }
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        playerReady = false
    }

    // Phóng video đầy khung (giống object-fit: cover), cắt phần thừa ở giữa
    private fun applyCover() {
        val vw = bgTexture.width.toFloat()
        val vh = bgTexture.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val scale = maxOf(vw / videoW, vh / videoH)
        val m = Matrix()
        m.setScale(videoW * scale / vw, videoH * scale / vh, vw / 2f, vh / 2f)
        bgTexture.setTransform(m)
    }

    private fun startOverlay(openSettings: Boolean) {
        if (!imgFile(1).exists() || !imgFile(2).exists()) return
        val ok = Settings.canDrawOverlays(this) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        if (!ok) {
            // Người dùng tự bật quyền trong "Thông tin ứng dụng"
            if (openSettings) startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
            return
        }
        startForegroundService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START))
    }
}
