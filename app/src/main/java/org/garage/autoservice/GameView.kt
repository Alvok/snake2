package org.garage.autoservice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * «Автосервис: Очередь на подъёмник».
 * Снизу — только крупный разнесённый D-pad, адаптированный под экран.
 * Сверху — шестерёнка (настройки + свайпы), уровни, пауза и сброс прогресса.
 */
class GameView(context: Context) : View(context) {

    companion object {
        private const val GRID = 20
        private const val CELL = 30f
        private const val PANEL = 64f
        private const val FIELD = 600f
        private const val WIDTH = 600f
        private const val FIELD_BOTTOM = PANEL + FIELD

        private const val BASE_FPS = 7.0
        private const val SWIPE_STEP = 24f

        private const val POLICE_SCALE = 2f
        private const val POLICE_SPEED = 420f
        private const val POLICE_CENTER_Y = 165f
        private const val SIREN_TAIL_MS = 3000

        private const val MIN_CONTROLS = 200f
        private const val MAX_CONTROLS = 320f
    }

    private enum class State { START, PLAYING, GAME_OVER }
    private enum class Screen { NONE, SETTINGS, LEVELS, PAUSE }

    private data class Car(
        var x: Int, var y: Int,
        var dirX: Int, var dirY: Int,
        val color: Int,
        var prevX: Int = x, var prevY: Int = y,
        var prevDirX: Int = dirX, var prevDirY: Int = dirY
    )

    private data class Entry(val name: String, val score: Int)

    private data class Level(
        val name: String, val tag: String,
        val bg: Int, val grid: Int, val accent: Int, val wallBody: Int
    )

    private data class Btn(
        val id: String, val r: RectF,
        val label: String = "", val dx: Int = 0, val dy: Int = 0
    )

    private data class Spark(
        var x: Float, var y: Float,
        var vx: Float, var vy: Float,
        var life: Float, val maxLife: Float, val color: Int, val size: Float
    )

    // --- Палитра ремзоны ---
    private val panelBg = Color.rgb(26, 28, 32)
    private val panelBorder = Color.rgb(70, 75, 84)
    private val textWhite = Color.rgb(240, 242, 245)
    private val textYellow = Color.rgb(255, 204, 0)
    private val textRed = Color.rgb(235, 77, 75)
    private val textGray = Color.rgb(170, 176, 186)
    private val surface = Color.rgb(52, 56, 64)

    private val masterColor = Color.rgb(245, 195, 20)
    private val sirenBlue = Color.rgb(45, 140, 255)
    private val windshield = Color.rgb(30, 40, 52)
    private val headlight = Color.rgb(255, 250, 200)
    private val taillight = Color.rgb(220, 40, 40)
    private val wheelColor = Color.rgb(20, 22, 25)
    private val liftArm = Color.rgb(130, 138, 150)
    private val liftPad = Color.rgb(25, 25, 28)

    private val clientColors = intArrayOf(
        Color.rgb(220, 68, 55), Color.rgb(52, 132, 224), Color.rgb(232, 236, 241),
        Color.rgb(46, 175, 102), Color.rgb(155, 89, 182), Color.rgb(230, 126, 34),
        Color.rgb(26, 188, 156)
    )

    private val levels = listOf(
        Level("Гараж", "Свободная ремзона", Color.rgb(38, 41, 46), Color.rgb(48, 52, 58), Color.rgb(225, 75, 45), Color.rgb(58, 62, 70)),
        Level("Мойка", "Тоннели с проёмами", Color.rgb(24, 42, 54), Color.rgb(34, 58, 72), Color.rgb(40, 190, 220), Color.rgb(30, 56, 70)),
        Level("Парковка", "Столбы и разметка", Color.rgb(46, 42, 34), Color.rgb(62, 56, 44), Color.rgb(255, 190, 40), Color.rgb(66, 58, 42)),
        Level("Склад", "Ящики и стеллажи", Color.rgb(44, 34, 28), Color.rgb(60, 46, 36), Color.rgb(235, 130, 50), Color.rgb(66, 48, 36)),
        Level("Полигон", "Контур с воротами", Color.rgb(22, 24, 38), Color.rgb(34, 38, 60), Color.rgb(120, 110, 255), Color.rgb(34, 36, 58))
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrowPath = Path()
    private val boldTypeface = Typeface.create("sans-serif", Typeface.BOLD)
    private val normalTypeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val prefs = context.getSharedPreferences("autoservice", Context.MODE_PRIVATE)
    private val audio = GameAudio(context)
    private var highscore = prefs.getInt("highscore", 0)
    private val leaders = mutableListOf<Entry>()

    private var levelIndex = prefs.getInt("level", 0).coerceIn(0, levels.size - 1)
    private var walls = wallsFor(levelIndex)
    private val levelWallCounts = IntArray(levels.size) { wallsFor(it).size }

    private var wrap = prefs.getBoolean("wrap", false)
    private var swipesEnabled = prefs.getBoolean("swipes", true)
    private var smoothEnabled = prefs.getBoolean("smooth", true)

    // --- Партия ---
    private val cars = mutableListOf<Car>()
    private val sparks = mutableListOf<Spark>()
    private val turnBuffer = ArrayDeque<Pair<Int, Int>>()
    private var dirX = 1; private var dirY = 0
    private var liftX = 0; private var liftY = 0
    private var score = 0
    private var colorIdx = 2
    private var state = State.START
    private var screen = Screen.NONE
    private var paused = false

    private var policeCenterX = WIDTH + 60f
    private var policeStopped = false
    private var sirenStopAt = 0L
    private var overAtMs = 0L
    private var crashShake = 0f
    private var nameRequested = false
    private var resultReady = false
    private var lastAddedName: String? = null
    private var lastAddedScore = -1
    private var stepAccumulator = 0.0

    // --- Адаптивная геометрия ---
    private var controlHeight = 240f
    private var logicalHeight = FIELD_BOTTOM + controlHeight
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private val buttons = mutableListOf<Btn>()
    private val muteRect = RectF()
    private val gearRect = RectF()
    private val levelsRect = RectF()
    private val pauseRect = RectF()
    private val resetRect = RectF()

    // Меню паузы
    private val pausePanel = RectF(120f, 200f, 480f, 470f)
    private val pauseResume = RectF(160f, 268f, 440f, 326f)
    private val pauseRestart = RectF(160f, 340f, 440f, 398f)
    private val pauseClose = RectF(160f, 412f, 440f, 452f)

    // --- Ввод ---
    private var hasAnchor = false
    private var anchorX = 0f
    private var anchorY = 0f
    private var controlTouch = false
    private var pressedId: String? = null
    private var running = false
    private var lastFrameNanos = 0L

    var onNameRequested: ((score: Int) -> Unit)? = null

    private val menuPanel = RectF(50f, 104f, 550f, 612f)
    private val menuClose = RectF(90f, 548f, 510f, 596f)
    private val settingsRows = listOf(
        RectF(80f, 176f, 520f, 252f),
        RectF(80f, 264f, 520f, 340f),
        RectF(80f, 352f, 520f, 428f)
    )
    private val levelRows = List(5) { RectF(80f, 152f + it * 78f, 520f, 222f + it * 78f) }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dtMs = if (lastFrameNanos == 0L) 0.0
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000.0).coerceAtMost(100.0)
            lastFrameNanos = frameTimeNanos
            update(dtMs)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        loadLeaders()
        layoutTopButtons()
        layoutControls()
        resetGame()
        isFocusable = true
    }

    fun resume() {
        if (!running) {
            running = true; lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
        if (state == State.PLAYING && !paused && screen == Screen.NONE) audio.resumeMusic()
        else audio.startMusic()
    }

    fun pause() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        audio.pauseMusic()
        audio.stopSiren()
    }

    fun releaseAudio() {
        audio.release()
    }

    fun lastName(): String = prefs.getString("lastName", "") ?: ""

    fun submitName(raw: String) {
        val name = raw.trim().take(14).ifEmpty { "Аноним" }
        prefs.edit().putString("lastName", name).apply()
        leaders.add(Entry(name, score))
        leaders.sortByDescending { it.score }
        while (leaders.size > 8) leaders.removeAt(leaders.size - 1)
        saveLeaders()
        lastAddedName = name; lastAddedScore = score
        resultReady = true
    }

    private fun layoutTopButtons() {
        val y0 = 10f
        val y1 = 54f
        gearRect.set(WIDTH - 54f, y0, WIDTH - 10f, y1)
        levelsRect.set(WIDTH - 106f, y0, WIDTH - 62f, y1)
        pauseRect.set(106f, y0, 150f, y1)
        resetRect.set(54f, y0, 98f, y1)
        muteRect.set(10f, y0, 46f, y1)
    }

    /** Снизу только D-pad: кнопки крупные и разнесены, высота подстраивается под экран. */
    private fun layoutControls() {
        logicalHeight = FIELD_BOTTOM + controlHeight
        buttons.clear()

        val pad = 26f
        val gap = 16f
        val top = FIELD_BOTTOM + 18f
        val bottom = logicalHeight - 18f
        val usable = bottom - top

        val size = ((usable - 2f * gap) / 3f).coerceIn(54f, 104f)
        val midX = WIDTH / 2f

        buttons.add(Btn("up", RectF(midX - size / 2f, top, midX + size / 2f, top + size), dx = 0, dy = -1))
        buttons.add(Btn("left", RectF(midX - size - gap - size / 2f, top + size + gap, midX - size - gap + size / 2f, top + 2f * size + gap), dx = -1, dy = 0))
        buttons.add(Btn("right", RectF(midX + size + gap - size / 2f, top + size + gap, midX + size + gap + size / 2f, top + 2f * size + gap), dx = 1, dy = 0))
        buttons.add(Btn("down", RectF(midX - size / 2f, top + 2f * (size + gap), midX + size / 2f, top + 3f * size + 2f * gap), dx = 0, dy = 1))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return

        val widthScale = w / WIDTH
        val available = h / widthScale - FIELD_BOTTOM
        controlHeight = available.coerceIn(MIN_CONTROLS, MAX_CONTROLS)
        layoutControls()

        scale = min(w / WIDTH, h / logicalHeight)
        offX = (w - WIDTH * scale) / 2f
        offY = (h - logicalHeight * scale) / 2f
    }

    private fun resetGame() {
        val sx = GRID / 2; val sy = GRID / 2
        cars.clear()
        cars.add(Car(sx, sy, 1, 0, masterColor))
        cars.add(Car(sx - 1, sy, 1, 0, clientColors[0]))
        cars.add(Car(sx - 2, sy, 1, 0, clientColors[1]))
        sparks.clear()
        dirX = 1; dirY = 0
        turnBuffer.clear()
        score = 0; colorIdx = 2
        state = State.START; screen = Screen.NONE; paused = false
        policeCenterX = WIDTH + 60f
        policeStopped = false
        sirenStopAt = 0L
        crashShake = 0f
        overAtMs = 0L; nameRequested = false; resultReady = false
        lastAddedName = null; lastAddedScore = -1
        stepAccumulator = 0.0; hasAnchor = false
        audio.stopSiren()
        spawnLift()
    }

    private fun wallsFor(index: Int): Set<Int> {
        val s = HashSet<Int>()
        fun add(x: Int, y: Int) { if (x in 0 until GRID && y in 0 until GRID) s.add(y * GRID + x) }
        when (index) {
            1 -> for (x in 3..16) if (x !in 9..10) { add(x, 5); add(x, 14) }
            2 -> {
                for (y in 3..16) if (y !in 9..10) { add(4, y); add(15, y) }
                for (x in 7..8) { add(x, 4); add(x, 5) }
                for (x in 11..12) { add(x, 14); add(x, 15) }
            }
            3 -> {
                for (cx in intArrayOf(3, 15)) for (cy in intArrayOf(3, 15))
                    for (dx in 0..1) for (dy in 0..1) add(cx + dx, cy + dy)
                for (x in 2..5) add(x, 9)
                for (x in 14..17) add(x, 9)
            }
            4 -> {
                for (x in 2..17) { if (x !in 9..10) { add(x, 2); add(x, 17) } }
                for (y in 2..17) { if (y !in 9..10) { add(2, y); add(17, y) } }
                add(6, 6); add(13, 6); add(6, 13); add(13, 13)
            }
        }
        for (y in 8..12) for (x in 7..12) s.remove(y * GRID + x)
        return s
    }

    private fun spawnLift() {
        val occupied = HashSet<Int>(walls)
        for (car in cars) occupied.add(car.y * GRID + car.x)
        val free = ArrayList<Pair<Int, Int>>()
        for (y in 0 until GRID) for (x in 0 until GRID) {
            if (!occupied.contains(y * GRID + x)) free.add(x to y)
        }
        if (free.isEmpty()) { liftX = -1; liftY = -1 }
        else { val p = free[Random.nextInt(free.size)]; liftX = p.first; liftY = p.second }
    }

    private fun currentFps(): Double = BASE_FPS + (score / 5) * 1.5

    private fun update(dtMs: Double) {
        val dt = dtMs.toFloat() / 1000f

        if (state == State.PLAYING && screen == Screen.NONE && !paused) {
            stepAccumulator += dtMs
            val interval = 1000.0 / currentFps()
            var guard = 0
            while (stepAccumulator >= interval && state == State.PLAYING && guard < 5) {
                stepGame(); stepAccumulator -= interval; guard++
            }
        }

        if (state == State.GAME_OVER) {
            val target = WIDTH / 2f
            if (policeCenterX > target) {
                policeCenterX = max(target, policeCenterX - POLICE_SPEED * dt)
            }
            if (policeCenterX <= target + 0.5f && !policeStopped) {
                policeStopped = true
                sirenStopAt = System.currentTimeMillis() + SIREN_TAIL_MS
            }
            if (policeStopped && !nameRequested) {
                nameRequested = true
                val cb = onNameRequested
                if (cb != null) cb(score) else submitName("")
            }
            if (sirenStopAt > 0L && System.currentTimeMillis() >= sirenStopAt) {
                audio.stopSiren()
                sirenStopAt = 0L
            }
        }

        if (crashShake > 0f) crashShake = max(0f, crashShake - dt * 26f)

        if (sparks.isNotEmpty()) {
            val it = sparks.listIterator()
            while (it.hasNext()) {
                val p = it.next()
                p.life -= dt
                if (p.life <= 0f) { it.remove(); continue }
                p.x += p.vx * dt
                p.y += p.vy * dt
                p.vy += 240f * dt
                p.vx *= 0.985f
            }
        }
    }

    private fun stepGame() {
        if (turnBuffer.isNotEmpty()) {
            val d = turnBuffer.removeFirst(); dirX = d.first; dirY = d.second
        }
        for (car in cars) {
            car.prevX = car.x; car.prevY = car.y
            car.prevDirX = car.dirX; car.prevDirY = car.dirY
        }

        val head = cars[0]
        var nx = head.x + dirX; var ny = head.y + dirY
        if (wrap) { nx = (nx + GRID) % GRID; ny = (ny + GRID) % GRID }
        val outOfBounds = !wrap && (nx < 0 || nx >= GRID || ny < 0 || ny >= GRID)
        val hitWall = !outOfBounds && walls.contains(ny * GRID + nx)
        val willCollect = !outOfBounds && !hitWall && nx == liftX && ny == liftY

        val checkCount = if (willCollect) cars.size else cars.size - 1
        var hitQueue = false
        if (!outOfBounds && !hitWall) {
            for (i in 0 until checkCount) {
                if (cars[i].x == nx && cars[i].y == ny) { hitQueue = true; break }
            }
        }
        if (outOfBounds || hitWall || hitQueue) {
            val cx = (head.x + dirX * 0.5f).coerceIn(0f, GRID - 1f) * CELL + CELL / 2f
            val cy = (head.y + dirY * 0.5f).coerceIn(0f, GRID - 1f) * CELL + PANEL + CELL / 2f
            spawnCrashSparks(cx, cy)
            gameOver()
            return
        }

        head.x = nx; head.y = ny; head.dirX = dirX; head.dirY = dirY
        for (i in 1 until cars.size) {
            cars[i].x = cars[i - 1].prevX; cars[i].y = cars[i - 1].prevY
            cars[i].dirX = cars[i - 1].prevDirX; cars[i].dirY = cars[i - 1].prevDirY
        }

        if (willCollect) {
            val tail = cars.last()
            val newColor = clientColors[colorIdx % clientColors.size]; colorIdx++
            cars.add(Car(tail.prevX, tail.prevY, tail.prevDirX, tail.prevDirY, newColor))
            score++
            audio.playCollect()
            spawnCollectSparks(nx * CELL + CELL / 2f, ny * CELL + PANEL + CELL / 2f, levels[levelIndex].accent)
            if (score > highscore) { highscore = score; prefs.edit().putInt("highscore", highscore).apply() }
            if (cars.size + walls.size < GRID * GRID) spawnLift()
        }

        for (car in cars) {
            if (abs(car.x - car.prevX) > 1 || abs(car.y - car.prevY) > 1) {
                car.prevX = car.x; car.prevY = car.y
                car.prevDirX = car.dirX; car.prevDirY = car.dirY
            }
        }
    }

    private fun spawnCrashSparks(cx: Float, cy: Float) {
        repeat(26) {
            val a = Random.nextFloat() * 6.2832f
            val sp = 90f + Random.nextFloat() * 260f
            val life = 0.35f + Random.nextFloat() * 0.55f
            sparks.add(
                Spark(
                    cx, cy,
                    kotlin.math.cos(a) * sp, kotlin.math.sin(a) * sp - 60f,
                    life, life,
                    if (Random.nextFloat() < 0.5f) Color.rgb(255, 200, 70) else Color.rgb(255, 110, 60),
                    1.6f + Random.nextFloat() * 2.4f
                )
            )
        }
    }

    private fun spawnCollectSparks(cx: Float, cy: Float, accent: Int) {
        repeat(12) {
            val a = Random.nextFloat() * 6.2832f
            val sp = 50f + Random.nextFloat() * 120f
            val life = 0.25f + Random.nextFloat() * 0.35f
            sparks.add(Spark(cx, cy, kotlin.math.cos(a) * sp, kotlin.math.sin(a) * sp - 40f, life, life, accent, 1.4f + Random.nextFloat() * 1.8f))
        }
    }

    private fun gameOver() {
        state = State.GAME_OVER
        policeCenterX = WIDTH + 60f
        policeStopped = false
        overAtMs = System.currentTimeMillis()
        hasAnchor = false
        crashShake = 12f

        audio.playCrash()
        audio.pauseMusic()
        val approachMs = (((WIDTH + 60f - WIDTH / 2f) / POLICE_SPEED) * 1000f).toInt()
        sirenStopAt = 0L
        audio.startSiren(approachMs)

        if (score > highscore) { highscore = score; prefs.edit().putInt("highscore", highscore).apply() }
    }

    private fun queueTurn(dx: Int, dy: Int) {
        val last = turnBuffer.lastOrNull()
        val lastX = last?.first ?: dirX; val lastY = last?.second ?: dirY
        if (dx == -lastX && dy == -lastY) return
        if (dx == lastX && dy == lastY) return
        if (turnBuffer.size < 2) turnBuffer.addLast(dx to dy)
    }

    private fun steer(dx: Int, dy: Int) {
        if (state == State.START) { state = State.PLAYING; audio.startMusic() }
        if (state == State.PLAYING && screen == Screen.NONE && !paused) queueTurn(dx, dy)
    }

    private fun selectLevel(i: Int) {
        levelIndex = i.coerceIn(0, levels.size - 1)
        prefs.edit().putInt("level", levelIndex).apply()
        walls = wallsFor(levelIndex)
        resetGame()
        screen = Screen.NONE
        audio.playClick()
    }

    private fun openPause() {
        if (state == State.PLAYING && screen == Screen.NONE) {
            paused = true
            screen = Screen.PAUSE
            audio.pauseMusic()
            audio.playClick()
        }
    }

    private fun resumeFromPause() {
        paused = false
        screen = Screen.NONE
        audio.resumeMusic()
        audio.playClick()
    }

    private fun buttonAt(x: Float, y: Float): Btn? = buttons.firstOrNull { it.r.contains(x, y) }

    private fun pressButton(b: Btn) {
        pressedId = b.id
        audio.playClick()
        steer(b.dx, b.dy)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val lx = (event.x - offX) / scale
        val ly = (event.y - offY) / scale

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (muteRect.contains(lx, ly)) { pressedId = "mute"; audio.toggleMute(); audio.playClick(); return true }
                if (gearRect.contains(lx, ly)) {
                    pressedId = "gear"
                    if (state != State.GAME_OVER) {
                        screen = if (screen == Screen.SETTINGS) Screen.NONE else Screen.SETTINGS
                        if (screen != Screen.NONE && state == State.PLAYING) { paused = true; audio.pauseMusic() }
                        else if (screen == Screen.NONE && paused) { paused = false; audio.resumeMusic() }
                        audio.playClick()
                    }
                    return true
                }
                if (levelsRect.contains(lx, ly)) {
                    pressedId = "levels"
                    if (state != State.GAME_OVER) {
                        screen = if (screen == Screen.LEVELS) Screen.NONE else Screen.LEVELS
                        if (screen != Screen.NONE && state == State.PLAYING) { paused = true; audio.pauseMusic() }
                        else if (screen == Screen.NONE && paused) { paused = false; audio.resumeMusic() }
                        audio.playClick()
                    }
                    return true
                }
                if (pauseRect.contains(lx, ly)) { pressedId = "pause"; if (screen == Screen.PAUSE) resumeFromPause() else openPause(); return true }
                if (resetRect.contains(lx, ly)) {
                    pressedId = "reset"
                    audio.playClick()
                    resetGame(); state = State.PLAYING; audio.startMusic()
                    return true
                }

                if (screen == Screen.PAUSE) { handlePauseTouch(lx, ly); return true }
                if (screen != Screen.NONE) { handleMenuTouch(lx, ly); return true }

                if (ly >= FIELD_BOTTOM) {
                    controlTouch = true
                    buttonAt(lx, ly)?.let { pressButton(it) }
                    return true
                }
                when (state) {
                    State.START -> { state = State.PLAYING; audio.startMusic() }
                    State.GAME_OVER -> if (resultReady && System.currentTimeMillis() - overAtMs > 600) {
                        resetGame(); state = State.PLAYING; audio.startMusic()
                    }
                    State.PLAYING -> {
                        if (paused) { paused = false; audio.resumeMusic() }
                        else if (swipesEnabled) { hasAnchor = true; anchorX = lx; anchorY = ly }
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (controlTouch) {
                    val b = buttonAt(lx, ly)
                    if (b != null && b.id != pressedId && (b.dx != 0 || b.dy != 0)) {
                        steer(b.dx, b.dy); pressedId = b.id
                    }
                    return true
                }
                if (state == State.PLAYING && hasAnchor && swipesEnabled && !paused && screen == Screen.NONE) {
                    val dx = lx - anchorX; val dy = ly - anchorY
                    if (max(abs(dx), abs(dy)) >= SWIPE_STEP) {
                        if (abs(dx) >= abs(dy)) queueTurn(if (dx > 0) 1 else -1, 0)
                        else queueTurn(0, if (dy > 0) 1 else -1)
                        anchorX = lx; anchorY = ly
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> { controlTouch = false; pressedId = null; hasAnchor = false; performClick(); return true }
            MotionEvent.ACTION_CANCEL -> { controlTouch = false; pressedId = null; hasAnchor = false; return true }
        }
        return super.onTouchEvent(event)
    }

    private fun handlePauseTouch(x: Float, y: Float) {
        when {
            pauseResume.contains(x, y) -> resumeFromPause()
            pauseRestart.contains(x, y) -> { resetGame(); state = State.PLAYING; screen = Screen.NONE; audio.startMusic(); audio.playClick() }
            pauseClose.contains(x, y) -> resumeFromPause()
        }
    }

    private fun handleMenuTouch(x: Float, y: Float) {
        if (menuClose.contains(x, y)) {
            screen = Screen.NONE
            if (paused && state == State.PLAYING) { paused = false; audio.resumeMusic() }
            audio.playClick(); return
        }
        if (screen == Screen.SETTINGS) {
            when {
                settingsRows[0].contains(x, y) -> { wrap = !wrap; prefs.edit().putBoolean("wrap", wrap).apply(); audio.playClick() }
                settingsRows[1].contains(x, y) -> { swipesEnabled = !swipesEnabled; prefs.edit().putBoolean("swipes", swipesEnabled).apply(); audio.playClick() }
                settingsRows[2].contains(x, y) -> { smoothEnabled = !smoothEnabled; prefs.edit().putBoolean("smooth", smoothEnabled).apply(); audio.playClick() }
            }
        } else if (screen == Screen.LEVELS) {
            for (i in levelRows.indices) if (levelRows[i].contains(x, y)) { selectLevel(i); return }
        }
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val save = canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        if (crashShake > 0f) {
            canvas.translate(
                (Random.nextFloat() - 0.5f) * crashShake,
                (Random.nextFloat() - 0.5f) * crashShake
            )
        }
        drawGame(canvas)
        canvas.restoreToCount(save)
    }

    private fun drawGame(canvas: Canvas) {
        val lv = levels[levelIndex]
        drawGridFloor(canvas, lv)
        drawWalls(canvas, lv)
        if (state != State.START) drawLift(canvas, lv)

        val t = if (state == State.PLAYING && smoothEnabled) {
            (stepAccumulator / (1000.0 / currentFps())).toFloat().coerceIn(0f, 1f)
        } else 1f
        for (i in cars.indices.reversed()) drawCar(canvas, cars[i], i == 0, t)
        drawSparks(canvas)

        if (state == State.GAME_OVER) {
            drawPolice(canvas)
            if (resultReady) drawResultPanel(canvas)
        }
        if (state == State.START) {
            drawOverlay(canvas, "АВТОСЕРВИС: СМЕНА", "Тап по полю или кнопка направления", "Свайпы в настройках · ${lv.name}", textYellow)
        }

        drawTopPanel(canvas, lv)
        if (screen == Screen.SETTINGS || screen == Screen.LEVELS) drawMenu(canvas, lv)
        if (screen == Screen.PAUSE) drawPauseMenu(canvas, lv)
        drawControls(canvas, lv)
    }

    private fun drawSparks(canvas: Canvas) {
        for (p in sparks) {
            val k = (p.life / p.maxLife).coerceIn(0f, 1f)
            circle(canvas, p.x, p.y, p.size * k, Color.argb((220 * k).toInt(), Color.red(p.color), Color.green(p.color), Color.blue(p.color)))
        }
    }

    private fun drawGridFloor(canvas: Canvas, lv: Level) {
        fillRect(canvas, 0f, 0f, WIDTH, logicalHeight, lv.bg)
        for (x in 0..GRID) line(canvas, x * CELL, PANEL, x * CELL, FIELD_BOTTOM, lv.grid, 1f)
        for (y in 0..GRID) line(canvas, 0f, y * CELL + PANEL, WIDTH, y * CELL + PANEL, lv.grid, 1f)
    }

    private fun drawWalls(canvas: Canvas, lv: Level) {
        for (key in walls) {
            val x = key % GRID; val y = key / GRID
            val px = x * CELL; val py = y * CELL + PANEL
            roundRect(canvas, px + 2f, py + 2f, px + CELL - 2f, py + CELL - 2f, 5f, lv.wallBody)
            strokeRect(canvas, px + 2f, py + 2f, px + CELL - 2f, py + CELL - 2f, lv.accent, 2f)
            line(canvas, px + 7f, py + CELL - 7f, px + CELL - 7f, py + 7f, Color.argb(120, 255, 255, 255), 2f)
        }
    }

    private fun drawTopPanel(canvas: Canvas, lv: Level) {
        fillRect(canvas, 0f, 0f, WIDTH, PANEL, panelBg)
        line(canvas, 0f, PANEL - 1f, WIDTH, PANEL - 1f, panelBorder, 2f)

        val left = 160f
        val right = 486f   // правая граница текста — прямо перед кнопкой уровней
        val speedLevel = 1 + score / 5
        val speedLabel = "Скорость x$speedLevel"

        // Правая колонка: скорость и название уровня
        text(canvas, speedLabel, right, 28f, 16f, lv.accent, Paint.Align.RIGHT, true)
        text(canvas, lv.name, right, 52f, 14f, textGray, Paint.Align.RIGHT, false)

        // Левая колонка: счёт с авто-сжатием под доступную ширину
        val maxScoreW = right - left - measure(speedLabel, 16f, true) - 14f
        var scoreSize = 20f
        while (scoreSize > 13f && measure("Подъёмники: $score", scoreSize, true) > maxScoreW) scoreSize -= 1f
        text(canvas, "Подъёмники: $score", left, 28f, scoreSize, textYellow, Paint.Align.LEFT, true)
        text(canvas, "Рекорд: $highscore", left, 52f, 15f, textGray, Paint.Align.LEFT, false)

        drawIconButton(canvas, muteRect, "mute", !audio.muted, lv) { c, fg -> drawSpeaker(c, fg, !audio.muted) }
        drawIconButton(canvas, resetRect, "reset", true, lv) { c, fg -> drawResetIcon(c, fg) }
        drawIconButton(canvas, pauseRect, "pause", state == State.PLAYING, lv) { c, fg ->
            if (paused || screen == Screen.PAUSE) drawPlayIcon(c, fg) else drawPauseIcon(c, fg)
        }
        drawIconButton(canvas, levelsRect, "levels", state != State.GAME_OVER, lv) { c, fg -> drawLevelsIcon(c, fg) }
        drawIconButton(canvas, gearRect, "gear", state != State.GAME_OVER, lv) { c, fg -> drawGearIcon(c, fg) }
    }

    private fun measure(value: String, size: Float, bold: Boolean): Float {
        textPaint.textSize = size
        textPaint.typeface = if (bold) boldTypeface else normalTypeface
        return textPaint.measureText(value)
    }

    private fun drawIconButton(
        canvas: Canvas, r: RectF, id: String, enabled: Boolean, lv: Level,
        icon: (Canvas, Int) -> Unit
    ) {
        val pressed = pressedId == id || (id == "gear" && screen == Screen.SETTINGS) || (id == "levels" && screen == Screen.LEVELS) || (id == "pause" && screen == Screen.PAUSE)
        val fg = if (enabled) textWhite else Color.rgb(110, 116, 126)
        roundRect(canvas, r.left, r.top, r.right, r.bottom, 10f, if (pressed) Color.rgb(66, 72, 82) else Color.rgb(34, 37, 43))
        strokeRect(canvas, r.left, r.top, r.right, r.bottom, if (enabled) lv.accent else panelBorder, if (pressed) 3f else 2f)
        icon(canvas, fg)
    }

    private fun drawSpeaker(canvas: Canvas, fg: Int, on: Boolean) {
        val cx = muteRect.left + 14f; val cy = muteRect.centerY()
        fillRect(canvas, cx - 6f, cy - 3.5f, cx - 1.5f, cy + 3.5f, fg)
        arrowPath.reset()
        arrowPath.moveTo(cx - 1.5f, cy - 3.5f); arrowPath.lineTo(cx + 4.5f, cy - 8f)
        arrowPath.lineTo(cx + 4.5f, cy + 8f); arrowPath.lineTo(cx - 1.5f, cy + 3.5f)
        arrowPath.close()
        paint.style = Paint.Style.FILL; paint.color = fg; canvas.drawPath(arrowPath, paint)
        if (on) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f; paint.color = fg
            canvas.drawArc(cx + 2.5f, cy - 7f, cx + 11f, cy + 7f, -55f, 110f, false, paint)
            paint.style = Paint.Style.FILL
        } else {
            line(canvas, cx + 5f, cy - 5f, cx + 13f, cy + 5f, textRed, 2.4f)
            line(canvas, cx + 13f, cy - 5f, cx + 5f, cy + 5f, textRed, 2.4f)
        }
    }

    private fun drawResetIcon(canvas: Canvas, fg: Int) {
        val cx = resetRect.centerX(); val cy = resetRect.centerY()
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f; paint.color = fg
        canvas.drawArc(cx - 9f, cy - 9f, cx + 9f, cy + 9f, -40f, 300f, false, paint)
        paint.style = Paint.Style.FILL
        arrowPath.reset()
        arrowPath.moveTo(cx + 9f, cy - 4f); arrowPath.lineTo(cx + 13f, cy + 3f); arrowPath.lineTo(cx + 5f, cy + 3f)
        arrowPath.close()
        paint.color = fg; canvas.drawPath(arrowPath, paint)
    }

    private fun drawPauseIcon(canvas: Canvas, fg: Int) {
        val cx = pauseRect.centerX(); val cy = pauseRect.centerY()
        roundRect(canvas, cx - 7f, cy - 8f, cx - 2f, cy + 8f, 1.5f, fg)
        roundRect(canvas, cx + 2f, cy - 8f, cx + 7f, cy + 8f, 1.5f, fg)
    }

    private fun drawPlayIcon(canvas: Canvas, fg: Int) {
        val cx = pauseRect.centerX(); val cy = pauseRect.centerY()
        arrowPath.reset()
        arrowPath.moveTo(cx - 6f, cy - 8f); arrowPath.lineTo(cx + 8f, cy); arrowPath.lineTo(cx - 6f, cy + 8f)
        arrowPath.close()
        paint.style = Paint.Style.FILL; paint.color = fg; canvas.drawPath(arrowPath, paint)
    }

    private fun drawLevelsIcon(canvas: Canvas, fg: Int) {
        val cx = levelsRect.centerX(); val cy = levelsRect.centerY()
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 2.4f; paint.color = fg
        for (i in 0 until 3) {
            val yy = cy - 7f + i * 7f
            canvas.drawLine(cx - 9f, yy, cx + 9f, yy, paint)
        }
        paint.style = Paint.Style.FILL
        for (i in 0 until 3) circle(canvas, cx - 9f, cy - 7f + i * 7f, 2.4f, fg)
    }

    private fun drawGearIcon(canvas: Canvas, fg: Int) {
        val cx = gearRect.centerX(); val cy = gearRect.centerY()
        val save = canvas.save()
        canvas.translate(cx, cy)
        for (i in 0 until 8) {
            val tooth = canvas.save()
            canvas.rotate(i * 45f)
            fillRect(canvas, -2.4f, -13f, 2.4f, -8f, fg)
            canvas.restoreToCount(tooth)
        }
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3.6f; paint.color = fg
        canvas.drawCircle(0f, 0f, 7.5f, paint)
        paint.style = Paint.Style.FILL
        circle(canvas, 0f, 0f, 2.8f, Color.rgb(34, 37, 43))
        canvas.restoreToCount(save)
    }

    private fun drawLift(canvas: Canvas, lv: Level) {
        if (liftX < 0 || liftY < 0) return
        val px = liftX * CELL; val py = liftY * CELL + PANEL
        val pulse = (sin(System.currentTimeMillis() / 320.0) * 0.5 + 0.5).toFloat()
        val a = lv.accent
        circle(canvas, px + CELL / 2f, py + CELL / 2f, 13f + pulse * 3f, Color.argb(40, Color.red(a), Color.green(a), Color.blue(a)))
        strokeRect(canvas, px + 3f, py + 3f, px + CELL - 3f, py + CELL - 3f, Color.rgb(65, 68, 72), 1f)
        line(canvas, px + 6f, py + CELL / 2f, px + CELL - 6f, py + CELL / 2f, liftArm, 2f)
        val arms = listOf(
            floatArrayOf(px + 7f, py + 12f, px + 12f, py + 7f),
            floatArrayOf(px + 7f, py + 18f, px + 12f, py + 23f),
            floatArrayOf(px + 23f, py + 12f, px + 18f, py + 7f),
            floatArrayOf(px + 23f, py + 18f, px + 18f, py + 23f)
        )
        for (arm in arms) {
            line(canvas, arm[0], arm[1], arm[2], arm[3], liftArm, 2f)
            circle(canvas, arm[2], arm[3], 2f, liftPad)
        }
        roundRect(canvas, px + 4f, py + 8f, px + 8f, py + 22f, 1f, a)
        roundRect(canvas, px + 22f, py + 8f, px + 26f, py + 22f, 1f, a)
    }

    private fun drawCar(canvas: Canvas, car: Car, isMaster: Boolean, t: Float) {
        val rx = lerp(car.prevX.toFloat(), car.x.toFloat(), t) * CELL + CELL / 2f
        val ry = lerp(car.prevY.toFloat(), car.y.toFloat(), t) * CELL + PANEL + CELL / 2f
        val angle = if (smoothEnabled) angleLerp(angleFor(car.prevDirX, car.prevDirY), angleFor(car.dirX, car.dirY), smooth(t))
        else angleFor(car.dirX, car.dirY)
        val save = canvas.save()
        canvas.translate(rx, ry); canvas.rotate(angle)
        drawCarShape(canvas, car.color, isMaster)
        canvas.restoreToCount(save)
    }

    private fun drawCarShape(canvas: Canvas, bodyColor: Int, isMaster: Boolean) {
        roundRect(canvas, -11f, -9f, -8f, -3f, 1f, wheelColor)
        roundRect(canvas, 8f, -9f, 11f, -3f, 1f, wheelColor)
        roundRect(canvas, -11f, 3f, -8f, 9f, 1f, wheelColor)
        roundRect(canvas, 8f, 3f, 11f, 9f, 1f, wheelColor)
        roundRect(canvas, -9f, -12f, 9f, 12f, 5f, bodyColor)
        roundRect(canvas, -7f, -7f, 7f, -2f, 2f, windshield)
        roundRect(canvas, -6f, 4f, 6f, 7f, 1f, windshield)
        fillRect(canvas, -7f, -12f, -4f, -10f, headlight)
        fillRect(canvas, 4f, -12f, 7f, -10f, headlight)
        fillRect(canvas, -7f, 10f, -4f, 12f, taillight)
        fillRect(canvas, 4f, 10f, 7f, 12f, taillight)
        if (isMaster) {
            val blink = (System.currentTimeMillis() / 220L) % 2L == 0L
            roundRect(canvas, -4f, -1f, 0f, 2f, 1f, if (blink) sirenBlue else Color.rgb(30, 60, 110))
            roundRect(canvas, 0f, -1f, 4f, 2f, 1f, if (blink) Color.rgb(60, 25, 25) else textRed)
        }
    }

    private fun drawPolice(canvas: Canvas) {
        val sirenOn = (System.currentTimeMillis() / 150L) % 2L == 0L
        paint.style = Paint.Style.FILL; paint.color = Color.argb(110, 0, 0, 0)
        canvas.drawOval(policeCenterX - 42f, POLICE_CENTER_Y + 26f, policeCenterX + 42f, POLICE_CENTER_Y + 40f, paint)

        if (sirenOn) {
            circle(canvas, policeCenterX - 14f, POLICE_CENTER_Y, 78f, Color.argb(26, 45, 140, 255))
            circle(canvas, policeCenterX + 14f, POLICE_CENTER_Y, 78f, Color.argb(26, 235, 77, 75))
        }

        val save = canvas.save()
        canvas.translate(policeCenterX, POLICE_CENTER_Y); canvas.rotate(-90f); canvas.scale(POLICE_SCALE, POLICE_SCALE)
        roundRect(canvas, -11f, -9f, -8f, -3f, 1f, wheelColor)
        roundRect(canvas, 8f, -9f, 11f, -3f, 1f, wheelColor)
        roundRect(canvas, -11f, 3f, -8f, 9f, 1f, wheelColor)
        roundRect(canvas, 8f, 3f, 11f, 9f, 1f, wheelColor)
        roundRect(canvas, -9f, -12f, 9f, 12f, 5f, Color.rgb(240, 240, 245))
        fillRect(canvas, -9f, -3f, 9f, 3f, sirenBlue)
        roundRect(canvas, -7f, -8f, 7f, -3f, 2f, windshield)
        roundRect(canvas, -6f, 4f, 6f, 8f, 1f, windshield)
        fillRect(canvas, -7f, -12f, -4f, -10f, headlight)
        fillRect(canvas, 4f, -12f, 7f, -10f, headlight)
        fillRect(canvas, -7f, 10f, -4f, 12f, taillight)
        fillRect(canvas, 4f, 10f, 7f, 12f, taillight)
        if (sirenOn) {
            circle(canvas, -4f, -1f, 8f, Color.argb(110, 45, 140, 255))
            circle(canvas, 4f, -1f, 8f, Color.argb(110, 235, 77, 75))
            circle(canvas, -4f, -1f, 3f, sirenBlue)
            circle(canvas, 4f, -1f, 3f, textRed)
        } else {
            circle(canvas, -4f, -1f, 3f, Color.rgb(40, 40, 60))
            circle(canvas, 4f, -1f, 3f, Color.rgb(60, 30, 30))
        }
        canvas.restoreToCount(save)
    }

    private fun drawResultPanel(canvas: Canvas) {
        roundRect(canvas, 36f, 208f, WIDTH - 36f, 516f, 14f, Color.argb(214, 16, 18, 22))
        line(canvas, 52f, 214f, WIDTH - 52f, 214f, Color.argb(160, 45, 140, 255), 2f)
        val cx = WIDTH / 2f
        text(canvas, "ОСТАНОВЛЕН ГАИ!", cx, 244f, 30f, textRed, Paint.Align.CENTER, true)
        text(canvas, "Ваш счёт: $score   |   Рекорд: $highscore", cx, 272f, 20f, textWhite, Paint.Align.CENTER, false)
        line(canvas, 60f, 286f, WIDTH - 60f, 286f, panelBorder, 1f)
        text(canvas, "ТАБЛИЦА ЛИДЕРОВ", cx, 308f, 16f, textGray, Paint.Align.CENTER, true)
        val rows = min(5, leaders.size)
        for (i in 0 until rows) {
            val e = leaders[i]; val y = 334f + i * 26f
            val isMine = e.name == lastAddedName && e.score == lastAddedScore
            val c = if (isMine) textYellow else textWhite
            text(canvas, "${i + 1}", 64f, y, 18f, textGray, Paint.Align.LEFT, true)
            text(canvas, e.name, 96f, y, 18f, c, Paint.Align.LEFT, isMine)
            text(canvas, e.score.toString(), WIDTH - 64f, y, 18f, c, Paint.Align.RIGHT, true)
        }
        if (rows == 0) text(canvas, "Пока пусто — вы первый!", cx, 340f, 18f, textGray, Paint.Align.CENTER, false)
        text(canvas, "Тап по полю или «Сброс» сверху — новая смена", cx, 498f, 18f, textGray, Paint.Align.CENTER, false)
    }

    private fun drawOverlay(canvas: Canvas, title: String, subtitle: String, extra: String, titleColor: Int) {
        fillRect(canvas, 0f, PANEL, WIDTH, FIELD_BOTTOM, Color.argb(195, 18, 20, 24))
        val cx = WIDTH / 2f; val cy = PANEL + FIELD / 2f
        text(canvas, title, cx, cy - 30f, 34f, titleColor, Paint.Align.CENTER, true)
        text(canvas, subtitle, cx, cy + 8f, 22f, textWhite, Paint.Align.CENTER, false)
        text(canvas, extra, cx, cy + 46f, 20f, textGray, Paint.Align.CENTER, false)
    }

    private fun drawPauseMenu(canvas: Canvas, lv: Level) {
        fillRect(canvas, 0f, PANEL, WIDTH, FIELD_BOTTOM, Color.argb(150, 10, 12, 16))
        roundRect(canvas, pausePanel.left, pausePanel.top, pausePanel.right, pausePanel.bottom, 16f, Color.rgb(24, 27, 33))
        strokeRect(canvas, pausePanel.left, pausePanel.top, pausePanel.right, pausePanel.bottom, lv.accent, 2f)
        text(canvas, "ПАУЗА", pausePanel.centerX(), 244f, 28f, textWhite, Paint.Align.CENTER, true)
        drawMenuButton(canvas, pauseResume, "ПРОДОЛЖИТЬ", lv.accent)
        drawMenuButton(canvas, pauseRestart, "НОВАЯ СМЕНА", lv.accent)
        drawMenuButton(canvas, pauseClose, "ЗАКРЫТЬ", panelBorder, dark = true)
    }

    private fun drawMenuButton(canvas: Canvas, r: RectF, label: String, accent: Int, dark: Boolean = false) {
        roundRect(canvas, r.left, r.top, r.right, r.bottom, 12f, if (dark) Color.rgb(40, 44, 52) else accent)
        val fg = if (dark) textWhite else Color.rgb(16, 18, 22)
        text(canvas, label, r.centerX(), r.centerY() + 7f, 18f, fg, Paint.Align.CENTER, true)
    }

    private fun drawControls(canvas: Canvas, lv: Level) {
        fillRect(canvas, 0f, FIELD_BOTTOM, WIDTH, logicalHeight, panelBg)
        line(canvas, 0f, FIELD_BOTTOM, WIDTH, FIELD_BOTTOM, panelBorder, 2f)

        for (b in buttons) {
            val enabled = (state == State.START || state == State.PLAYING) && screen == Screen.NONE && !paused
            val pressed = pressedId == b.id
            val fill = if (pressed) Color.argb(95, Color.red(lv.accent), Color.green(lv.accent), Color.blue(lv.accent)) else surface
            val border = if (enabled) lv.accent else panelBorder
            roundRect(canvas, b.r.left, b.r.top, b.r.right, b.r.bottom, 16f, if (enabled) fill else Color.rgb(40, 43, 49))
            strokeRect(canvas, b.r.left, b.r.top, b.r.right, b.r.bottom, border, if (pressed) 5f else 3f)

            val cx = b.r.centerX(); val cy = b.r.centerY()
            val fg = if (enabled) textWhite else Color.rgb(110, 116, 126)
            drawArrow(canvas, cx, cy, b.dx, b.dy, fg, min(b.r.width(), b.r.height()) * 0.30f)
        }

        text(canvas, if (wrap) "Края: проезд" else "Края: стена", WIDTH / 2f, logicalHeight - 6f, 12f, textGray, Paint.Align.CENTER, false)
    }

    private fun drawMenu(canvas: Canvas, lv: Level) {
        fillRect(canvas, 0f, PANEL, WIDTH, FIELD_BOTTOM, Color.argb(200, 10, 12, 16))
        roundRect(canvas, menuPanel.left, menuPanel.top, menuPanel.right, menuPanel.bottom, 16f, Color.rgb(24, 27, 33))
        strokeRect(canvas, menuPanel.left, menuPanel.top, menuPanel.right, menuPanel.bottom, lv.accent, 2f)
        val cx = WIDTH / 2f
        if (screen == Screen.SETTINGS) {
            text(canvas, "НАСТРОЙКИ", cx, 146f, 30f, textWhite, Paint.Align.CENTER, true)
            drawToggleRow(canvas, settingsRows[0], "Проезд сквозь края", "Колонна появляется с противоположной стороны", wrap, lv.accent)
            drawToggleRow(canvas, settingsRows[1], "Управление свайпами", "Кнопки-стрелки работают всегда", swipesEnabled, lv.accent)
            drawToggleRow(canvas, settingsRows[2], "Плавное движение", "Интерполяция между клетками", smoothEnabled, lv.accent)
            text(canvas, "Звук переключается первой кнопкой слева вверху.", cx, 480f, 16f, textGray, Paint.Align.CENTER, false)
        } else {
            text(canvas, "ВЫБОР УРОВНЯ", cx, 136f, 30f, textWhite, Paint.Align.CENTER, true)
            for (i in levels.indices) {
                val r = levelRows[i]; val l = levels[i]; val sel = i == levelIndex
                roundRect(canvas, r.left, r.top, r.right, r.bottom, 12f, if (sel) Color.rgb(36, 40, 48) else Color.rgb(30, 33, 40))
                strokeRect(canvas, r.left, r.top, r.right, r.bottom, if (sel) l.accent else panelBorder, if (sel) 3f else 1f)
                fillRect(canvas, r.left + 12f, r.top + 12f, r.left + 20f, r.bottom - 12f, l.accent)
                text(canvas, l.name, r.left + 34f, r.top + 30f, 20f, textWhite, Paint.Align.LEFT, true)
                text(canvas, l.tag, r.left + 34f, r.top + 54f, 14f, textGray, Paint.Align.LEFT, false)
                text(canvas, "Стены: ${levelWallCounts[i]}", r.right - 44f, r.top + 30f, 14f, textGray, Paint.Align.RIGHT, false)
                if (sel) drawCheck(canvas, r.right - 24f, r.centerY(), l.accent)
            }
            text(canvas, "Смена уровня начинает новую смену.", cx, 540f, 15f, textGray, Paint.Align.CENTER, false)
        }
        roundRect(canvas, menuClose.left, menuClose.top, menuClose.right, menuClose.bottom, 12f, lv.accent)
        text(canvas, "ЗАКРЫТЬ", menuClose.centerX(), menuClose.centerY() + 6f, 18f, Color.rgb(16, 18, 22), Paint.Align.CENTER, true)
    }

    private fun drawToggleRow(canvas: Canvas, r: RectF, title: String, sub: String, on: Boolean, accent: Int) {
        roundRect(canvas, r.left, r.top, r.right, r.bottom, 12f, Color.rgb(30, 33, 40))
        strokeRect(canvas, r.left, r.top, r.right, r.bottom, panelBorder, 1f)
        text(canvas, title, r.left + 18f, r.top + 32f, 19f, textWhite, Paint.Align.LEFT, true)
        text(canvas, sub, r.left + 18f, r.top + 56f, 13f, textGray, Paint.Align.LEFT, false)
        val pill = RectF(r.right - 92f, r.centerY() - 15f, r.right - 22f, r.centerY() + 15f)
        roundRect(canvas, pill.left, pill.top, pill.right, pill.bottom, 15f, if (on) accent else Color.rgb(60, 64, 72))
        circle(canvas, if (on) pill.right - 15f else pill.left + 15f, pill.centerY(), 11f, Color.rgb(240, 242, 245))
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, dx: Int, dy: Int, color: Int, s: Float) {
        arrowPath.reset()
        when {
            dy == -1 -> { arrowPath.moveTo(cx, cy - s); arrowPath.lineTo(cx - s * 0.9f, cy + s * 0.7f); arrowPath.lineTo(cx + s * 0.9f, cy + s * 0.7f) }
            dy == 1 -> { arrowPath.moveTo(cx, cy + s); arrowPath.lineTo(cx - s * 0.9f, cy - s * 0.7f); arrowPath.lineTo(cx + s * 0.9f, cy - s * 0.7f) }
            dx == -1 -> { arrowPath.moveTo(cx - s, cy); arrowPath.lineTo(cx + s * 0.7f, cy - s * 0.9f); arrowPath.lineTo(cx + s * 0.7f, cy + s * 0.9f) }
            else -> { arrowPath.moveTo(cx + s, cy); arrowPath.lineTo(cx - s * 0.7f, cy - s * 0.9f); arrowPath.lineTo(cx - s * 0.7f, cy + s * 0.9f) }
        }
        arrowPath.close()
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawPath(arrowPath, paint)
    }

    private fun drawCheck(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        line(canvas, cx - 7f, cy, cx - 2f, cy + 6f, color, 3f)
        line(canvas, cx - 2f, cy + 6f, cx + 8f, cy - 6f, color, 3f)
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun smooth(t: Float) = t * t * (3f - 2f * t)
    private fun angleLerp(a: Float, b: Float, t: Float): Float {
        val delta = ((b - a + 540f) % 360f) - 180f
        return a + delta * t
    }

    private fun angleFor(dx: Int, dy: Int): Float = when {
        dy == -1 -> 0f; dy == 1 -> 180f; dx == -1 -> -90f; else -> 90f
    }

    private fun loadLeaders() {
        leaders.clear()
        try {
            val arr = JSONArray(prefs.getString("leaders", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                leaders.add(Entry(o.optString("n", "Аноним"), o.optInt("s", 0)))
            }
            leaders.sortByDescending { it.score }
            while (leaders.size > 8) leaders.removeAt(leaders.size - 1)
        } catch (_: Exception) { leaders.clear() }
    }

    private fun saveLeaders() {
        val arr = JSONArray()
        for (e in leaders) arr.put(JSONObject().put("n", e.name).put("s", e.score))
        prefs.edit().putString("leaders", arr.toString()).apply()
    }

    private fun fillRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color; canvas.drawRect(l, t, r, b, paint)
    }

    private fun strokeRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int, width: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width; paint.color = color
        canvas.drawRect(l, t, r, b, paint); paint.style = Paint.Style.FILL
    }

    private fun roundRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color; canvas.drawRoundRect(l, t, r, b, radius, radius, paint)
    }

    private fun line(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, width: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width; paint.color = color
        canvas.drawLine(x1, y1, x2, y2, paint); paint.style = Paint.Style.FILL
    }

    private fun circle(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color; canvas.drawCircle(cx, cy, radius, paint)
    }

    private fun text(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align, bold: Boolean) {
        textPaint.textSize = size; textPaint.color = color; textPaint.textAlign = align
        textPaint.typeface = if (bold) boldTypeface else normalTypeface
        canvas.drawText(value, x, y, textPaint)
    }
}
