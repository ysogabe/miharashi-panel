package io.github.ysogabe.miharashi.panel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import java.util.TimeZone

/**
 * 操作盤の描画とタップの判定(設計書 §5.4)。View と Canvas だけで描く。
 * 状態は持たず、`state` が変わるたびに描き直す。
 */
@SuppressLint("ViewConstructor")
class PanelView(
    context: Context,
    /** ボタンが押された。キーかモニターの切り替えを送り、結果(成功なら null)を `done` で返す */
    private val onAction: (action: Action, done: (String?) -> Unit) -> Unit,
    private val onSettings: () -> Unit,
    /** 通常は実時計。オフライン描画ではフレームごとの固定時刻を渡す。 */
    private val monotonicMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val epochMs: () -> Long = { System.currentTimeMillis() },
) : View(context) {

    /** 照度による色補正。時計表示中も即座に描き直す。 */
    var contrastStrength = 0f
        set(value) {
            val next = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
            if (field == next) return
            field = next
            invalidate()
        }

    private fun contrastColor(base: Int, target: Int): Int {
        fun channel(a: Int, b: Int) = (a + (b - a) * contrastStrength).toInt()
        return Color.rgb(channel(Color.red(base), Color.red(target)),
            channel(Color.green(base), Color.green(target)), channel(Color.blue(base), Color.blue(target)))
    }

    /** 枠も強度ゼロから徐々に濃くし、照度境界で不透明な線が突然現れるのを防ぐ。 */
    private fun contrastOutline(color: Int): Int = Color.argb(
        (Color.alpha(color) * contrastStrength).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    // 待機時計のあいだは操作盤が見えないので、状態が変わるたびには描き直さない(復帰時は updateSleep が描き直す)
    var state = PanelState()
        set(value) {
            field = value
            if (!sleeping) invalidate()
        }

    /** 設定(ホストとトークン)が入っているか */
    var configured = false
        set(value) {
            field = value
            if (!sleeping) invalidate()
        }

    var wifi = false
        set(value) {
            field = value
            if (!sleeping) invalidate()
        }

    /**
     * だいだいの未読件数(R17)。0 なら何も描かない。待機時計のあいだは描かない(時計の描画だけ)。
     * 負の値は 0 として扱う
     */
    var daidaiUnread = 0
        set(value) {
            val next = value.coerceAtLeast(0)
            if (field == next) return
            field = next
            if (!sleeping) invalidate()
        }

    /** 待機時計に入った・操作盤に戻ったときに呼ぶ(Activity がバックライトを絞る・戻す) */
    var onSleepChanged: (Boolean) -> Unit = {}

    /** 触らずにこの時間が過ぎたら待機時計にする。0 なら出さない。設定するとその時点から数え直す */
    var sleepTimeoutMs = 0L
        set(value) {
            field = value
            idle = IdleTimer(value, monotonicMs())
            updateSleep()
        }

    private var idle = IdleTimer(0, monotonicMs())

    /** 待機時計を出している */
    private var sleeping = false

    /** 待機時計から戻るのに使った指が離れるまで、その操作をボタンに渡さない */
    private var swallowing = false

    /**
     * 待機時計から戻るのに使った指の操作の最中か(`swallowing` の読み取り専用の公開版)。
     * `PagerLayout` は、これが true の間は横ドラッグを奪わない(時計を消した指でページが動かないように)。
     * DOWN で `updateSleep()` してから立てるので、時計の満了直後で未描画の場合も同じ経路で守られる
     */
    val gestureSwallowed: Boolean get() = swallowing

    /**
     * true の間は無操作の判定を保留する(B の表示中)。時計に入らず、`onSleepChanged(true)` も起きない。
     * 時計を出していたら、保留を始めた時点で操作盤に戻す。
     * 保留を外すときは、先に無操作の時刻を「触れた扱い」にしてから外す(A に戻った瞬間に時計が一瞬出ないように)
     */
    var idleSuspended = false
        set(value) {
            if (field == value) return
            if (!value) idle.touch(monotonicMs())
            field = value
            updateSleep()
        }

    /** Activity が前面にいるか。背面のあいだは描画の更新もアニメーションの予約もしない */
    private var foregroundActive = true

    private val flipClock = FlipClockModel()
    private var clockLayout = ClockLayout(PanelLayout.BASE_W, PanelLayout.BASE_H)

    private var layout = PanelLayout(PanelLayout.BASE_W, PanelLayout.BASE_H)
    private var pressed: String? = null

    /** ボタンごとの、失敗表示を消す時刻(elapsedRealtime) */
    private val failedUntil = mutableMapOf<String, Long>()
    private var lastError: String? = null

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    private val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val rect = RectF()
    private val textBounds = Rect()
    private val path = Path()

    /** 操作盤の秒ごとの更新と、待機時計の低頻度の更新(動き・濃淡・分の境目)。次の予約は `scheduleTick` */
    private val ticker = object : Runnable {
        override fun run() {
            updateSleep()
            invalidate()
            scheduleTick()
        }
    }

    /** フリップ中だけ、次の画面の更新に合わせて描き直す。`onDraw` がフリップ中なら予約し、終われば `ticker` の低頻度の更新だけになる */
    private val flipFrame = Runnable { if (running() && sleeping) invalidate() }

    private fun running() = foregroundActive && isAttachedToWindow

    private fun scheduleTick() {
        removeCallbacks(ticker)
        if (!running()) return
        val delay = if (sleeping) ClockSchedule.idleDelayMs(epochMs(), tzOffsetMs()) else 1_000L
        postDelayed(ticker, delay)
    }

    private fun stopUpdates() {
        removeCallbacks(ticker)
        removeCallbacks(flipFrame)
    }

    private fun tzOffsetMs(at: Long = epochMs()) = TimeZone.getDefault().getOffset(at).toLong()

    /** 時計の状態を今の時刻に合わせる。フリップ中なら true */
    private fun syncClock(mono: Long): Boolean {
        val epoch = epochMs()
        flipClock.update(epoch, tzOffsetMs(epoch), mono)
        return flipClock.isFlipping(mono)
    }

    private fun updateSleep() {
        val s = !idleSuspended && idle.isSleeping(monotonicMs())
        if (s == sleeping) return
        sleeping = s
        pressed = null
        // 待機に入った直後・操作盤へ戻った直後は、時刻を直接出す(連続フリップにしない)
        flipClock.reset()
        removeCallbacks(flipFrame)
        invalidate()
        onSleepChanged(s)
        scheduleTick()
    }

    /** 触ったのと同じに扱い、待機時計を出していれば操作盤に戻す(Activity に戻ったときなど) */
    fun wake() {
        idle.touch(monotonicMs())
        updateSleep()
    }

    /**
     * Activity が前面か。onResume で true、onPause で false。
     * true は前面への復帰: 操作盤に戻して無操作時間を数え直し、時計は現在時刻から出し直す。
     * false は背面: 描画の更新とフリップの予約をすべて止める
     */
    fun setForegroundActive(active: Boolean) {
        foregroundActive = active
        pressed = null
        swallowing = false
        flipClock.reset()
        if (!active) {
            stopUpdates()
            return
        }
        idle.touch(monotonicMs())
        updateSleep()
        invalidate()
        scheduleTick()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        flipClock.reset()
        scheduleTick()
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layout = PanelLayout(w.toFloat(), h.toFloat())
        clockLayout = ClockLayout(w.toFloat(), h.toFloat())
    }

    private fun dp(v: Float) = v * layout.scale

    private fun roundRect(c: Canvas, b: Box, color: Int, radius: Float = 14f) {
        fill.color = color
        rect.set(b.left, b.top, b.right, b.bottom)
        c.drawRoundRect(rect, dp(radius), dp(radius), fill)
    }

    /** 角の丸い枠を、線の太さ `width` で `b` の内側に描く */
    private fun strokeRoundRect(c: Canvas, b: Box, color: Int, width: Float, radius: Float = 14f) {
        stroke.color = color
        stroke.strokeWidth = dp(width)
        val half = dp(width) / 2
        rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half)
        c.drawRoundRect(rect, dp(radius) - half, dp(radius) - half, stroke)
    }

    private fun label(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, p: Paint = text, align: Paint.Align = Paint.Align.LEFT) {
        p.textSize = dp(size)
        p.color = color
        p.textAlign = align
        c.drawText(s, x, y, p)
    }

    override fun onDraw(c: Canvas) {
        val now = monotonicMs()
        if (sleeping) {
            drawFlipClock(c, now)
            return
        }
        val fresh = state.freshness(now)
        val status = state.status
        c.drawColor(BG)

        // ヘッダー: 名前、ホスト、API と WIFI の点灯、時刻
        val h = layout.header
        roundRect(c, h, PANEL, 0f)
        val baseY = h.centerY + dp(8f)
        label(c, "MIHARASHI", h.left + dp(20f), baseY, 22f, ACCENT, bold)
        label(c, status?.host ?: "-", h.left + dp(190f), baseY, 18f, MUTED)
        val apiColor = when (fresh) {
            Freshness.FRESH -> OK
            Freshness.STALE -> WARN
            Freshness.OFFLINE -> NG
        }
        val apiLabel = when (fresh) {
            Freshness.FRESH -> "API"
            Freshness.STALE -> "STALE"
            Freshness.OFFLINE -> "OFFLINE"
        }
        dot(c, h.left + dp(470f), h.centerY, apiColor)
        label(c, apiLabel, h.left + dp(484f), baseY, 18f, FG, bold)
        dot(c, h.left + dp(610f), h.centerY, if (wifi) OK else NG)
        label(c, "WIFI", h.left + dp(624f), baseY, 18f, FG, bold)
        label(c, ClockMath.format(ClockMath.minuteOfDay(epochMs(), tzOffsetMs())), h.right - dp(20f), baseY, 26f, FG, bold, Paint.Align.RIGHT)
        if (daidaiUnread > 0) drawDaidaiChip(c)

        // 左のレール: キオスクのモニターの状態と 消灯 / 点灯 / 自動、いちばん下に設定。
        // 現在の画面は中央に大きく出すので、画面一覧は置かない(直接遷移ができるまで)
        drawMonitor(c, status?.display, fresh == Freshness.OFFLINE)
        layout.displayKeys.forEach { drawButton(c, it, now) }
        drawButton(c, layout.settings, now)

        // 中央: 現在の画面
        val ctr = layout.center
        val dim = fresh == Freshness.OFFLINE
        when {
            !configured -> {
                label(c, "未設定", ctr.left + dp(24f), ctr.top + dp(64f), 40f, FG, bold)
                label(c, "左下の「設定」でキオスクの URL とトークンを入れる", ctr.left + dp(24f), ctr.top + dp(100f), 18f, MUTED)
            }
            status == null -> {
                label(c, "接続中…", ctr.left + dp(24f), ctr.top + dp(64f), 40f, MUTED, bold)
            }
            status.menu != null -> drawMenu(c, status, status.menu, dim, now)
            else -> drawScreenCard(c, status, now, dim)
        }
        // エラーは 1 行だけ。送信の失敗を優先する
        val err = lastError?.let { "送信できない: $it" }
            ?: state.lastError?.takeIf { fresh != Freshness.FRESH || status == null }
        // メニュー中は一覧の下(キーのボタンとのあいだ)に、カードがあればその中の、画面の詳細と巡回の帯のあいだに出す
        val (errX, errY) = when {
            status?.menu != null -> ctr.left + dp(24f) to layout.menuArea.bottom + dp(18f)
            status != null && configured -> layout.screenCard.left + dp(24f) to ctr.top + dp(128f)
            else -> ctr.left + dp(24f) to ctr.top + dp(128f)
        }
        if (err != null) {
            label(c, err, errX, errY, 16f, NG)
        } else if (configured && status?.menu == null) {
            // エラーと同じ行。エラーのあいだは譲る
            status?.llm?.let { drawLlm(c, it.summary(), errY, dim) }
        }

        layout.mainKeys.forEach { drawButton(c, it, now) }
        layout.sideKeys.forEach { drawButton(c, it, now) }
    }

    /** ヘッダーの小さな未読チップ「だいだい N」(N は 9 を超えたら 9+)。色は照度によるコントラストに従う */
    private fun drawDaidaiChip(c: Canvas) {
        val b = layout.daidaiChip
        roundRect(c, b, contrastColor(ACCENT_DIM, Color.BLACK), radius = 14f)
        val shown = if (daidaiUnread > 9) "9+" else daidaiUnread.toString()
        bold.textSize = dp(15f)
        val textW = bold.measureText("だいだい $shown")
        // 文字が箱より広い端末のフォントでも、箱の中に収める
        val size = if (textW > b.width - dp(16f)) 15f * (b.width - dp(16f)) / textW else 15f
        label(c, "だいだい $shown", b.centerX, b.centerY + dp(size * 0.35f), size, contrastColor(ACCENT, Color.WHITE), bold, Paint.Align.CENTER)
    }

    /**
     * 待機時計。黒い背景に、暗いカードとグレーの数字。変わった桁だけ上半分が倒れて下半分が落ちる。
     * 時計全体と濃淡は単調な時計からゆっくり変える。フリップ中だけ次のフレームを予約する
     */
    private fun drawFlipClock(c: Canvas, now: Long) {
        val flipping = syncClock(now)
        c.drawColor(CLOCK_BG)
        val k = clockLayout
        val tone = ClockDrift.tone(now).let { it + (1f - it) * contrastStrength }
        val ox = k.originX + ClockDrift.dx(k, now)
        val oy = k.originY + ClockDrift.dy(k, now)
        val radius = k.cardW * 0.05f
        val digitSize = k.cardH * 0.86f
        bold.textSize = digitSize
        bold.textAlign = Paint.Align.CENTER
        bold.getTextBounds("8", 0, 1, textBounds)
        val baselineOffset = -(textBounds.top + textBounds.bottom) / 2f
        for (i in 0 until 4) {
            val v = flipClock.view(i, now)
            val left = ox + k.cardLeft(i)
            val card = Box(left, oy, left + k.cardW, oy + k.cardH)
            val p = v.progress
            if (p == null) {
                clockHalf(c, card, v.to, true, 1f, 0, tone, radius, baselineOffset)
                clockHalf(c, card, v.to, false, 1f, 0, tone, radius, baselineOffset)
            } else {
                // 奥に新しい上半分と古い下半分。その手前を、倒れていく古い上半分と、落ちてくる新しい下半分が覆う
                val f = FlipCurve.frame(p)
                clockHalf(c, card, v.to, true, 1f, 0, tone, radius, baselineOffset)
                clockHalf(c, card, v.from, false, 1f, 0, tone, radius, baselineOffset)
                if (f.top > 0f) clockHalf(c, card, v.from, true, f.top, ((1f - f.top) * 150).toInt(), tone, radius, baselineOffset)
                if (f.bottom > 0f) clockHalf(c, card, v.to, false, f.bottom, ((1f - f.bottom) * 150).toInt(), tone, radius, baselineOffset)
            }
            // 継ぎ目
            fill.color = shade(CLOCK_SEAM, tone)
            val half = maxOf(1f, k.cardH * 0.006f)
            c.drawRect(card.left, card.centerY - half, card.right, card.centerY + half, fill)
        }
        // コロン(点滅させない)
        fill.color = shade(CLOCK_COLON, tone)
        val dot = k.cardW * 0.08f
        val cx = ox + k.colonX
        for (fy in floatArrayOf(0.36f, 0.64f)) {
            rect.set(cx - dot, oy + k.cardH * fy - dot, cx + dot, oy + k.cardH * fy + dot)
            c.drawRoundRect(rect, dot * 0.25f, dot * 0.25f, fill)
        }
        if (flipping && running()) {
            removeCallbacks(flipFrame)
            postOnAnimation(flipFrame)
        }
    }

    /**
     * カードの上半分(`top`)か下半分を描く。継ぎ目を軸に高さを `scaleY`(0〜1)に縮め、`shadeAlpha`(0〜255)の影を重ねる。
     * 数字はカード全体の中央に置いて、半分の範囲だけ切り出す
     */
    private fun clockHalf(c: Canvas, card: Box, digit: Int, top: Boolean, scaleY: Float, shadeAlpha: Int, tone: Float, radius: Float, baselineOffset: Float) {
        c.save()
        if (scaleY != 1f) c.scale(1f, scaleY, card.centerX, card.centerY)
        if (top) c.clipRect(card.left, card.top, card.right, card.centerY) else c.clipRect(card.left, card.centerY, card.right, card.bottom)
        fill.color = shade(if (top) CLOCK_CARD_TOP else CLOCK_CARD_BOTTOM, tone)
        rect.set(card.left, card.top, card.right, card.bottom)
        c.drawRoundRect(rect, radius, radius, fill)
        bold.color = shade(CLOCK_DIGIT, tone)
        c.drawText(digit.toString(), card.centerX, card.centerY + baselineOffset, bold)
        if (shadeAlpha > 0) {
            fill.color = Color.argb(shadeAlpha, 0, 0, 0)
            c.drawRect(card.left, card.top, card.right, card.bottom, fill)
        }
        c.restore()
    }

    /** 色の明るさに `tone` を掛ける */
    private fun shade(color: Int, tone: Float) =
        Color.rgb((Color.red(color) * tone).toInt(), (Color.green(color) * tone).toInt(), (Color.blue(color) * tone).toInt())

    /** キオスクのモニターの状態。点灯中・消灯中と、手動オーバーライドの今の値 */
    private fun drawMonitor(c: Canvas, d: DisplayInfo?, dim: Boolean) {
        val row = layout.monitorStatus
        label(c, "モニター", row.left + dp(8f), row.top + dp(20f), 16f, MUTED)
        val (state, color) = when {
            !configured || d == null -> "-" to MUTED
            d.on -> "点灯中" to if (dim) MUTED else OK
            else -> "消灯中" to if (dim) MUTED else WARN
        }
        dot(c, row.left + dp(14f), row.top + dp(43f), color)
        label(c, state, row.left + dp(28f), row.top + dp(50f), 20f, if (dim) MUTED else FG, bold)
        val mode = when (d?.mode) {
            "auto" -> "自動"
            "force_on" -> "常に点灯"
            "force_off" -> "常に消灯"
            else -> null
        }
        mode?.let { label(c, it, row.left + dp(28f), row.top + dp(72f), 16f, MUTED) }
    }

    /**
     * 現在の画面のカード。上に画面の名前と詳細、下の帯にキオスクの自動巡回(巡回が無効なキオスクでは帯を出さない)。
     * キオスクが巡回を止められると言っていれば(miharashi #57)、カード全体を押せるボタンにして枠を付け、
     * 帯の右に押すと何が起きるか(固定 / 再開)を出す。固定中は青い面と枠、右上に「固定」の札
     */
    private fun drawScreenCard(c: Canvas, status: KioskStatus, now: Long, dim: Boolean) {
        val card = layout.screenCard
        val r = status.rotation
        val fixed = r?.state == RotationState.OFF
        val tappable = rotationTappable()
        val bg = when {
            tappable && (failedUntil[ROTATION_ID] ?: 0) > now -> NG_DIM
            tappable && pressed == ROTATION_ID -> ACCENT
            fixed -> ACCENT_DIM
            else -> PANEL
        }
        roundRect(c, card, bg)
        val edge = if (fixed) (if (dim) MUTED else ACCENT) else KEY
        if (fixed) strokeRoundRect(c, card, edge, 3f) else if (tappable) strokeRoundRect(c, card, edge, 2f)

        val badgeW = dp(88f)
        if (fixed) {
            val badge = Box(card.right - dp(16f) - badgeW, card.top + dp(16f), card.right - dp(16f), card.top + dp(52f))
            // 押しているあいだはカードが青くなるので、札は暗い青にして消えないようにする
            val badgeColor = when {
                dim -> MUTED
                tappable && pressed == ROTATION_ID -> ACCENT_DIM
                else -> ACCENT
            }
            roundRect(c, badge, badgeColor, 18f)
            label(c, "固定", badge.centerX, badge.centerY + dp(7f), 20f, if (badgeColor == ACCENT_DIM) FG else BG, bold, Paint.Align.CENTER)
        }
        val cur = status.currentScreen
        val idx = status.current?.let { "%02d ".format(it + 1) } ?: ""
        val title = idx + (cur?.title ?: "-")
        // 長い画面の名前は、札に重ならないように縮める
        val titleW = card.width - dp(48f) - if (fixed) badgeW + dp(8f) else 0f
        label(c, title, card.left + dp(24f), card.top + dp(56f), fitSize(title, titleW, 40f, 24f), if (dim) MUTED else FG, bold)
        val detail = buildList {
            status.page?.let { add(it) }
            if (cur?.id == "photo") status.photo?.let { (p, t) -> add("写真 $p / $t") }
            add(if (status.feedOnline) "feed online" else "feed retrying")
        }.joinToString("   ")
        label(c, detail, card.left + dp(24f), card.top + dp(92f), 20f, MUTED)
        r?.let { drawRotation(c, it, now, dim, tappable, edge) }
    }

    /** カードの中の、詳細と巡回の帯のあいだに、ローカル LLM の要約を 1 行(miharashi #55)。見るだけで、押せない */
    private fun drawLlm(c: Canvas, s: LlmSummary, y: Float, dim: Boolean) {
        val card = layout.screenCard
        val color = when (s.tone) {
            LlmTone.OK -> OK
            LlmTone.IDLE -> ACCENT
            LlmTone.WARN -> WARN
        }
        dot(c, card.left + dp(30f), y - dp(6f), if (dim) MUTED else color)
        val width = card.width - dp(44f) - dp(20f)
        val size = fitSize(s.text, width, 18f)
        label(c, ellipsize(s.text, width, size), card.left + dp(44f), y, size, if (dim) MUTED else FG, bold)
    }

    /** `s` が太字の `size` で `maxWidth` に収まらなければ、後ろを「…」にする */
    private fun ellipsize(s: String, maxWidth: Float, size: Float): String {
        bold.textSize = dp(size)
        if (bold.measureText(s) <= maxWidth) return s
        var end = 0
        while (end < s.length) {
            val next = Graphemes.next(s, end)
            if (bold.measureText(s.substring(0, next) + "…") > maxWidth) break
            end = next
        }
        return s.substring(0, end).trimEnd() + "…"
    }

    /**
     * カードの下の帯に、キオスクの自動巡回。止まっていれば、戻るまでの残りを毎秒数え下げる。
     * 押せるなら、右に押すと何が起きるかを出す
     */
    private fun drawRotation(c: Canvas, r: RotationInfo, now: Long, dim: Boolean, tappable: Boolean, edge: Int) {
        val band = layout.rotationBand
        fill.color = edge
        c.drawRect(band.left + dp(16f), band.top, band.right - dp(16f), band.top + dp(1f), fill)
        val y = band.centerY + dp(7f)
        val (s, color) = when (r.state) {
            RotationState.PAUSED -> {
                // キオスクもパネルも切り上げるので、0 になってから戻るまで 1 秒ほどかかる
                val left = when (val secs = state.rotationResumeInS(now)) {
                    null -> ""
                    0L -> "  まもなく再開"
                    else -> "  あと ${formatMinSec(secs)} で再開"
                }
                "巡回停止中$left" to WARN
            }
            // OFFLINE で薄くしたとき(MUTED)と見分けられる色にする
            RotationState.OFF -> "この画面で固定中" to ACCENT
            RotationState.ON -> "自動巡回中" to OK
        }
        dot(c, band.left + dp(30f), y - dp(7f), if (dim) MUTED else color)
        label(c, s, band.left + dp(44f), y, 20f, if (dim) MUTED else FG, bold)
        if (tappable) {
            val (hint, hintColor) = when (r.state) {
                RotationState.ON -> "タップで この画面に固定" to MUTED
                // 残りの秒数で横に長くなるので短く
                RotationState.PAUSED -> "タップで 固定" to MUTED
                RotationState.OFF -> "タップで 巡回を再開" to ACCENT
            }
            label(c, hint, band.right - dp(20f), y, 18f, if (dim) MUTED else hintColor, text, Paint.Align.RIGHT)
        }
    }

    /** 現在の画面のカードが出ていて、巡回の固定・再開に押せるか(キオスクが `/api/v1/rotation` を受け付ける。メニュー中はカードを出さない) */
    private fun rotationTappable(): Boolean {
        val s = state.status ?: return false
        return configured && s.menu == null && s.rotation?.control == true
    }

    /** (x, y) が押せる現在の画面のカードの上か */
    private fun hitRotation(x: Float, y: Float): Boolean = rotationTappable() && layout.screenCard.contains(x, y)

    /**
     * キオスクのメニュー(miharashi #49)。画面の一覧を出し、選んでいる行を強調する。表示中の画面には「表示中」。
     * 行をタップすると、その画面へ移る(`/api/v1/screen`。キオスクはメニューも閉じる)
     */
    private fun drawMenu(c: Canvas, status: KioskStatus, selected: Int, dim: Boolean, now: Long) {
        for ((i, row) in layout.menuRows(status.screens.size, selected)) {
            val id = menuRowId(i)
            val failed = (failedUntil[id] ?: 0) > now
            val bg = when {
                failed -> NG_DIM
                id == pressed -> ACCENT
                i == selected -> ACCENT_DIM
                else -> PANEL
            }
            roundRect(c, row, bg, 10f)
            if (i == selected || failed)
                strokeRoundRect(c, row, contrastOutline(if (failed) NG else if (dim) MUTED else ACCENT), 2f)
            if (i == selected) {
                fill.color = if (dim) MUTED else ACCENT
                rect.set(row.left, row.top, row.left + dp(6f), row.bottom)
                c.drawRoundRect(rect, dp(3f), dp(3f), fill)
            }
            val y = row.centerY + dp(7f)
            val color = if (dim) MUTED else FG
            label(c, "%02d".format(i + 1), row.left + dp(18f), y, 18f, MUTED, bold)
            label(c, status.screens[i].title, row.left + dp(56f), y, 20f, color, bold)
            if (i == status.current) label(c, "表示中", row.right - dp(14f), y, 16f, MUTED, text, Paint.Align.RIGHT)
        }
    }

    private fun menuRowId(i: Int) = "menu:$i"

    /** メニューが開いていれば、(x, y) にある行の画面の添字 */
    private fun hitMenu(x: Float, y: Float): Int? {
        val s = state.status ?: return null
        val selected = s.menu ?: return null
        return layout.menuRows(s.screens.size, selected).firstOrNull { it.second.contains(x, y) }?.first
    }

    /**
     * ボタンに出すラベル。キーはキオスクが返す今の意味(miharashi #51)。押しても何もしないキーは null。
     * 古いキオスク(keys を返さない)とキー以外のボタンは、決まったラベル
     */
    private fun labelOf(b: Button): String? {
        val name = (b.action as? Action.Key)?.name ?: return b.label
        val keys = state.status?.keys ?: return b.label
        return keys[name]
    }

    /** 押せるか。キーはキオスクが意味を返しているときだけ。モニターのボタンはキオスクが切り替えられると言っているときだけ */
    private fun usable(b: Button): Boolean = when (b.action) {
        Action.Settings -> true
        is Action.Key -> b.enabled && configured && labelOf(b) != null
        is Action.Display -> configured && state.status?.display?.control == true
        is Action.Screen -> configured
        is Action.Rotation -> rotationTappable()
    }

    private fun dot(c: Canvas, x: Float, y: Float, color: Int) {
        fill.color = color
        c.drawCircle(x, y, dp(6f), fill)
    }

    private fun drawButton(c: Canvas, b: Button, now: Long) {
        val usable = usable(b)
        val failed = (failedUntil[b.id] ?: 0) > now
        val selected = (b.action as? Action.Display)?.mode?.let { it == state.status?.display?.mode } == true
        val bg = when {
            failed -> NG_DIM
            b.id == pressed && usable -> ACCENT
            !usable -> PANEL
            selected -> ACCENT_DIM
            b.action == Action.Settings -> PANEL
            else -> KEY
        }
        roundRect(c, b.box, bg)
        if (usable)
            strokeRoundRect(c, b.box, contrastOutline(if (failed) NG else if (selected) ACCENT else MUTED), 1f + contrastStrength)
        val fg = if (usable) FG else DISABLED
        // 押しても何もしないキーは、汎用のラベルを灰色で出す
        val shown = labelOf(b) ?: b.label
        when {
            b.icon == null -> label(c, shown, b.box.centerX, b.box.centerY + dp(7f), 20f, fg, bold, Paint.Align.CENTER)
            // 縦長(前の画面・決定・次の画面): アイコンを中央に大きく、ラベルを下に
            b.box.height > dp(150f) -> {
                drawIcon(c, b.icon, b.box.centerX, b.box.centerY - dp(14f), dp(34f), fg)
                val size = fitSize(shown, b.box.width - dp(16f), 22f)
                label(c, shown, b.box.centerX, b.box.bottom - dp(22f), size, fg, bold, Paint.Align.CENTER)
            }
            // 横長(上・下・メニュー): アイコンを左に、ラベルを右に
            else -> {
                drawIcon(c, b.icon, b.box.left + dp(50f), b.box.centerY, dp(24f), fg)
                val size = fitSize(shown, b.box.right - b.box.left - dp(108f), 22f)
                label(c, shown, b.box.left + dp(96f), b.box.centerY + dp(8f), size, fg, bold)
            }
        }
    }
    /** `s` が `maxWidth` に収まる太字の大きさ(`size` から `min` まで縮める)。キオスクのラベルは全角 6 文字まで */
    private fun fitSize(s: String, maxWidth: Float, size: Float, min: Float = 14f): Float {
        var sp = size
        while (sp > min) {
            bold.textSize = dp(sp)
            if (bold.measureText(s) <= maxWidth) break
            sp -= 1f
        }
        return sp
    }


    /** アイコンを (cx, cy) を中心に、半径 r ほどの大きさで塗る */
    private fun drawIcon(c: Canvas, icon: Icon, cx: Float, cy: Float, r: Float, color: Int) {
        fill.color = color
        when (icon) {
            Icon.PREV -> triangle(c, cx - r, cy, cx + r * 0.7f, cy - r, cx + r * 0.7f, cy + r)
            Icon.NEXT -> triangle(c, cx + r, cy, cx - r * 0.7f, cy - r, cx - r * 0.7f, cy + r)
            Icon.UP -> triangle(c, cx, cy - r, cx - r, cy + r * 0.7f, cx + r, cy + r * 0.7f)
            Icon.DOWN -> triangle(c, cx, cy + r, cx - r, cy - r * 0.7f, cx + r, cy - r * 0.7f)
            Icon.SELECT -> c.drawCircle(cx, cy, r * 0.75f, fill)
            Icon.MENU -> {
                val h = r * 0.26f
                for (dy in listOf(-r * 0.7f, 0f, r * 0.7f)) {
                    rect.set(cx - r, cy + dy - h / 2, cx + r, cy + dy + h / 2)
                    c.drawRoundRect(rect, h / 2, h / 2, fill)
                }
            }
        }
    }

    private fun triangle(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        path.reset()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        path.close()
        c.drawPath(path, fill)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            // 待機時計の最初のタッチは操作盤に戻すだけ。ボタンは押さない(時間切れ直後で表示が遅れていても取りこぼさない)
            updateSleep()
            swallowing = sleeping
        }
        // 押している間も無操作にしない(長押しの最中に待機へ入らない)
        wake()
        if (swallowing) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = layout.hit(e.x, e.y)?.id
                    ?: hitMenu(e.x, e.y)?.let(::menuRowId)
                    ?: ROTATION_ID.takeIf { hitRotation(e.x, e.y) }
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val b = layout.hit(e.x, e.y)
                val row = hitMenu(e.x, e.y)
                val id = pressed
                pressed = null
                invalidate()
                when {
                    b != null && b.id == id -> tap(b)
                    row != null && menuRowId(row) == id -> tapMenu(row)
                    id == ROTATION_ID && hitRotation(e.x, e.y) -> tapRotation()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = null
                invalidate()
            }
        }
        return true
    }

    private fun tap(b: Button) {
        if (b.action == Action.Settings) {
            playSoundEffect(SoundEffectConstants.CLICK)
            onSettings()
            return
        }
        if (!usable(b)) return
        send(b.action, b.id)
    }

    /** メニューの行: その画面へ移る(キオスクはメニューも閉じる) */
    private fun tapMenu(i: Int) {
        val screen = state.status?.screens?.getOrNull(i) ?: return
        if (!configured) return
        send(Action.Screen(screen.id), menuRowId(i))
    }

    /** 現在の画面のカード: 固定中なら巡回を再開し、回っているか一時停止中なら今の画面で固定する(miharashi #57) */
    private fun tapRotation() {
        val r = state.status?.rotation ?: return
        send(Action.Rotation(if (r.state == RotationState.OFF) "on" else "off"), ROTATION_ID)
    }

    /** タップで即送る。204 で押下音と触覚。失敗したら `failId` の場所を赤く点滅させ、再送しない(設計書 §5.6) */
    private fun send(action: Action, failId: String) {
        onAction(action) { err ->
            if (err == null) {
                lastError = null
                playSoundEffect(SoundEffectConstants.CLICK)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            } else {
                lastError = err
                failedUntil[failId] = monotonicMs() + FAIL_FLASH_MS
                performHapticFeedback(HapticFeedbackConstants.REJECT)
            }
            invalidate()
        }
    }

    private val BG get() = contrastColor(BASE_BG, Color.BLACK)
    private val PANEL get() = contrastColor(BASE_PANEL, Color.rgb(10, 14, 20))
    private val KEY get() = contrastColor(BASE_KEY, Color.rgb(45, 60, 78))
    private val FG get() = contrastColor(BASE_FG, Color.WHITE)
    private val MUTED get() = contrastColor(BASE_MUTED, Color.rgb(200, 210, 220))
    private val CLOCK_BG get() = contrastColor(BASE_CLOCK_BG, Color.BLACK)
    private val CLOCK_CARD_TOP get() = contrastColor(BASE_CLOCK_CARD_TOP, Color.rgb(10, 12, 14))
    private val CLOCK_CARD_BOTTOM get() = contrastColor(BASE_CLOCK_CARD_BOTTOM, Color.rgb(14, 16, 18))
    private val CLOCK_DIGIT get() = contrastColor(BASE_CLOCK_DIGIT, Color.WHITE)
    private val CLOCK_COLON get() = contrastColor(BASE_CLOCK_COLON, Color.WHITE)

    companion object {
        const val FAIL_FLASH_MS = 800L
        private const val ROTATION_ID = "rotation"
        internal val BASE_BG = Color.rgb(8, 11, 16)
        internal val BASE_PANEL = Color.rgb(20, 26, 34)
        private val BASE_KEY = Color.rgb(32, 42, 56)
        internal val BASE_FG = Color.rgb(230, 236, 242)
        internal val BASE_MUTED = Color.rgb(132, 146, 162)
        internal val DISABLED = Color.rgb(70, 80, 92)
        internal val ACCENT = Color.rgb(79, 195, 247)
        private val ACCENT_DIM = Color.rgb(24, 64, 88)
        private val OK = Color.rgb(102, 220, 120)
        private val WARN = Color.rgb(255, 196, 64)
        private val NG = Color.rgb(255, 92, 92)
        private val NG_DIM = Color.rgb(120, 32, 32)

        // 待機時計(docs/IDLE_CLOCK.md の画面案)
        private val BASE_CLOCK_BG = Color.rgb(3, 4, 5)
        private val BASE_CLOCK_CARD_TOP = Color.rgb(24, 27, 30)
        private val BASE_CLOCK_CARD_BOTTOM = Color.rgb(28, 31, 34)
        private val CLOCK_SEAM = Color.rgb(5, 6, 7)
        private val BASE_CLOCK_DIGIT = Color.rgb(167, 171, 174)
        private val BASE_CLOCK_COLON = Color.rgb(116, 121, 125)
    }
}
