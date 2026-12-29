package io.github.acle6263.quizlens

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(io.github.acle6263.quizlens.data.Prefs.theme(this))
        // 清除旧版私有调试日志中的请求和答案片段。
        runCatching { deleteFile("debug_net.log") }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) { visibleActivities++ }
            override fun onActivityStopped(a: android.app.Activity) { visibleActivities-- }
            override fun onActivityCreated(a: android.app.Activity, state: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_SERVICE,
            "答题服务（常驻）",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持悬浮气泡与屏幕识别能力，系统要求截屏服务必须有常驻通知"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        var visibleActivities = 0
            private set
        const val CHANNEL_SERVICE = "answer_service"
    }
}
