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

package com.wirelessalien.zipxtract.viewmodel

import androidx.lifecycle.ViewModel
import com.wirelessalien.zipxtract.helper.TailLogBuffer

class ExtractionProgressViewModel : ViewModel() {
    val logBuffer = TailLogBuffer(maxLines = 100)
    var progress: Int = 0
    var isIndeterminate: Boolean = false
    var indeterminateOnComplete: Boolean = false
    var isDialogVisible: Boolean = false
    var isLogExpanded: Boolean = false
    var initialText: String? = null
}
