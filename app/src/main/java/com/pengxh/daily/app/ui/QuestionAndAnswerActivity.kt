package com.pengxh.daily.app.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pengxh.daily.app.base.KotlinBaseActivity
import com.pengxh.daily.app.databinding.ActivityQuestionAndAnswerBinding
import com.pengxh.daily.app.extensions.show

class QuestionAndAnswerActivity : KotlinBaseActivity<ActivityQuestionAndAnswerBinding>() {

    override fun initViewBinding(): ActivityQuestionAndAnswerBinding {
        return ActivityQuestionAndAnswerBinding.inflate(layoutInflater)
    }

    override fun setupTopBarLayout() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, systemBars.top, view.paddingRight, systemBars.bottom)
            insets
        }

        WindowInsetsControllerCompat(window, binding.rootView).isAppearanceLightStatusBars = true
        binding.toolbar.setNavigationOnClickListener { finish() }
    }


    @SuppressLint("SetJavaScriptEnabled")
    override fun initOnCreate(savedInstanceState: Bundle?) {
        binding.marqueeView.requestFocus()
        binding.webView.apply {
            // 搜索功能由本地页面的 JavaScript 实现，外部页面在浏览器中打开。
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView, request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    if (uri.scheme == "file" && uri.path == "/android_asset/QuestionAndAnswer.html") {
                        return false
                    }
                    if (uri.scheme == "http" || uri.scheme == "https") {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (e: ActivityNotFoundException) {
                            "未找到可打开链接的浏览器".show(this@QuestionAndAnswerActivity)
                        }
                    } else {
                        "无法打开此链接".show(this@QuestionAndAnswerActivity)
                    }
                    return true
                }
            }
            loadUrl("file:///android_asset/QuestionAndAnswer.html")
        }
    }

    override fun observeRequestState() {

    }

    override fun initEvent() {

    }

    override fun onDestroy() {
        binding.rootView.removeView(binding.webView)
        binding.webView.destroy()
        super.onDestroy()
    }
}