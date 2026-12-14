// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.file_transfer

object FilePolicy {
    const val limit = 512L * 1024 * 1024 // KEEP IN SYNC: deploy/bin/rtime_mobile_files.py and tools/file_mailbox.py limits/chunk
    const val chunk = 256 * 1024
    const val budget = 4L * 1024 * 1024 * 1024
    const val retention = 7L * 86400 * 1000
    fun name(value: String): String {
        require(value.isNotBlank() && value.trim()==value && value.length<=180 && value !in setOf(".","..") &&
            value.none { it<' ' || it=='/' || it=='\\' || it=='\u007f' }) { "invalid_file_name" }
        return value
    }
    fun identity(value: String): String { require(Regex("[a-f0-9]{32}").matches(value)); return value }
}
