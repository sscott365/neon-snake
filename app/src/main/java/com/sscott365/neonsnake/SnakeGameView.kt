package com.sscott365.neonsnake

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

enum class Direction { UP, DOWN, LEFT, RIGHT }
private data class Cell(val x: Int, val y: Int)

class BackgroundMusicPlayer {

    private class MusicRun(val audioTrack: AudioTrack) {
        @Volatile
        var running = true

        var trackStopped = false
        var released = false
        var thread: Thread? = null
    }

    private val lock = Any()

    // Accessed under lock.
    private var currentRun: MusicRun? = null

    fun start() {
        synchronized(lock) {
            // Don't start another track while the previous one is shutting down.
            if (currentRun != null) return

            val sampleRate = 22050
            val channelConfig = AudioFormat.CHANNEL_OUT_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val bufferSize =
                AudioTrack.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            if (bufferSize <= 0) {
                android.util.Log.w(TAG, "Invalid AudioTrack buffer size: $bufferSize")
                return
            }

            val audioTrack = AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize,
                AudioTrack.MODE_STREAM
            )

            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                audioTrack.release()
                android.util.Log.w(TAG, "AudioTrack failed to initialize")
                return
            }

            val run = MusicRun(audioTrack)

            try {
                audioTrack.play()
            } catch (error: IllegalStateException) {
                run.running = false
                releaseTrack(run)
                android.util.Log.w(TAG, "Could not start background music", error)
                return
            }

            currentRun = run

            val melody = intArrayOf(262, 294, 330, 392, 330, 294, 262, 220)

            run.thread = Thread({
                try {
                    while (run.running) {
                        for (note in melody) {
                            if (!run.running) break

                            val durationMs = 220L
                            val samples = (sampleRate * durationMs / 1000.0).toInt()
                            val phaseStep = (2.0 * PI * note) / sampleRate
                            val buffer = ShortArray(samples)

                            for (i in buffer.indices) {
                                if (!run.running) break

                                val time = i.toDouble()
                                val envelope =
                                    1.0 - (i.toDouble() / buffer.size.toDouble())
                                val wave =
                                    if (sin(phaseStep * time) >= 0.0) 1.0 else -1.0

                                buffer[i] =
                                    (wave * 0.18 * envelope * Short.MAX_VALUE)
                                        .toInt()
                                        .toShort()
                            }

                            if (!run.running) break

                            val result = audioTrack.write(buffer, 0, buffer.size)
                            if (result < 0) {
                                if (run.running) {
                                    android.util.Log.w(
                                        TAG,
                                        "Background music write failed: $result"
                                    )
                                }
                                run.running = false
                                break
                            }
                        }
                    }
                } catch (error: IllegalStateException) {
                    if (run.running) {
                        android.util.Log.w(
                            TAG,
                            "Background music playback stopped unexpectedly",
                            error
                        )
                    }
                } finally {
                    finishRun(run)
                }
            }, "NeonSnakeMusic").apply {
                isDaemon = true
            }

            try {
                run.thread?.start()
            } catch (error: RuntimeException) {
                run.running = false
                finishRun(run)
                android.util.Log.w(TAG, "Could not start music thread", error)
            }
        }
    }

    fun stop() {
        val run = synchronized(lock) {
            val activeRun = currentRun ?: return
            activeRun.running = false
            stopTrack(activeRun)
            activeRun
        }

        run.thread?.interrupt()
    }

    /**
     * Must be called while holding [lock].
     * Only the first caller stops the AudioTrack.
     */
    private fun stopTrack(run: MusicRun) {
        if (run.trackStopped || run.released) return

        run.trackStopped = true
        try {
            run.audioTrack.stop()
        } catch (_: IllegalStateException) {
            // The track may already be stopped or invalid.
        }
    }

    /**
     * Must be called while holding [lock].
     */
    private fun releaseTrack(run: MusicRun) {
        if (run.released) return

        run.released = true
        try {
            run.audioTrack.release()
        } catch (_: IllegalStateException) {
            // Avoid crashing during audio cleanup.
        }
    }

    private fun finishRun(run: MusicRun) {
        synchronized(lock) {
            run.running = false
            stopTrack(run)
            releaseTrack(run)

            if (currentRun === run) {
                currentRun = null
            }
        }
    }

    private companion object {
        const val TAG = "NeonSnake"
    }
}

class SnakeGameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var score: Int = 0
        private set

    var onScoreChange: ((Int) -> Unit)? = null
    var onGameOver: (() -> Unit)? = null

    var isRunning: Boolean = false
        private set

    private val gridSize = 18
    private var snake = mutableListOf<Cell>()
    private var food = Cell(10, 10)
    private var direction = Direction.RIGHT
    private var nextDirection = Direction.RIGHT
    private var started = false
    private var lastTick = 0L
    private val tickMs = 145L
    private var soundEnabled = true
    private var musicEnabled = true
    private val handler = Handler(Looper.getMainLooper())
    private val toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
    private val backgroundMusicPlayer = BackgroundMusicPlayer()
    private var touchStartX = 0f
    private var touchStartY = 0f

    private val loop = object : Runnable {
        override fun run() {
            if (!isRunning) return

            val now = SystemClock.uptimeMillis()
            if (now - lastTick >= tickMs) {
                updateGame()
                lastTick = now
                invalidate()
            }

            if (isRunning) {
                handler.postDelayed(this, 16L)
            }
        }
    }

    private val snakePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(124, 255, 178)
        }

    private val foodPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 95, 109)
        }

    private val gridPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(42, 53, 82)
            strokeWidth = 1f
        }

    private val titlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(124, 255, 178)
            textAlign = Paint.Align.CENTER
            textSize = 52f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

    private val subtitlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(198, 201, 255)
            textAlign = Paint.Align.CENTER
            textSize = 24f
        }

    init {
        isFocusable = true
        isClickable = true
        setBackgroundColor(Color.rgb(11, 16, 32))
    }

    fun applyGameSettings(
        snakeColor: Int,
        soundEnabled: Boolean,
        musicEnabled: Boolean
    ) {
        snakePaint.color = snakeColor
        titlePaint.color = snakeColor
        this.soundEnabled = soundEnabled
        this.musicEnabled = musicEnabled

        if (musicEnabled && isRunning) {
            backgroundMusicPlayer.start()
        } else {
            backgroundMusicPlayer.stop()
        }

        invalidate()
    }

    fun startGame() {
        handler.removeCallbacks(loop)
        snake = mutableListOf(Cell(5, 8), Cell(4, 8), Cell(3, 8))
        direction = Direction.RIGHT
        nextDirection = Direction.RIGHT
        score = 0
        started = true
        isRunning = true
        lastTick = SystemClock.uptimeMillis()

        spawnFood()
        onScoreChange?.invoke(score)

        if (musicEnabled) {
            backgroundMusicPlayer.start()
        }

        invalidate()
        handler.post(loop)
    }

    fun stopGame() {
        isRunning = false
        handler.removeCallbacks(loop)
        backgroundMusicPlayer.stop()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(loop)
        backgroundMusicPlayer.stop()
        toneGenerator.release()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!started || !isRunning) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x
                touchStartY = event.y
                return true
            }

            MotionEvent.ACTION_UP -> {
                val dx = event.x - touchStartX
                val dy = event.y - touchStartY

                if (abs(dx) < 24f && abs(dy) < 24f) return true

                val horizontal = abs(dx) > abs(dy)
                nextDirection = when {
                    horizontal && dx > 0 && direction != Direction.LEFT ->
                        Direction.RIGHT
                    horizontal && dx < 0 && direction != Direction.RIGHT ->
                        Direction.LEFT
                    !horizontal && dy > 0 && direction != Direction.UP ->
                        Direction.DOWN
                    !horizontal && dy < 0 && direction != Direction.DOWN ->
                        Direction.UP
                    else -> nextDirection
                }
                return true
            }
        }

        return super.onTouchEvent(event)
    }

    private fun updateGame() {
        direction = nextDirection
        val head = snake.first()

        val next = when (direction) {
            Direction.UP -> Cell(head.x, head.y - 1)
            Direction.DOWN -> Cell(head.x, head.y + 1)
            Direction.LEFT -> Cell(head.x - 1, head.y)
            Direction.RIGHT -> Cell(head.x + 1, head.y)
        }

        val newHead = Cell(
            (next.x + gridSize) % gridSize,
            (next.y + gridSize) % gridSize
        )
        val grows = newHead == food
        val bodyToCheck = if (grows) snake else snake.dropLast(1)

        if (newHead in bodyToCheck) {
            isRunning = false
            backgroundMusicPlayer.stop()

            if (soundEnabled) {
                toneGenerator.startTone(ToneGenerator.TONE_PROP_NACK, 180)
            }

            onGameOver?.invoke()
            invalidate()
            return
        }

        snake.add(0, newHead)

        if (grows) {
            score++
            onScoreChange?.invoke(score)

            if (soundEnabled) {
                toneGenerator.startTone(ToneGenerator.TONE_PROP_ACK, 90)
            }

            spawnFood()
        } else {
            snake.removeAt(snake.lastIndex)
        }
    }

    private fun spawnFood() {
        val freeCells = (0 until gridSize).flatMap { y ->
            (0 until gridSize).map { x -> Cell(x, y) }
        }.filterNot { it in snake }

        if (freeCells.isNotEmpty()) {
            food = freeCells[Random.nextInt(freeCells.size)]
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(11, 16, 32))

        val cell = minOf(width.toFloat(), height.toFloat()) / gridSize
        val boardWidth = cell * gridSize
        val leftOffset = (width - boardWidth) / 2f
        val topOffset = (height - boardWidth) / 2f

        for (i in 0..gridSize) {
            val x = leftOffset + i * cell
            val y = topOffset + i * cell
            canvas.drawLine(x, topOffset, x, topOffset + boardWidth, gridPaint)
            canvas.drawLine(leftOffset, y, leftOffset + boardWidth, y, gridPaint)
        }

        fun drawCell(position: Cell, paint: Paint) {
            val inset = cell * 0.08f
            val left = leftOffset + position.x * cell + inset
            val top = topOffset + position.y * cell + inset

            canvas.drawRoundRect(
                left,
                top,
                left + cell - inset * 2,
                top + cell - inset * 2,
                cell * 0.18f,
                cell * 0.18f,
                paint
            )
        }

        snake.forEach { drawCell(it, snakePaint) }
        drawCell(food, foodPaint)

        if (!started) {
            canvas.drawText("Neon Snake", width / 2f, height / 2f - 12f, titlePaint)
            canvas.drawText("Tap Start", width / 2f, height / 2f + 28f, subtitlePaint)
        } else if (!isRunning) {
            canvas.drawText("Game Over", width / 2f, height / 2f - 12f, titlePaint)
            canvas.drawText(
                "Tap restart to play again",
                width / 2f,
                height / 2f + 28f,
                subtitlePaint
            )
        }
    }
}