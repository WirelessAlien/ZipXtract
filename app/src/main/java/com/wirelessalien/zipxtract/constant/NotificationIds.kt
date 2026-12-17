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

package com.wirelessalien.zipxtract.constant

/**
 * Centralized notification IDs with non-overlapping strides (stride of 10 per service)
 * so completion/error/limit notifications never collide with another service's foreground notification.
 */
object NotificationIds {
    const val ARCHIVE_7Z_BASE = 100
    const val ARCHIVE_SPLIT_ZIP_BASE = 110
    const val ARCHIVE_TAR_BASE = 120
    const val ARCHIVE_ZIP_BASE = 130
    const val COMPRESS_CS_BASE = 140
    const val EXTRACT_ARCHIVE_BASE = 150
    const val EXTRACT_CS_BASE = 160
    const val EXTRACT_MULTIPART_7Z_BASE = 170
    const val EXTRACT_MULTIPART_ZIP_BASE = 180
    const val EXTRACT_RAR_BASE = 190
    const val DELETE_FILES_BASE = 200
    const val UPDATE_7Z_BASE = 210
    const val COPY_MOVE_BASE = 220
}
