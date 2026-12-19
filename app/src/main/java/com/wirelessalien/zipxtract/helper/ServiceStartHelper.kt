/*
 *  Copyright (C) 2026  WirelessAlien <https://github.com/WirelessAlien>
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

package com.wirelessalien.zipxtract.helper

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.wirelessalien.zipxtract.R

object ServiceStartHelper {
    fun startForegroundServiceSafely(context: Context, intent: Intent): Boolean {
        return try {
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is SecurityException) {
                Log.w("ServiceStartHelper", "Foreground service start not allowed", e)
                val appCtx = context.applicationContext
                val showToast = Runnable {
                    Toast.makeText(
                        appCtx,
                        appCtx.getString(R.string.fgs_start_not_allowed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    showToast.run()
                } else {
                    Handler(Looper.getMainLooper()).post(showToast)
                }
                false
            } else {
                throw e
            }
        }
    }
}
