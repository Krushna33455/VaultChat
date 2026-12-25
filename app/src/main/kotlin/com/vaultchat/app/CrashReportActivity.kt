package com.vaultchat.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Fallback diagnostic screen launched in an isolated `:crash` process if an unexpected
 * uncaught exception occurs on device, letting testers copy the exact stack trace.
 */
class CrashReportActivity : Activity() {

    companion object {
        const val EXTRA_TRACE = "extra_crash_trace"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent?.getStringExtra(EXTRA_TRACE) ?: "No crash trace available."
        val header = "VaultChat v${BuildConfig.VERSION_NAME} • Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n\n"
        val fullReport = header + trace

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(40, 80, 40, 40)
        }

        val title = TextView(this).apply {
            text = "VaultChat Diagnostic Crash Log"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#D93025"))
            setPadding(0, 0, 0, 20)
        }
        root.addView(title)

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 20)
        }

        val copyBtn = Button(this).apply {
            text = "Copy Log"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("VaultChat Crash", fullReport))
                Toast.makeText(this@CrashReportActivity, "Crash log copied", Toast.LENGTH_SHORT).show()
            }
        }
        val restartBtn = Button(this).apply {
            text = "Restart App"
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage(packageName)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    startActivity(launch)
                }
                finish()
            }
        }
        buttonRow.addView(copyBtn)
        buttonRow.addView(restartBtn)
        root.addView(buttonRow)

        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = fullReport
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#111B21"))
            setTextIsSelectable(true)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        setContentView(root)
    }
}
