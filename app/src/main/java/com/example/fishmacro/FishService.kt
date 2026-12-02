package com.example.fishmacro

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * 화면 캡처 + 오버레이 패널 + 낚시 루프.
 *
 * 상태 흐름:  CAST(누르기) → WAIT(바가 나타나길 대기) → FIGHT(알약을 물고기에 맞추기) → DONE(쿨다운) → CAST ...
 */
class FishService : Service() {

    enum class St { IDLE, CAST, WAIT, FIGHT, DONE }

    companion object {
        const val ACTION_STOP = "STOP_ALL"
        const val ACTION_SHOW = "SHOW_UI"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH_ID = "fishmacro"
        private const val NOTI_ID = 17
        private const val TICK_MS = 16L
    }

    // ---- 시스템 / 스레드 ----
    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null

    // ---- 캡처 ----
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0
    private var capH = 0
    private var gotFrame = false
    private var lastEnsure = 0L

    // ---- 사용자 설정 ----
    private var roi: Rect? = null
    private var pressX = -1f
    private var pressY = -1f
    private var castMs = 400
    private var invert = false

    // ---- 실행 상태 ----
    @Volatile private var running = false
    @Volatile private var st = St.IDLE
    private var stAt = 0L
    private var holding = false
    private var castStart = 0L
    private var castFor = 0L
    private var seen = 0
    private var lastSeen = 0L
    private var prevT = 0L
    private var prevFish = 0
    private var prevPill = 0
    private var fishVel = 0f
    private var pillVel = 0f
    private var lastErr = ""
    private var ctrlErr = 0f
    private var lastBar: BarState? = null
    private var frames = 0
    private var fishCount = 0
    private var avgTickMs = 8f
    private var lastPush = 0L

    // ---- UI ----
    private var panel: View? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var statusTv: TextView? = null
    private var startBtn: Button? = null
    private var castTv: TextView? = null
    private var invertBtn: Button? = null
    private var picker: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    // =====================================================================
    //  서비스 시작 / 종료
    // =====================================================================

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SHOW -> {
                panel?.visibility = View.VISIBLE
                return START_NOT_STICKY
            }
        }

        startFg()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (proj == null && data != null && code == Activity.RESULT_OK) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    ui.post { stopSelf() }
                }
            }, ui)
            proj = p

            thread = HandlerThread("fish-loop").also { it.start() }
            bg = Handler(thread!!.looper)

            try {
                ensureCapture()
            } catch (t: Throwable) {
                lastErr = "capture: $t"
            }
            showPanel()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_ID, "Fish Macro", NotificationManager.IMPORTANCE_LOW)
        )
        fun pi(action: String, req: Int) = PendingIntent.getService(
            this, req,
            Intent(this, FishService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val n = Notification.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_fish)
            .setContentTitle("Fish Macro 실행 중")
            .setContentText("UI가 숨겨져 있으면 아래 'UI 보기'를 누르세요")
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_fish), "UI 보기", pi(ACTION_SHOW, 1)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_fish), "종료", pi(ACTION_STOP, 2)
                ).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTI_ID, n)
        }
    }

    override fun onDestroy() {
        running = false
        try { hold(false) } catch (_: Throwable) {}
        picker?.let { runCatching { wm.removeView(it) } }
        panel?.let { runCatching { wm.removeView(it) } }
        picker = null
        panel = null
        runCatching { vd?.release() }
        runCatching { reader?.close() }
        val p = proj
        proj = null
        runCatching { p?.stop() }
        thread?.quitSafely()
        super.onDestroy()
    }

    // =====================================================================
    //  화면 캡처
    // =====================================================================

    private fun realSize(): IntArray {
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            intArrayOf(b.width(), b.height(), dpi)
        } else {
            val p = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            intArrayOf(p.x, p.y, dpi)
        }
    }

    /** 화면 크기(회전 포함)가 바뀌면 가상 디스플레이를 다시 맞춘다. */
    private fun ensureCapture() {
        val p = proj ?: return
        val (w, h, dpi) = realSize().let { Triple(it[0], it[1], it[2]) }
        if (vd != null && w == capW && h == capH) return

        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val cur = vd
        if (cur == null) {
            vd = p.createVirtualDisplay(
                "fish-cap", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, null,
            )
        } else {
            cur.resize(w, h, dpi)
            cur.surface = r.surface
        }
        val old = reader
        reader = r
        capW = w
        capH = h
        runCatching { old?.close() }
    }

    /** ROI 영역만 ARGB IntArray로 복사한다. 새 프레임이 없으면 null. */
    private fun grabRoi(rc: Rect): IntArray? {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            gotFrame = false
            return null
        }
        gotFrame = true
        try {
            val l = rc.left.coerceIn(0, img.width - 1)
            val t = rc.top.coerceIn(0, img.height - 1)
            val r = rc.right.coerceIn(l + 1, img.width)
            val b = rc.bottom.coerceIn(t + 1, img.height)
            val w = r - l
            val h = b - t

            val pl = img.planes[0]
            val buf = pl.buffer
            val rs = pl.rowStride
            val ps = pl.pixelStride
            val out = IntArray(w * h)
            for (y in 0 until h) {
                var o = (t + y) * rs + l * ps
                val row = y * w
                for (x in 0 until w) {
                    val rr = buf.get(o).toInt() and 0xFF
                    val gg = buf.get(o + 1).toInt() and 0xFF
                    val bb = buf.get(o + 2).toInt() and 0xFF
                    out[row + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    o += ps
                }
            }
            frameW = w
            return out
        } finally {
            img.close()
        }
    }

    private var frameW = 0

    private fun look(): BarState? {
        val rc = roi ?: return null
        val px = grabRoi(rc) ?: return null
        frames++
        val w = frameW
        val h = px.size / max(1, w)
        val s = Detector.detect(px, w, h)
        lastBar = s
        return s
    }

    // =====================================================================
    //  낚시 루프
    // =====================================================================

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val t0 = SystemClock.uptimeMillis()
            try {
                tick(t0)
            } catch (t: Throwable) {
                lastErr = t.toString()
            }
            val dt = SystemClock.uptimeMillis() - t0
            avgTickMs = avgTickMs * 0.9f + dt * 0.1f
            bg?.postDelayed(this, max(1L, TICK_MS - dt))
        }
    }

    private fun go(next: St) {
        st = next
        stAt = SystemClock.uptimeMillis()
        castStart = 0L
        seen = 0
        if (next == St.FIGHT) {
            lastSeen = stAt
            prevT = 0L
            fishVel = 0f
            pillVel = 0f
        }
    }

    private fun tick(now: Long) {
        if (now - lastEnsure > 1000) {
            lastEnsure = now
            ensureCapture()
        }
        when (st) {
            St.IDLE -> {}

            St.CAST -> {
                if (!holding && castStart == 0L) {
                    castStart = now
                    castFor = (castMs + Random.nextInt(0, 120)).toLong()
                    hold(true)
                } else if (holding && now - castStart >= castFor) {
                    hold(false)
                    go(St.WAIT)
                }
            }

            St.WAIT -> {
                val s = look()
                if (gotFrame) {
                    if (s != null) seen++ else seen = 0
                    if (seen >= 3) go(St.FIGHT)
                }
                if (now - stAt > 15_000) go(St.CAST)
            }

            St.FIGHT -> fight(now)

            St.DONE -> {
                if (now - stAt > 1500) go(St.CAST)
            }
        }
        pushStatus(now)
    }

    private fun fight(now: Long) {
        val s = look()
        if (!gotFrame) return

        if (s == null) {
            if (now - lastSeen > 900) {
                hold(false)
                fishCount++
                go(St.DONE)
            }
            return
        }
        lastSeen = now

        if (prevT != 0L) {
            val dt = (now - prevT).coerceIn(1L, 200L).toFloat()
            fishVel = fishVel * 0.6f + ((s.fishX - prevFish) / dt) * 0.4f
            pillVel = pillVel * 0.6f + ((s.pillCenter - prevPill) / dt) * 0.4f
        }
        prevT = now
        prevFish = s.fishX
        prevPill = s.pillCenter

        // 캡처~제스처까지의 지연만큼 앞을 내다본다.
        val lead = avgTickMs + 60f
        val target = (s.fishX + fishVel * lead)
            .coerceIn(s.trackL.toFloat(), s.trackR.toFloat())
        val u = target - (s.pillCenter + pillVel * lead * 0.5f)
        ctrlErr = u

        val db = max(3f, s.pillWidth * 0.08f)
        val wantRight = when {
            u > db -> true
            u < -db -> false
            else -> holding != invert
        }
        hold(if (invert) !wantRight else wantRight)
    }

    private fun hold(on: Boolean) {
        if (on == holding) return
        holding = on
        TouchService.inst?.setHold(on, pressX, pressY)
    }

    private fun startBot() {
        when {
            roi == null -> return toast("먼저 [영역 선택]으로 낚시 바 영역을 지정하세요")
            pressX < 0f -> return toast("먼저 [누르는 위치]를 지정하세요")
            TouchService.inst == null -> return toast("접근성 서비스가 꺼져 있습니다")
        }
        try {
            ensureCapture()
        } catch (t: Throwable) {
            return toast("캡처 오류: $t")
        }
        lastErr = ""
        frames = 0
        running = true
        go(St.CAST)
        bg?.post(loop)
        startBtn?.text = "정지"
        panel?.visibility = View.GONE   // 패널이 캡처 화면에 찍히지 않도록 숨긴다
    }

    private fun stopBot() {
        running = false
        hold(false)
        st = St.IDLE
        startBtn?.text = "시작"
    }

    private fun toast(msg: String) {
        ui.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun pushStatus(now: Long) {
        if (now - lastPush < 200) return
        lastPush = now
        val b = lastBar
        val text = buildString {
            append("상태 ").append(st).append("  낚음 ").append(fishCount).append('\n')
            append("프레임 ").append(frames).append("  루프 ").append(avgTickMs.toInt()).append("ms\n")
            if (b != null) {
                append("알약 ").append(b.pillLeft).append('-').append(b.pillRight)
                append("  물고기 ").append(b.fishX).append('\n')
                append("오차 ").append(ctrlErr.toInt())
            } else {
                append("바 감지 안 됨")
            }
            if (lastErr.isNotEmpty()) append('\n').append(lastErr)
        }
        ui.post { statusTv?.text = text }
    }

    // =====================================================================
    //  오버레이 UI
    // =====================================================================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { onClick() }
    }

    private fun row(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach {
            addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun overlayParams(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        flags,
        PixelFormat.TRANSLUCENT,
    ).apply {
        if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun showPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(0xE6202833.toInt())
                cornerRadius = dp(14).toFloat()
            }
        }

        val lp = overlayParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = dp(12)
            y = dp(12)
        }
        panelLp = lp

        // 제목 줄(드래그 핸들)
        val title = TextView(this).apply {
            text = "Fish Macro  ⠿ 드래그"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        title.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    downX = e.rawX; downY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - downX).toInt()
                    lp.y = startY + (e.rawY - downY).toInt()
                    wm.updateViewLayout(root, lp)
                }
            }
            true
        }
        root.addView(title)

        statusTv = TextView(this).apply {
            text = "대기 중"
            setTextColor(0xFFB8C4D0.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            minWidth = dp(210)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(statusTv)

        root.addView(row(
            btn("영역 선택") { pickRegion() },
            btn("누르는 위치") { pickPress() },
        ))

        startBtn = btn("시작") { if (running) stopBot() else startBot() }
        root.addView(row(
            startBtn!!,
            btn("UI 숨김") { panel?.visibility = View.GONE },
        ))

        castTv = TextView(this).apply {
            text = "캐스트 ${castMs}ms"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        root.addView(row(
            castTv!!,
            btn("−") { castMs = max(100, castMs - 100); castTv?.text = "캐스트 ${castMs}ms" },
            btn("+") { castMs = min(3000, castMs + 100); castTv?.text = "캐스트 ${castMs}ms" },
        ))

        invertBtn = btn("방향 반전: 꺼짐") {
            invert = !invert
            invertBtn?.text = if (invert) "방향 반전: 켜짐" else "방향 반전: 꺼짐"
        }
        root.addView(row(
            invertBtn!!,
            btn("종료") { stopSelf() },
        ))

        panel = root
        wm.addView(root, lp)
    }

    /** 화면을 어둡게 덮고 드래그로 낚시 바 영역을 고르게 한다. */
    private fun pickRegion() {
        removePicker()
        panel?.visibility = View.GONE
        val v = object : View(this) {
            var x0 = 0f; var y0 = 0f; var x1 = 0f; var y1 = 0f
            var drag = false
            val dim = Paint().apply { color = 0x66000000 }
            val box = Paint().apply {
                color = Color.CYAN; style = Paint.Style.STROKE; strokeWidth = 4f
            }
            val tx = Paint().apply { color = Color.WHITE; textSize = 44f }
            val loc = IntArray(2)

            override fun onDraw(c: Canvas) {
                c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
                c.drawText("낚시 바 전체를 감싸도록 드래그하세요", 40f, 100f, tx)
                if (drag) c.drawRect(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1), box)
            }

            override fun onTouchEvent(e: MotionEvent): Boolean {
                getLocationOnScreen(loc)
                val x = e.x + loc[0]
                val y = e.y + loc[1]
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { x0 = x; y0 = y; x1 = x; y1 = y; drag = true }
                    MotionEvent.ACTION_MOVE -> { x1 = x; y1 = y }
                    MotionEvent.ACTION_UP -> {
                        val r = Rect(
                            min(x0, x1).toInt(), min(y0, y1).toInt(),
                            max(x0, x1).toInt(), max(y0, y1).toInt(),
                        )
                        if (r.width() >= 40 && r.height() >= 6) {
                            roi = r
                            toast("영역 저장: ${r.width()}x${r.height()}")
                        } else {
                            toast("영역이 너무 작습니다")
                        }
                        ui.post { removePicker(); panel?.visibility = View.VISIBLE }
                    }
                }
                invalidate()
                return true
            }
        }
        addPicker(v)
    }

    /** 한 번 탭한 위치를 "누르는 위치"로 저장한다. (버튼이 없는 빈 바다 쪽 영역) */
    private fun pickPress() {
        removePicker()
        panel?.visibility = View.GONE
        val v = object : View(this) {
            val dim = Paint().apply { color = 0x66000000 }
            val tx = Paint().apply { color = Color.WHITE; textSize = 44f }
            val loc = IntArray(2)
            override fun onDraw(c: Canvas) {
                c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
                c.drawText("누를 위치(빈 영역)를 한 번 탭하세요", 40f, 100f, tx)
            }

            override fun onTouchEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    getLocationOnScreen(loc)
                    pressX = e.x + loc[0]
                    pressY = e.y + loc[1]
                    toast("누르는 위치 저장: ${pressX.toInt()}, ${pressY.toInt()}")
                    ui.post { removePicker(); panel?.visibility = View.VISIBLE }
                }
                return true
            }
        }
        addPicker(v)
    }

    private fun addPicker(v: View) {
        val lp = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        picker = v
        wm.addView(v, lp)
    }

    private fun removePicker() {
        picker?.let { runCatching { wm.removeView(it) } }
        picker = null
    }
}
