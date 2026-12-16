package org.garage.autoservice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
 * Плавная интерполяция движения колонны, крупный патруль ГАИ поверх поля,
 * таблица лидеров и ввод имени после проигрыша.
 */
class GameView(context: Context) : View(context) {

    companion object {
        private const val GRID = 20
        private const val CELL = 30f
        private const val PANEL = 50f
        private const val WIDTH = 600f
        private const val HEIGHT = 650f

        private const val BASE_FPS = 7.0
        private const val SWIPE_STEP = 24f

        // Патруль в два раза крупнее обычной машины
        private const val POLICE_SCALE = 2f
        private const val POLICE_SPEED = 420f
        private const val POLICE_CENTER_Y = 165f
    }

    private enum class State { START, PLAYING, GAME_OVER }

    private data class Car(
        var x: Int,
        var y: Int,
        var dirX: Int,
        var dirY: Int,
        val color: Int,
        var prevX: Int = x,
        var prevY: Int = y,
        var prevDirX: Int = dirX,
        var prevDirY: Int = dirY
    )

    private data class Entry(val name: String, val score: Int)

    // --- Палитра ремзоны ---
    private val bgFloor = Color.rgb(38, 41, 46)
    private val gridLine = Color.rgb(48, 52, 58)
    private val panelBg = Color.rgb(26, 28, 32)
    private val panelBorder = Color.rgb(70, 75, 84)
    private val textWhite = Color.rgb(240, 242, 245)
    private val textYellow = Color.rgb(255, 204, 0)
    private val textRed = Color.rgb(235, 77, 75)
    private val textGray = Color.rgb(170, 176, 186)

    private val masterColor = Color.rgb(245, 195, 20)
    private val sirenBlue = Color.rgb(45, 140, 255)
    private val windshield = Color.rgb(30, 40, 52)
    private val headlight = Color.rgb(255, 250, 200)
    private val taillight = Color.rgb(220, 40, 40)
    private val wheelColor = Color.rgb(20, 22, 25)

    private val liftPost = Color.rgb(225, 75, 45)
    private val liftArm = Color.rgb(130, 138, 150)
    private val liftPad = Color.rgb(25, 25, 28)

    private val clientColors = intArrayOf(
        Color.rgb(220, 68, 55),
        Color.rgb(52, 132, 224),
        Color.rgb(232, 236, 241),
        Color.rgb(46, 175, 102),
        Color.rgb(155, 89, 182),
        Color.rgb(230, 126, 34),
        Color.rgb(26, 188, 156)
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boldTypeface = Typeface.create("sans-serif", Typeface.BOLD)
    private val normalTypeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val prefs = context.getSharedPreferences("autoservice", Context.MODE_PRIVATE)
    private var highscore = prefs.getInt("highscore", 0)
    private val leaders = mutableListOf<Entry>()

    // --- Состояние партии ---
    private val cars = mutableListOf<Car>()
    private val turnBuffer = ArrayDeque<Pair<Int, Int>>()
    private var dirX = 1
    private var dirY = 0
    private var liftX = 0
    private var liftY = 0
    private var score = 0
    private var colorIdx = 2
    private var state = State.START

    private var policeCenterX = WIDTH + 60f
    private var overAtMs = 0L
    private var nameRequested = false
    private var resultReady = false
    private var lastAddedName: String? = null
    private var lastAddedScore = -1

    private var stepAccumulator = 0.0

    // --- Масштабирование холста под экран ---
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

    // --- Свайпы ---
    private var hasAnchor = false
    private var anchorX = 0f
    private var anchorY = 0f

    private var running = false
    private var lastFrameNanos = 0L

    /** Вызывается один раз за проигрыш, когда патруль остановился по центру. */
    var onNameRequested: ((score: Int) -> Unit)? = null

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
        resetGame()
    }

    fun resume() {
        if (!running) {
            running = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun pause() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun lastName(): String = prefs.getString("lastName", "") ?: ""

    /** Результат диалога ввода имени: сохраняет запись и открывает таблицу под патрулём. */
    fun submitName(raw: String) {
        val name = raw.trim().take(14).ifEmpty { "Аноним" }
        prefs.edit().putString("lastName", name).apply()

        leaders.add(Entry(name, score))
        leaders.sortByDescending { it.score }
        while (leaders.size > 8) leaders.removeAt(leaders.size - 1)
        saveLeaders()

        lastAddedName = name
        lastAddedScore = score
        resultReady = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        scale = min(w / WIDTH, h / HEIGHT)
        offX = (w - WIDTH * scale) / 2f
        offY = (h - HEIGHT * scale) / 2f
    }

    private fun resetGame() {
        val sx = GRID / 2
        val sy = GRID / 2
        cars.clear()
        cars.add(Car(sx, sy, 1, 0, masterColor))
        cars.add(Car(sx - 1, sy, 1, 0, clientColors[0]))
        cars.add(Car(sx - 2, sy, 1, 0, clientColors[1]))

        dirX = 1; dirY = 0
        turnBuffer.clear()
        score = 0
        colorIdx = 2
        state = State.START
        policeCenterX = WIDTH + 60f
        overAtMs = 0L
        nameRequested = false
        resultReady = false
        lastAddedName = null
        lastAddedScore = -1
        stepAccumulator = 0.0
        hasAnchor = false
        spawnLift()
    }

    private fun spawnLift() {
        val occupied = HashSet<Int>()
        for (car in cars) occupied.add(car.y * GRID + car.x)
        val free = ArrayList<Pair<Int, Int>>()
        for (y in 0 until GRID) for (x in 0 until GRID) {
            if (!occupied.contains(y * GRID + x)) free.add(x to y)
        }
        if (free.isEmpty()) { liftX = -1; liftY = -1 }
        else {
            val p = free[Random.nextInt(free.size)]
            liftX = p.first; liftY = p.second
        }
    }

    private fun currentFps(): Double = BASE_FPS + (score / 5) * 1.5

    private fun update(dtMs: Double) {
        when (state) {
            State.PLAYING -> {
                stepAccumulator += dtMs
                val interval = 1000.0 / currentFps()
                var guard = 0
                while (stepAccumulator >= interval && state == State.PLAYING && guard < 5) {
                    stepGame()
                    stepAccumulator -= interval
                    guard++
                }
            }

            State.GAME_OVER -> {
                val target = WIDTH / 2f
                if (policeCenterX > target) {
                    policeCenterX = max(target, policeCenterX - POLICE_SPEED * dtMs.toFloat() / 1000f)
                }
                // Текст и таблица появляются только после полной остановки патруля
                if (policeCenterX <= target + 0.5f && !nameRequested) {
                    nameRequested = true
                    val cb = onNameRequested
                    if (cb != null) cb(score) else submitName("")
                }
            }

            State.START -> Unit
        }
    }

    private fun stepGame() {
        if (turnBuffer.isNotEmpty()) {
            val d = turnBuffer.removeFirst()
            dirX = d.first; dirY = d.second
        }

        // Запоминаем кадр «до шага» для плавной интерполяции
        for (car in cars) {
            car.prevX = car.x; car.prevY = car.y
            car.prevDirX = car.dirX; car.prevDirY = car.dirY
        }

        val head = cars[0]
        val nx = head.x + dirX
        val ny = head.y + dirY
        val outOfBounds = nx < 0 || nx >= GRID || ny < 0 || ny >= GRID
        val willCollect = nx == liftX && ny == liftY

        val checkCount = if (willCollect) cars.size else cars.size - 1
        var hitQueue = false
        for (i in 0 until checkCount) {
            if (cars[i].x == nx && cars[i].y == ny) { hitQueue = true; break }
        }
        if (outOfBounds || hitQueue) { gameOver(); return }

        head.x = nx; head.y = ny
        head.dirX = dirX; head.dirY = dirY
        for (i in 1 until cars.size) {
            cars[i].x = cars[i - 1].prevX
            cars[i].y = cars[i - 1].prevY
            cars[i].dirX = cars[i - 1].prevDirX
            cars[i].dirY = cars[i - 1].prevDirY
        }

        if (willCollect) {
            val tail = cars.last()
            val newColor = clientColors[colorIdx % clientColors.size]
            colorIdx++
            cars.add(Car(tail.prevX, tail.prevY, tail.prevDirX, tail.prevDirY, newColor))

            score++
            if (score > highscore) {
                highscore = score
                prefs.edit().putInt("highscore", highscore).apply()
            }
            if (cars.size < GRID * GRID) spawnLift()
        }
    }

    private fun gameOver() {
        state = State.GAME_OVER
        policeCenterX = WIDTH + 60f
        overAtMs = System.currentTimeMillis()
        hasAnchor = false
        if (score > highscore) {
            highscore = score
            prefs.edit().putInt("highscore", highscore).apply()
        }
    }

    private fun queueTurn(dx: Int, dy: Int) {
        val last = turnBuffer.lastOrNull()
        val lastX = last?.first ?: dirX
        val lastY = last?.second ?: dirY
        if (dx == -lastX && dy == -lastY) return
        if (dx == lastX && dy == lastY) return
        if (turnBuffer.size < 2) turnBuffer.addLast(dx to dy)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val lx = (event.x - offX) / scale
        val ly = (event.y - offY) / scale

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                when (state) {
                    State.START -> state = State.PLAYING
                    State.GAME_OVER -> {
                        if (resultReady && System.currentTimeMillis() - overAtMs > 600) {
                            resetGame(); state = State.PLAYING
                        }
                    }
                    State.PLAYING -> { hasAnchor = true; anchorX = lx; anchorY = ly }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (state == State.PLAYING && hasAnchor) {
                    val dx = lx - anchorX
                    val dy = ly - anchorY
                    if (max(abs(dx), abs(dy)) >= SWIPE_STEP) {
                        if (abs(dx) >= abs(dy)) queueTurn(if (dx > 0) 1 else -1, 0)
                        else queueTurn(0, if (dy > 0) 1 else -1)
                        anchorX = lx; anchorY = ly
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> { hasAnchor = false; performClick(); return true }
            MotionEvent.ACTION_CANCEL -> { hasAnchor = false; return true }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val save = canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        drawGame(canvas)
        canvas.restoreToCount(save)
    }

    private fun drawGame(canvas: Canvas) {
        drawGridFloor(canvas)
        drawTopPanel(canvas)
        if (state != State.START) drawLift(canvas, liftX, liftY)

        // Плавная интерполяция между клетками: рендер идёт на 60 fps, логика — по шагам
        val t = if (state == State.PLAYING) {
            (stepAccumulator / (1000.0 / currentFps())).toFloat().coerceIn(0f, 1f)
        } else 1f

        for (i in cars.indices.reversed()) drawCar(canvas, cars[i], i == 0, t)

        when (state) {
            State.START -> drawOverlay(
                canvas, "АВТОСЕРВИС: СМЕНА",
                "Тап по экрану, чтобы выехать",
                "Управление: свайпы", textYellow
            )
            State.GAME_OVER -> {
                // Патруль едет ПОВЕРХ поля, без затемнения всего экрана
                drawPolice(canvas)
                if (resultReady) drawResultPanel(canvas)
            }
            State.PLAYING -> Unit
        }
    }

    private fun drawGridFloor(canvas: Canvas) {
        fillRect(canvas, 0f, 0f, WIDTH, HEIGHT, bgFloor)
        for (x in 0..GRID) line(canvas, x * CELL, PANEL, x * CELL, HEIGHT, gridLine, 1f)
        for (y in 0..GRID) line(canvas, 0f, y * CELL + PANEL, WIDTH, y * CELL + PANEL, gridLine, 1f)
    }

    private fun drawTopPanel(canvas: Canvas) {
        fillRect(canvas, 0f, 0f, WIDTH, PANEL, panelBg)
        line(canvas, 0f, PANEL - 1f, WIDTH, PANEL - 1f, panelBorder, 2f)
        val speedLevel = 1 + score / 5
        text(canvas, "Подъёмники: $score", 16f, 33f, 22f, textYellow, Paint.Align.LEFT, true)
        text(canvas, "Скорость: x$speedLevel", WIDTH / 2f, 33f, 22f, textGray, Paint.Align.CENTER, true)
        text(canvas, "Рекорд: $highscore", WIDTH - 16f, 33f, 22f, textWhite, Paint.Align.RIGHT, true)
    }

    private fun drawLift(canvas: Canvas, gx: Int, gy: Int) {
        if (gx < 0 || gy < 0) return
        val px = gx * CELL
        val py = gy * CELL + PANEL

        val pulse = (sin(System.currentTimeMillis() / 320.0) * 0.5 + 0.5).toFloat()
        circle(canvas, px + CELL / 2f, py + CELL / 2f, 13f + pulse * 3f, Color.argb(36, 225, 75, 45))

        strokeRect(canvas, px + 3f, py + 3f, px + CELL - 3f, py + CELL - 3f, Color.rgb(65, 68, 72), 1f)
        line(canvas, px + 6f, py + CELL / 2f, px + CELL - 6f, py + CELL / 2f, liftArm, 2f)
        val arms = listOf(
            floatArrayOf(px + 7f, py + 12f, px + 12f, py + 7f),
            floatArrayOf(px + 7f, py + 18f, px + 12f, py + 23f),
            floatArrayOf(px + 23f, py + 12f, px + 18f, py + 7f),
            floatArrayOf(px + 23f, py + 18f, px + 18f, py + 23f)
        )
        for (a in arms) {
            line(canvas, a[0], a[1], a[2], a[3], liftArm, 2f)
            circle(canvas, a[2], a[3], 2f, liftPad)
        }
        roundRect(canvas, px + 4f, py + 8f, px + 8f, py + 22f, 1f, liftPost)
        roundRect(canvas, px + 22f, py + 8f, px + 26f, py + 22f, 1f, liftPost)
    }

    private fun drawCar(canvas: Canvas, car: Car, isMaster: Boolean, t: Float) {
        val rx = lerp(car.prevX.toFloat(), car.x.toFloat(), t) * CELL + CELL / 2f
        val ry = lerp(car.prevY.toFloat(), car.y.toFloat(), t) * CELL + PANEL + CELL / 2f
        val angle = angleLerp(
            angleFor(car.prevDirX, car.prevDirY),
            angleFor(car.dirX, car.dirY),
            smooth(t)
        )
        val save = canvas.save()
        canvas.translate(rx, ry)
        canvas.rotate(angle)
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
            roundRect(canvas, -4f, -1f, 0f, 2f, 1f, sirenBlue)
            roundRect(canvas, 0f, -1f, 4f, 2f, 1f, textRed)
        }
    }

    private fun drawPolice(canvas: Canvas) {
        val sirenOn = (System.currentTimeMillis() / 150L) % 2L == 0L

        // Тень под крупным патрулём
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(110, 0, 0, 0)
        canvas.drawOval(
            policeCenterX - 42f, POLICE_CENTER_Y + 26f,
            policeCenterX + 42f, POLICE_CENTER_Y + 40f, paint
        )

        val save = canvas.save()
        canvas.translate(policeCenterX, POLICE_CENTER_Y)
        canvas.rotate(-90f)
        canvas.scale(POLICE_SCALE, POLICE_SCALE)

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

    /** Блок с результатом и таблицей лидеров — строго ПОД остановившимся патрулём. */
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
            val e = leaders[i]
            val y = 334f + i * 26f
            val isMine = e.name == lastAddedName && e.score == lastAddedScore
            val nameColor = if (isMine) textYellow else textWhite
            text(canvas, "${i + 1}", 64f, y, 18f, textGray, Paint.Align.LEFT, true)
            text(canvas, e.name, 96f, y, 18f, nameColor, Paint.Align.LEFT, isMine)
            text(canvas, e.score.toString(), WIDTH - 64f, y, 18f, nameColor, Paint.Align.RIGHT, true)
        }
        if (rows == 0) {
            text(canvas, "Пока пусто — вы первый!", cx, 340f, 18f, textGray, Paint.Align.CENTER, false)
        }

        text(canvas, "Тап по экрану — новая смена", cx, 498f, 19f, textGray, Paint.Align.CENTER, false)
    }

    private fun drawOverlay(canvas: Canvas, title: String, subtitle: String, extra: String, titleColor: Int) {
        fillRect(canvas, 0f, PANEL, WIDTH, HEIGHT, Color.argb(195, 18, 20, 24))
        val cx = WIDTH / 2f
        val cy = PANEL + (HEIGHT - PANEL) / 2f
        text(canvas, title, cx, cy - 30f, 34f, titleColor, Paint.Align.CENTER, true)
        text(canvas, subtitle, cx, cy + 8f, 22f, textWhite, Paint.Align.CENTER, false)
        text(canvas, extra, cx, cy + 46f, 20f, textGray, Paint.Align.CENTER, false)
    }

    // --- Математика плавности ---
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun smooth(t: Float) = t * t * (3f - 2f * t)
    private fun angleLerp(a: Float, b: Float, t: Float): Float {
        val delta = ((b - a + 540f) % 360f) - 180f
        return a + delta * t
    }

    private fun angleFor(dx: Int, dy: Int): Float = when {
        dy == -1 -> 0f
        dy == 1 -> 180f
        dx == -1 -> -90f
        else -> 90f
    }

    // --- Таблица лидеров: хранение ---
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
        } catch (_: Exception) {
            leaders.clear()
        }
    }

    private fun saveLeaders() {
        val arr = JSONArray()
        for (e in leaders) arr.put(JSONObject().put("n", e.name).put("s", e.score))
        prefs.edit().putString("leaders", arr.toString()).apply()
    }

    // --- Примитивы ---
    private fun fillRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawRect(l, t, r, b, paint)
    }

    private fun strokeRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int, width: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width; paint.color = color
        canvas.drawRect(l, t, r, b, paint)
        paint.style = Paint.Style.FILL
    }

    private fun roundRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawRoundRect(l, t, r, b, radius, radius, paint)
    }

    private fun line(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, width: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width; paint.color = color
        canvas.drawLine(x1, y1, x2, y2, paint)
        paint.style = Paint.Style.FILL
    }

    private fun circle(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawCircle(cx, cy, radius, paint)
    }

    private fun text(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align, bold: Boolean) {
        textPaint.textSize = size; textPaint.color = color; textPaint.textAlign = align
        textPaint.typeface = if (bold) boldTypeface else normalTypeface
        canvas.drawText(value, x, y, textPaint)
    }
}
