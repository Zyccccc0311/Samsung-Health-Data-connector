package com.shbridge.app

import android.app.Application
import android.content.Context
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime

class BridgeApplication : Application() {

    companion object {
        private const val PREFS_NAME = "bridge_crash_prefs"
        private const val KEY_LAST_CRASH = "last_crash_trace"

        fun getLastCrashTrace(context: Context): String? {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_CRASH, null)
                ?.takeIf { it.isNotBlank() }
        }

        fun clearLastCrashTrace(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LAST_CRASH)
                .apply()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                sw.append("Time: ${LocalDateTime.now()}\n")
                sw.append("Thread: ${thread.name}\n\n")
                throwable.printStackTrace(PrintWriter(sw))
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, sw.toString().take(8000))
                    .commit()
            } catch (_: Throwable) {
                // Ignore persistence errors during crash handling
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }
}
