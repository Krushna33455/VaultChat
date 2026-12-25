package com.vaultchat.app

import android.app.Application
import android.content.Intent
import com.vaultchat.app.core.notification.NotificationChannels
import com.vaultchat.app.di.AppContainer
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

class VaultChatApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        installCrashReporter()
        super.onCreate()
        NotificationChannels.createAll(this)
        container = AppContainer(this)
    }

    private fun installCrashReporter() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val trace = runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                "Thread: ${thread.name}\n\n$sw"
            }.getOrDefault(throwable.toString())

            runCatching {
                File(filesDir, "last_crash.txt").writeText(trace)
                val intent = Intent(this, CrashReportActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra(CrashReportActivity.EXTRA_TRACE, trace.take(24_000))
                }
                startActivity(intent)
                exitProcess(1)
            }.onFailure {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
