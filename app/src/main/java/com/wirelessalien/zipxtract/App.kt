/*
 *  Copyright (C) 2023  WirelessAlien <https://github.com/WirelessAlien>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.wirelessalien.zipxtract

import android.app.Application
import android.os.Build
import com.google.android.material.color.DynamicColors
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Apply dynamic color
        DynamicColors.applyToActivitiesIfAvailable(this)
        com.wirelessalien.zipxtract.helper.OngoingTaskManager.init()
        installCrashLogger()
        cleanupOrphanedStateAsync()
    }

    private fun cleanupOrphanedStateAsync() {
        Thread {
            val maxAgeMs = 24L * 60 * 60 * 1000
            val cutoff = System.currentTimeMillis() - maxAgeMs
            try {
                val stagingRoot = File(cacheDir, "open_with_staging")
                stagingRoot.listFiles()?.forEach { child ->
                    if (child.lastModified() < cutoff) {
                        com.wirelessalien.zipxtract.helper.FileUtils.deleteRecursivelySafe(child)
                    }
                }
            } catch (_: Exception) {
            }
            try {
                com.wirelessalien.zipxtract.helper.FileOperationsDao(this).pruneStaleJobs(maxAgeMs)
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun installCrashLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    pw.println("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                    pw.println("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                    pw.println("Thread: ${thread.name}")
                    pw.println()
                    throwable.printStackTrace(pw)
                }
                File(cacheDir, "Crash_Log.txt").writeText(sw.toString())
            } catch (_: Throwable) {
                // Never mask the original crash if logging fails
            } finally {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}