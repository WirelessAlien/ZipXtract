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

import android.content.SharedPreferences
import androidx.fragment.app.FragmentActivity
import com.wirelessalien.zipxtract.fragment.DonationFragment

object SupportPromptDelegate {
    fun maybeShow(
        activity: FragmentActivity,
        sharedPreferences: SharedPreferences,
        hasStoragePermissions: Boolean
    ) {
        val savedVersionPreference = sharedPreferences.getInt("donation_dialog_version1", 1)
        if (hasStoragePermissions && savedVersionPreference == 1) {
            val fm = activity.supportFragmentManager
            if (fm.findFragmentByTag("donationFragment") == null) {
                DonationFragment().show(fm, "donationFragment")
            }
        }
    }
}
