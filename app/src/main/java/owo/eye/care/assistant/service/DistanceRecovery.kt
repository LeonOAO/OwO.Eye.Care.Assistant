package owo.eye.care.assistant.service

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import owo.eye.care.assistant.data.DistanceStateStore
import owo.eye.care.assistant.diagnostics.ExecutionLogStore

/**
 * 距離偵測自動恢復協調器。
 *
 * 判斷依據：
 * - running（偏好設定）＝使用者想要開啟距離偵測。
 * - DistanceForegroundService.isAlive（記憶體）＝服務實際正在執行。
 *   重開機或程序結束後記憶體旗標會自動歸零，不會殘留假狀態。
 *
 * 流程：
 * 1. running=true 但服務未執行 → 判定失效，嘗試啟動一次。
 * 2. 5 秒內服務存活且相機就緒（或裝置已待機）→ 恢復成功。
 * 3. 缺少權限、未校正、啟動例外或逾時 → 恢復失敗，
 *    停止殘留服務並將 running 改回 false，按鈕即回到未啟動樣式。
 *
 * 注意：start() 只能在「有可見畫面」時呼叫（MainActivity 或 RestoreActivity），
 * Android 14 以上不允許從背景啟動相機類前景服務。
 */
object DistanceRecovery {

    /** 等待相機就緒的上限。 */
    private const val TIMEOUT_MS = 5000L

    /** 檢查間隔；只在恢復期間短暫執行，結束後不留任何排程。 */
    private const val CHECK_INTERVAL_MS = 250L

    private val handler = Handler(Looper.getMainLooper())

    /** 恢復進行中；避免主畫面與無障礙服務重複觸發。 */
    @Volatile
    var inProgress = false
        private set

    /** 使用者想開啟、服務實際未執行、且目前沒有恢復程序 → 需要恢復。 */
    fun needsRestore(context: Context): Boolean =
        !inProgress &&
            !DistanceForegroundService.isAlive &&
            DistanceStateStore(context).isServiceRunning()

    /**
     * 嘗試恢復距離偵測（每次失效只嘗試一次）。
     *
     * @param context 呼叫端的可見畫面
     * @param source  觸發來源，只用於執行紀錄
     */
    fun start(context: Context, source: String) {
        val app = context.applicationContext
        if (!needsRestore(app)) return

        val state = DistanceStateStore(app)
        ExecutionLogStore.event("距離", "偵測到距離偵測未執行（$source），嘗試自動恢復")

        // ---------- 前置條件：不符合就直接判定失敗，不跳出任何權限詢問 ----------
        val hasCamera = ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            fail(app, state, "缺少相機權限")
            return
        }
        if (state.getRefFaceWidthPxAt30cm() <= 0) {
            fail(app, state, "尚未設定護眼基準線")
            return
        }

        // ---------- 啟動服務 ----------
        inProgress = true
        try {
            ContextCompat.startForegroundService(app, Intent(app, DistanceForegroundService::class.java))
        } catch (error: Exception) {
            ExecutionLogStore.error("距離自動恢復", error)
            fail(app, state, "服務啟動例外：${error.javaClass.simpleName}")
            return
        }

        // ---------- 確認結果 ----------
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        handler.post(object : Runnable {
            override fun run() {
                val alive = DistanceForegroundService.isAlive
                // 裝置已待機／鎖定時相機本來就會暫停，服務存活即視為成功，解鎖後由服務自行恢復相機。
                if (alive && (DistanceForegroundService.isCameraReady || !isDeviceActive(app))) {
                    inProgress = false
                    ExecutionLogStore.event("距離", "距離偵測已自動恢復")
                    return
                }
                if (SystemClock.elapsedRealtime() >= deadline) {
                    fail(app, state, if (alive) "相機 5 秒內未就緒" else "服務 5 秒內未啟動")
                    return
                }
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        })
    }

    /** 恢復失敗：停止殘留服務，狀態改回未啟動，原因只寫入執行紀錄。 */
    private fun fail(app: Context, state: DistanceStateStore, reason: String) {
        inProgress = false
        try {
            app.stopService(Intent(app, DistanceForegroundService::class.java))
        } catch (_: Exception) {
        }
        state.setServiceRunning(false)
        state.setDistancePaused(false)
        ExecutionLogStore.event("距離", "自動恢復失敗：$reason，已恢復為未啟動狀態")
    }

    /** 亮屏且解鎖才算可互動；與 DeviceUsageMonitor 的判斷一致（不含螢幕保護程式）。 */
    private fun isDeviceActive(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return power.isInteractive && !keyguard.isKeyguardLocked
    }
}
