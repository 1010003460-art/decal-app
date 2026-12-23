package com.wancai.decal

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.min

/** 品牌启动页：展示「修个小图」徽章字标后进入编辑器。 */
class SplashActivity : Activity() {

    private var launched = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFFF5F1EC.toInt()
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val root = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.splash_gradient)
            isClickable = true
            setOnClickListener { enter() }
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val size = min(resources.displayMetrics.widthPixels * 0.66f, dp(270f).toFloat()).toInt()
        box.addView(ImageView(this).apply {
            setImageResource(R.drawable.brand_splash_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(size, size).apply { bottomMargin = dp(8f) })
        box.addView(tv("贴图 · 美颜 · 排版", 11f, 0xFF9A8078.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
        })
        root.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        handler.postDelayed({ enter() }, 1200L)
    }

    private fun enter() {
        if (launched) return
        launched = true
        handler.removeCallbacksAndMessages(null)
        startActivity(Intent(this, MainActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
