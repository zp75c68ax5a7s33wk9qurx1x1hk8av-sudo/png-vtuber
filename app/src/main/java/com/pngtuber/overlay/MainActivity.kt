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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageView
import android.widget.LinearLayout
import java.io.File

// Giao diện: nền #111, hai nửa màn hình (trên/dưới, hoặc trái/phải khi xoay ngang), bấm để chọn ảnh.
class MainActivity : Activity() {

    private val views = arrayOfNulls<ImageView>(3)

    private val quit = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { finishAndRemoveTask() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(0xFF111111.toInt())
        }
        val pad = (8 * resources.displayMetrics.density).toInt()
        for (n in 1..2) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(pad, pad, pad, pad)
                contentDescription = "Chọn ảnh $n"
                setOnClickListener { pick(n) }
            }
            val lp = if (land) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f)
            root.addView(iv, lp)
            views[n] = iv
            BitmapFactory.decodeFile(imgFile(n).path)?.let { iv.setImageBitmap(it) }
        }
        setContentView(root)

        val f = IntentFilter(OverlayService.ACTION_QUIT)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(quit, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(quit, f)

        if (savedInstanceState == null) startOverlay(true)
    }

    override fun onResume() {
        super.onResume()
        startOverlay(false) // chỉ tự chạy khi đã đủ quyền, không mở cài đặt lặp lại
    }

    override fun onDestroy() {
        unregisterReceiver(quit)
        super.onDestroy()
    }

    private fun imgFile(n: Int) = File(filesDir, "img$n.png")

    private fun pick(n: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(i, n)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || requestCode !in 1..2) return
        val bmp = decode(uri) ?: return
        imgFile(requestCode).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        views[requestCode]?.setImageBitmap(bmp)
        startOverlay(true)
    }

    private fun decode(uri: Uri): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / s > 1024) s *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = s }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) }
    } catch (e: Exception) { null }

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
