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

package com.wirelessalien.zipxtract.constant

object BroadcastConstants {
    const val ACTION_ARCHIVE_COMPLETE = "ACTION_ARCHIVE_COMPLETE"
    const val EXTRA_DIR_PATH = "dir_path"
    const val ACTION_ARCHIVE_ERROR = "ACTION_ARCHIVE_ERROR"
    const val ACTION_EXTRACTION_COMPLETE = "ACTION_EXTRACTION_COMPLETE"
    const val ACTION_EXTRACTION_ERROR = "ACTION_EXTRACTION_ERROR"
    const val ARCHIVE_NOTIFICATION_CHANNEL_ID = "archive_notification_channel"
    const val EXTRACTION_NOTIFICATION_CHANNEL_ID = "extraction_notification_channel"
    const val DELETE_NOTIFICATION_CHANNEL_ID = "delete_notification_channel"
    const val COPY_MOVE_NOTIFICATION_CHANNEL_ID = "copy_move_notification_channel"
    const val ACTION_EXTRACTION_PROGRESS = "ACTION_EXTRACTION_PROGRESS"
    const val ACTION_ARCHIVE_PROGRESS = "ACTION_ARCHIVE_PROGRESS"
    const val EXTRA_PROGRESS = "progress"
    const val EXTRA_ERROR_MESSAGE = "error_message"

    const val PREFERENCE_EXTRACT_DIR_PATH = "key_extract_path"
    const val PREFERENCE_EXTRACT_CREATE_SUBFOLDER = "key_extract_create_subfolder"
    const val PREFERENCE_ARCHIVE_DIR_PATH = "key_archive_path"
    const val PREFERENCE_OPEN_WITH_EXTRACT_MODE = "key_open_with_extract_mode"
    const val EXTRACT_MODE_DEFAULT_FOLDER = "default_folder"
    const val EXTRACT_MODE_CURRENT_FOLDER = "current_folder"
    const val PREFERENCE_OPEN_WITH_ASK_EXTRACT_PATH = "key_open_with_ask_extract_path"
    const val PREFERENCE_SEND_INTENT_ONLY_ARCHIVE = "key_send_intent_only_archive"
    const val PREFERENCE_SHARED_ARCHIVE_ACTION = "key_shared_archive_action"
    const val SHARED_ARCHIVE_ACTION_ASK = "ask"
    const val SHARED_ARCHIVE_ACTION_EXTRACT_AUTO = "extract_auto"

    const val ACTION_CANCEL_OPERATION = "com.wirelessalien.zipxtract.ACTION_CANCEL_OPERATION"
    const val EXTRA_TARGET_NOTIFICATION_ID = "EXTRA_TARGET_NOTIFICATION_ID"
}

