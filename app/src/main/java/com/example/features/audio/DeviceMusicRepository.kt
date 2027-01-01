package com.example.features.audio

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat

/**
 * Queries Android's Music API ([MediaStore.Audio.Media.EXTERNAL_CONTENT_URI]) for all
 * device music sorted newest to oldest (`DATE_ADDED DESC`), and automatically re-syncs
 * via a [ContentObserver] whenever music files are added, deleted, or modified.
 */
class DeviceMusicRepository(private val context: Context) {

    private var observer: ContentObserver? = null

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun queryAllMusicNewestFirst(): List<DeviceMusicItem> {
        if (!hasAudioPermission()) return emptyList()

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.MIME_TYPE
        )
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC, ${MediaStore.Audio.Media._ID} DESC"

        val results = mutableListOf<DeviceMusicItem>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val displayCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val duration = cursor.getLong(durCol)
                    val size = cursor.getLong(sizeCol)
                    if (size <= 0L) continue
                    val rawTitle = cursor.getString(titleCol).orEmpty().trim()
                    val displayName = cursor.getString(displayCol).orEmpty().trim()
                    val title = rawTitle.ifBlank { displayName.substringBeforeLast('.') }.ifBlank { "Audio #$id" }
                    val rawArtist = cursor.getString(artistCol).orEmpty().trim()
                    val artist = if (rawArtist.isBlank() || rawArtist == "<unknown>") "Device Audio" else rawArtist
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    results.add(
                        DeviceMusicItem(
                            id = id,
                            contentUriString = contentUri.toString(),
                            title = title,
                            artist = artist,
                            durationMs = duration.coerceAtLeast(0L),
                            sizeBytes = size,
                            dateAddedSec = cursor.getLong(dateCol),
                            mimeType = cursor.getString(mimeCol) ?: "audio/*"
                        )
                    )
                }
            }
        }
        return results
    }

    fun startAutoSync(onChanged: () -> Unit) {
        if (observer != null) return
        val newObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                onChanged()
            }
        }
        observer = newObserver
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                true,
                newObserver
            )
        }
    }

    fun stopAutoSync() {
        val current = observer ?: return
        observer = null
        runCatching {
            context.contentResolver.unregisterContentObserver(current)
        }
    }
}
