package owo.eye.care.assistant.service

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 透明、無介面的恢復畫面。
 *
 * 由無障礙服務在「開機後連線」或「解鎖」時叫出：
 * Android 14 以上不允許背景啟動相機前景服務，
 * 但允許系統綁定的無障礙服務啟動畫面；由此可見畫面合法啟動服務。
 *
 * 服務一旦存活（已通過 startForeground）或恢復程序結束就立即關閉，
 * 最長停留 3 秒，不顯示任何文字、通知或 Toast。
 */
class RestoreActivity : Activity() {

    private companion object {
        /** 畫面最長停留時間。 */
        const val MAX_VISIBLE_MS = 3000L
        const val CHECK_INTERVAL_MS = 100L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var deadline = 0L

    private val closeWhenDone = object : Runnable {
        override fun run() {
            val done = DistanceForegroundService.isAlive || !DistanceRecovery.inProgress
            if (done || SystemClock.elapsedRealtime() >= deadline) {
                finishQuietly()
            } else {
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true

        // 畫面已處於前景，此時啟動相機前景服務符合 Android 規範。
        DistanceRecovery.start(this, "開機／解鎖自動恢復")
        if (!DistanceRecovery.inProgress) {
            // 不需要恢復或前置條件不符（已寫入紀錄），直接關閉。
            finishQuietly()
            return
        }
        deadline = SystemClock.elapsedRealtime() + MAX_VISIBLE_MS
        handler.post(closeWhenDone)
    }

    override fun onDestroy() {
        handler.removeCallbacks(closeWhenDone)
        super.onDestroy()
    }

    private fun finishQuietly() {
        handler.removeCallbacks(closeWhenDone)
        if (!isFinishing) {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
