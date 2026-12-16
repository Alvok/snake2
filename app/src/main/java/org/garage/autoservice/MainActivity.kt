package org.garage.autoservice

import android.app.Activity
import android.app.AlertDialog
import android.media.AudioManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout

class MainActivity : Activity() {

    private lateinit var gameView: GameView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC

        gameView = GameView(this)
        setContentView(gameView)
        hideSystemUi()

        gameView.onNameRequested = { score -> showNameDialog(score) }
    }

    private fun showNameDialog(score: Int) {
        if (isFinishing) return

        val input = EditText(this).apply {
            hint = "Ваше имя"
            setText(gameView.lastName())
            filters = arrayOf(InputFilter.LengthFilter(14))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_WORDS or
                InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            setSingleLine(true)
            setSelectAllOnFocus(true)
        }
        val container = FrameLayout(this).apply {
            setPadding(64, 32, 64, 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("Протокол ГАИ")
            .setMessage("Счёт: $score. Впишите имя для таблицы лидеров.")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("Сохранить") { _, _ -> gameView.submitName(input.text.toString()) }
            .setNegativeButton("Пропустить") { _, _ -> gameView.submitName("") }
            .show()

        input.requestFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onResume() {
        super.onResume()
        gameView.resume()
    }

    override fun onPause() {
        super.onPause()
        gameView.pause()
    }

    override fun onDestroy() {
        gameView.releaseAudio()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
}
