package com.example.fishmacro

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private companion object {
        const val REQ_CAPTURE = 100
        const val REQ_NOTI = 101
    }

    private lateinit var status: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTI)
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(20))
        }

        col.addView(TextView(this).apply {
            text = "Fish Macro"
            textSize = 24f
        })

        col.addView(TextView(this).apply {
            text = "순서: ① 오버레이 권한 → ② 접근성 서비스 켜기 → ③ 화면 캡처 시작\n" +
                "게임에서: 패널의 [영역 선택]으로 낚시 바를 감싸고, [누르는 위치]로 빈 영역을 한 번 탭한 뒤 [시작]\n\n" +
                "※ 매크로는 게임 약관을 위반할 수 있고 제재를 받을 수 있습니다. 본인 책임으로 사용하세요."
            textSize = 14f
            setPadding(0, dp(12), 0, dp(16))
        })

        fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

        col.addView(btn("1. 오버레이 권한") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        col.addView(btn("2. 접근성 설정 열기") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(btn("3. 화면 캡처 시작") {
            when {
                !Settings.canDrawOverlays(this) ->
                    Toast.makeText(this, "먼저 오버레이 권한을 허용하세요", Toast.LENGTH_SHORT).show()
                TouchService.inst == null ->
                    Toast.makeText(this, "먼저 접근성 서비스를 켜세요", Toast.LENGTH_SHORT).show()
                else -> {
                    val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    @Suppress("DEPRECATION")
                    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
                }
            }
        })

        status = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.START
            setPadding(0, dp(16), 0, 0)
        }
        col.addView(status)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        status.text = if (TouchService.inst != null) "● 접근성 연결됨" else "● 접근성 꺼짐"
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, FishService::class.java)
                .putExtra(FishService.EXTRA_CODE, resultCode)
                .putExtra(FishService.EXTRA_DATA, data)
            startForegroundService(i)
            moveTaskToBack(true)
        }
    }
}
