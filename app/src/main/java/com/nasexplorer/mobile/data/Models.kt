package com.nasexplorer.mobile.data

enum class MediaCategory(val label: String) {
    ALL("Tout"),
    VIDEO("Vidéos"),
    AUDIO("Audio"),
    IMAGE("Photos"),
    DOCUMENT("Docs")
}

enum class SortMode(val label: String) {
    NAME_ASC("Nom A→Z"),
    DATE_DESC("Récents"),
    SIZE_DESC("Taille")
}

enum class PreferredPlayer(val label: String, val packageName: String?) {
    SYSTEM_CHOOSER("Sélecteur Android", null),
    VLC("VLC", "org.videolan.vlc"),
    NOVA("Nova Video Player", "org.courville.nova"),
    MX_PLAYER("MX Player", "com.mxtech.videoplayer.ad"),
    AIMP("AIMP (Audio)", "com.aimp.player")
}

enum class AppThemeMode(val label: String) {
    MIDNIGHT("Nuit Ardoise"),
    OLED_PURE("Noir Pur AMOLED")
}

data class NasServer(
    val id: String,
    val name: String,
    val host: String,
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val discoveredMethod: String = "Manuel",
    val isSaved: Boolean = false
) {
    val isGuest: Boolean
        get() = username.isBlank()
}

data class NasEntry(
    val name: String,
    val smbUrl: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val category: MediaCategory,
    val extension: String
)

data class FavoriteFolder(
    val id: String,
    val label: String,
    val serverId: String,
    val serverHost: String,
    val smbUrl: String
)

object MediaTypeHelper {
    private val VIDEO_EXT = setOf(
        "mkv", "mp4", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "m2ts", "mpg", "mpeg", "iso", "3gp"
    )
    private val AUDIO_EXT = setOf(
        "mp3", "flac", "wma", "aac", "m4a", "ogg", "opus", "wav", "alac", "aiff"
    )
    private val IMAGE_EXT = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif"
    )
    private val DOC_EXT = setOf(
        "pdf", "txt", "md", "csv", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "cbz", "cbr", "epub", "zip", "rar", "7z", "apk"
    )

    fun extensionOf(name: String): String {
        val clean = name.trimEnd('/')
        val dot = clean.lastIndexOf('.')
        if (dot < 0 || dot == clean.lastIndex) return ""
        return clean.substring(dot + 1).lowercase()
    }

    fun categoryOf(name: String, isDirectory: Boolean): MediaCategory {
        if (isDirectory) return MediaCategory.ALL
        return when (extensionOf(name)) {
            in VIDEO_EXT -> MediaCategory.VIDEO
            in AUDIO_EXT -> MediaCategory.AUDIO
            in IMAGE_EXT -> MediaCategory.IMAGE
            in DOC_EXT -> MediaCategory.DOCUMENT
            else -> MediaCategory.ALL
        }
    }

    fun mimeTypeFor(name: String): String {
        return when (extensionOf(name)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            "wmv" -> "video/x-ms-wmv"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wma" -> "audio/x-ms-wma"
            "m4a", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "pdf" -> "application/pdf"
            "txt", "md", "csv" -> "text/plain"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "—"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format("%.2f Go", bytes / gb)
            bytes >= mb -> String.format("%.1f Mo", bytes / mb)
            bytes >= kb -> String.format("%.0f Ko", bytes / kb)
            else -> "$bytes o"
        }
    }
}
