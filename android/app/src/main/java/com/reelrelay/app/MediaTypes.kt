package com.reelrelay.app

/**
 * MIME type used when a finished file is published to MediaStore.
 *
 * MediaStore appends the default extension of a MIME type when it does not
 * match the display name. `text/plain` therefore turned `Song.lrc` into
 * `Song.lrc.txt`. The types below either have no default extension or one that
 * matches the file, so the exact sidecar name survives on every Android
 * version.
 */
internal fun mediaMimeType(fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return when (extension) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "opus", "ogg" -> "audio/ogg"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "lrc" -> "application/octet-stream"
        "srt" -> "application/x-subrip"
        "vtt" -> "text/vtt"
        else -> "application/octet-stream"
    }
}
