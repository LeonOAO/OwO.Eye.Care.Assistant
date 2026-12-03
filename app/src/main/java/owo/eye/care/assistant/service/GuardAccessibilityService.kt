package owo.eye.care.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import owo.eye.care.assistant.diagnostics.ExecutionLogStore
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import owo.eye.care.assistant.util.DeviceUsageMonitor
import android.view.accessibility.AccessibilityEvent
import owo.eye.care.assistant.R
import owo.eye.care.assistant.data.DistanceStateStore
import owo.eye.care.assistant.data.RulesStore
import owo.eye.care.assistant.data.ReminderMode
import owo.eye.care.assistant.overlay.BlockOverlayController
import owo.eye.care.assistant.overlay.ReminderOverlayController

class GuardAccessibilityService : AccessibilityService() {
    companion object {
        /** 系統已完成綁定（onServiceConnected）；只存在記憶體，供主畫面判斷計時與 PIN 鎖定是否真的運作。 */
        @Volatile
        var isConnected = false
            private set
    }

    private lateinit var rules: RulesStore
    private lateinit var stateStore: DistanceStateStore
    private var blockController: BlockOverlayController? = null
    private var reminderController: ReminderOverlayController? = null
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var usageMonitor: DeviceUsageMonitor
    private var appliedMode = -1
    private val handler = Handler(Looper.getMainLooper())
    
    private val timerRunnable = object : Runnable {
        override fun run() {
            syncReminderMode()
            if (!usageMonitor.isActive() || !rules.isControlEnabled()) {
                suspendReminders()
            } else if (stateStore.isBlocked()) {
                if (ReminderMode.usesPin(rules.getProtectionMode())) blockController?.show()
                else blockController?.hide()
            } else {
                val elapsed = stateStore.getElapsedSeconds() + 1
                stateStore.setElapsedSeconds(elapsed)
                if (elapsed >= rules.getCycleLimitSeconds()) {
                    if (ReminderMode.usesPin(rules.getProtectionMode())) {
                        stateStore.setBlocked(true)
                        ExecutionLogStore.event("提醒", "使用時間達上限，進入 PIN 鎖定")
                        blockController?.show()
                    } else {
                        stateStore.setElapsedSeconds(0)
                        val mode = rules.getProtectionMode()
                        ExecutionLogStore.event("提醒", "使用時間達上限，${ReminderMode.label(mode)}提醒")
                        if (ReminderMode.usesBanner(mode)) reminderController?.show()
                        if (ReminderMode.usesVoice(mode)) playLocalVoice()
                    }
                }
            }
            handler.postDelayed(this, 1000L)
        }
    }

    /** 切換模式後，於下一次事件或計時 tick 清理不再需要的輸出，不重設累計時間。 */
    private fun syncReminderMode() {
        val mode = rules.getProtectionMode()
        if (mode == appliedMode) return
        appliedMode = mode
        if (!ReminderMode.usesVoice(mode)) {
            try { mediaPlayer?.release() } catch (_: Exception) { }
            mediaPlayer = null
        }
        if (!ReminderMode.usesBanner(mode)) reminderController?.hide()
        if (!ReminderMode.usesPin(mode)) {
            blockController?.hide()
            if (stateStore.isBlocked()) stateStore.setBlocked(false)
        }
    }

    /** 暫停輸出而非解除 PIN 鎖定；不清除已累計時間。 */
    private fun suspendReminders() {
        blockController?.hide()
        reminderController?.hide()
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
    }

    private fun playLocalVoice() {
        if (!usageMonitor.isActive() || !rules.isControlEnabled() ||
            !ReminderMode.usesVoice(rules.getProtectionMode())) return
        try {
            if (mediaPlayer == null) {
                mediaPlayer = MediaPlayer.create(applicationContext, R.raw.voice_reminder)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mediaPlayer?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                }
                mediaPlayer?.setOnCompletionListener { 
                    it.release()
                    mediaPlayer = null 
                }
            }
            mediaPlayer?.start()
        } catch (e: Exception) {
            ExecutionLogStore.error("語音播放", e)
            e.printStackTrace()
            mediaPlayer = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        ExecutionLogStore.event("無障礙", "服務建立（尚未代表已連線）")
        rules = RulesStore(this)
        stateStore = DistanceStateStore(this)
        reminderController = ReminderOverlayController(this)
        blockController = BlockOverlayController(this, rules) {
            stateStore.setBlocked(false)
            stateStore.setElapsedSeconds(0)
            blockController?.hide()
        }
        usageMonitor = DeviceUsageMonitor(this) { available ->
            ExecutionLogStore.transition("guard_usage", "控管", if (available) "裝置亮屏且解鎖，控管依原設定運作" else "裝置待機／鎖定，控管提醒暫停")
            if (!available) suspendReminders()
            else {
                if (rules.isControlEnabled() && stateStore.isBlocked() && ReminderMode.usesPin(rules.getProtectionMode())) {
                    blockController?.show()
                }
                // 開機後通常停在鎖定畫面，解鎖時再檢查一次距離偵測。
                tryRestoreDistance("裝置解鎖")
            }
        }
        usageMonitor.start()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        ExecutionLogStore.event("無障礙", "系統已完成服務連線")
        // 連線完成才開始計時；先移除可能殘留的排程，避免重複計時。
        handler.removeCallbacks(timerRunnable)
        handler.postDelayed(timerRunnable, 1000L)
        tryRestoreDistance("無障礙服務連線")
    }

    /**
     * 距離偵測失效時，叫出透明 RestoreActivity 由可見畫面合法啟動服務。
     * 只在「連線」與「解鎖」兩個事件觸發，沒有任何定期檢查。
     */
    private fun tryRestoreDistance(source: String) {
        if (!isConnected || !usageMonitor.isActive()) return
        if (!DistanceRecovery.needsRestore(this)) return
        try {
            startActivity(
                Intent(this, RestoreActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            )
            ExecutionLogStore.event("距離", "偵測到距離偵測未執行（$source），已叫出恢復畫面")
        } catch (error: Exception) {
            ExecutionLogStore.error("叫出恢復畫面", error)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        handler.removeCallbacks(timerRunnable)
        ExecutionLogStore.event("無障礙", "收到解除綁定回呼（原因未確認）")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        syncReminderMode()
        if (!usageMonitor.isActive() || !rules.isControlEnabled()) {
            suspendReminders()
            return
        }
        if (stateStore.isBlocked() && ReminderMode.usesPin(rules.getProtectionMode())) {
            if (blockController?.isShowing() == false) blockController?.show()
        } else {
            if (blockController?.isShowing() == true) blockController?.hide()
        }
    }

    override fun onInterrupt() {
        ExecutionLogStore.event("無障礙", "收到中斷回呼（不等於服務斷線）") 
        // 中斷輸出不永久停止計時迴圈；下次 tick 仍檢查裝置狀態。
        blockController?.hide()
        reminderController?.hide()
        try { mediaPlayer?.release(); mediaPlayer = null } catch (e: Exception) {}
    }
    
    override fun onDestroy() {
        ExecutionLogStore.event("無障礙", "收到服務銷毀回呼（不代表所有程序終止都會觸發）") 
        isConnected = false
        usageMonitor.stop()
        handler.removeCallbacks(timerRunnable)
        blockController?.hide()
        reminderController?.hide()
        try { mediaPlayer?.release(); mediaPlayer = null } catch (e: Exception) {}
        super.onDestroy() 
    }
}