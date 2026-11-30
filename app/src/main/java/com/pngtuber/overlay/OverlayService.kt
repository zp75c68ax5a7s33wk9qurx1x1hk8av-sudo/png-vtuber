package com.pngtuber.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.File

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.pngtuber.overlay.START"
        const val ACTION_LOCK = "com.pngtuber.overlay.LOCK"
        const val ACTION_HIDE = "com.pngtuber.overlay.HIDE"
        const val ACTION_SET_HIDDEN = "com.pngtuber.overlay.SET_HIDDEN"
        const val EXTRA_HIDDEN = "hidden"
        @Volatile var alive = false   // MainActivity dùng để biết service có đang chạy không
        const val ACTION_STOP = "com.pngtuber.overlay.STOP"
        const val ACTION_QUIT = "com.pngtuber.overlay.QUIT"
        private const val CHANNEL = "overlay"
        private const val NID = 1
        private const val THRESHOLD = 0.03   // ngưỡng nhận tiếng (0..1), chỉnh tại đây
        private const val HOLD_MS = 250L     // giữ ảnh 2 thêm một chút để không chớp
        private const val SHAKE_Y_DP = 5f    // độ nảy lên xuống
        private const val SHAKE_X_DP = 1.5f  // độ giật ngang
        private const val SHAKE_Y_MS = 200L  // nửa nhịp nảy (số lớn = chậm hơn)
        private const val SHAKE_X_MS = 80L   // nửa nhịp giật ngang (số lớn = chậm hơn)
        private const val PAD_DP = 8         // chừa viền để ảnh rung không bị cắt
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var lp: WindowManager.LayoutParams
    private val main = Handler(Looper.getMainLooper())
    private var box: FrameLayout? = null
    private var img: ImageView? = null
    private var attached = false
    private var shakes: List<ObjectAnimator> = emptyList()
    private var bmp1: Bitmap? = null
    private var bmp2: Bitmap? = null
    private var aspect = 1f
    private var pad = 0
    private var locked = false
    private var hidden = false
    @Volatile private var speaking = false
    @Volatile private var running = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("overlay", MODE_PRIVATE)
        locked = prefs.getBoolean("locked", false)
        hidden = prefs.getBoolean("hidden", false)
        pad = (PAD_DP * resources.displayMetrics.density).toInt()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "PNGTuber", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_LOCK -> {
                locked = !locked
                prefs.edit().putBoolean("locked", locked).apply()
                applyState()
                getSystemService(NotificationManager::class.java).notify(NID, buildNotification())
            }
            ACTION_HIDE -> {
                hidden = !hidden
                prefs.edit().putBoolean("hidden", hidden).apply()
                applyState()
                getSystemService(NotificationManager::class.java).notify(NID, buildNotification())
            }
            ACTION_SET_HIDDEN -> {
                hidden = intent?.getBooleanExtra(EXTRA_HIDDEN, hidden) ?: hidden
                prefs.edit().putBoolean("hidden", hidden).apply()
                applyState()
                getSystemService(NotificationManager::class.java).notify(NID, buildNotification())
            }
            ACTION_STOP -> stopAll()
            else -> start()
        }
        return START_NOT_STICKY
    }

    private fun hFor(w: Int) = ((w - 2 * pad) * aspect).toInt() + 2 * pad

    private fun start() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NID, n)

        bmp1 = BitmapFactory.decodeFile(File(filesDir, "img1.png").path)
        bmp2 = BitmapFactory.decodeFile(File(filesDir, "img2.png").path)
        val b1 = bmp1
        if (b1 == null || bmp2 == null) { stopAll(); return }
        aspect = b1.height.toFloat() / b1.width

        if (!attached) createOverlay() else {
            lp.height = hFor(lp.width)
            applyState()
            img?.setImageBitmap(if (speaking) bmp2 else bmp1)
        }
        startAudio()
    }

    private fun buildNotification(): Notification {
        fun pi(a: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, OverlayService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val icon = Icon.createWithResource(this, R.drawable.ic_notif)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("PNGTuber")
            .setContentText(buildString {
                append(if (locked) "Đang khóa vị trí" else "Đang chạy")
                if (hidden) append(" · Đang ẩn ảnh")
            })
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(icon, if (locked) "Mở khóa" else "Khóa", pi(ACTION_LOCK, 1)).build())
            .addAction(Notification.Action.Builder(icon, if (hidden) "Hiện ảnh" else "Ẩn ảnh", pi(ACTION_HIDE, 3)).build())
            .addAction(Notification.Action.Builder(icon, "Tắt", pi(ACTION_STOP, 2)).build())
            .build()
    }

    private fun createOverlay() {
        val dm = resources.displayMetrics
        val w = prefs.getInt("w", (dm.widthPixels * 0.45f).toInt())
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp1)
        }
        val fl = FrameLayout(this).apply {
            setPadding(pad, pad, pad, pad)
            addView(iv, FrameLayout.LayoutParams(-1, -1))
            setOnTouchListener(touch)
        }
        lp = WindowManager.LayoutParams(
            w, hFor(w),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, // cho phép kéo ra ngoài màn hình
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", (dm.widthPixels - w) / 2)
            y = prefs.getInt("y", (dm.heightPixels * 0.4f).toInt())
        }
        img = iv
        box = fl
        applyState()
        wm.addView(fl, lp)
        attached = true
        if (speaking) startShake()
    }

    private val touch = object : View.OnTouchListener {
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var multi = false
        val scale by lazy {
            ScaleGestureDetector(this@OverlayService, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean { resize(d.scaleFactor); return true }
            })
        }
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (locked) return true // khóa: không kéo, không phóng to, ảnh giữ nguyên độ đậm
            scale.onTouchEvent(e)
            if (e.pointerCount > 1) multi = true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; multi = false }
                MotionEvent.ACTION_MOVE -> if (!multi) {
                    lp.x = ox + (e.rawX - sx).toInt()
                    lp.y = oy + (e.rawY - sy).toInt()
                    wm.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    prefs.edit().putInt("x", lp.x).putInt("y", lp.y).putInt("w", lp.width).apply()
            }
            return true
        }
    }

    // Khóa: ảnh cho chạm xuyên qua và luôn đậm (alpha 1). Ẩn: ẩn khung ảnh, service vẫn chạy.
    private fun applyState() {
        if (!::lp.isInitialized) return
        lp.flags = if (locked) lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                   else lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        lp.alpha = 1f
        img?.alpha = 1f
        box?.visibility = if (hidden) View.GONE else View.VISIBLE
        if (attached) wm.updateViewLayout(box, lp)
    }

    private fun resize(f: Float) {
        if (!attached) return
        val dm = resources.displayMetrics
        val cx = lp.x + lp.width / 2f
        val cy = lp.y + lp.height / 2f
        val maxW = minOf(dm.widthPixels * 2.5f, 4000f / maxOf(1f, aspect))
        val nw = (lp.width * f).coerceIn(60f * dm.density, maxW)
        lp.width = nw.toInt()
        lp.height = hFor(lp.width)
        lp.x = (cx - lp.width / 2f).toInt()
        lp.y = (cy - lp.height / 2f).toInt()
        wm.updateViewLayout(box, lp)
    }

    // Rung khi nói: nảy lên xuống + giật ngang nhẹ
    private fun startShake() {
        val v = img ?: return
        if (shakes.isNotEmpty()) return
        val d = resources.displayMetrics.density
        val up = ObjectAnimator.ofFloat(v, View.TRANSLATION_Y, 0f, -SHAKE_Y_DP * d).apply {
            duration = SHAKE_Y_MS; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val side = ObjectAnimator.ofFloat(v, View.TRANSLATION_X, -SHAKE_X_DP * d, SHAKE_X_DP * d).apply {
            duration = SHAKE_X_MS; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
        }
        up.start(); side.start()
        shakes = listOf(up, side)
    }

    private fun stopShake() {
        shakes.forEach { it.cancel() }
        shakes = emptyList()
        img?.translationX = 0f
        img?.translationY = 0f
    }

    private fun showSpeaking(sp: Boolean) {
        img?.setImageBitmap(if (sp) bmp2 else bmp1)
        if (sp) startShake() else stopShake()
    }

    private fun startAudio() {
        if (running) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2)
        } catch (e: Exception) { return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }
        running = true
        Thread {
            try {
                val buf = ShortArray(1024)
                var last = 0L
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) continue
                    var sum = 0.0
                    for (i in 0 until n) { val v = buf[i] / 32768.0; sum += v * v }
                    val now = SystemClock.uptimeMillis()
                    if (Math.sqrt(sum / n) > THRESHOLD) last = now
                    val sp = now - last < HOLD_MS
                    if (sp != speaking) {
                        speaking = sp
                        main.post { showSpeaking(sp) }
                    }
                }
                rec.stop()
            } catch (e: Exception) {
                // lỗi micro thì bỏ qua, không làm sập app
            } finally {
                rec.release()
                running = false
            }
        }.start()
    }

    private fun removeOverlay() {
        stopShake()
        if (attached) { try { wm.removeView(box) } catch (e: Exception) {} }
        attached = false
        box = null
        img = null
    }

    private fun stopAll() {
        running = false
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        sendBroadcast(Intent(ACTION_QUIT).setPackage(packageName)) // đóng luôn màn hình app
    }

    override fun onDestroy() {
        alive = false
        running = false
        removeOverlay()
        super.onDestroy()
    }
}
