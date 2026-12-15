package com.example.myapplication12.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.myapplication12.R

/** Shared by the player, lock screen and media notification. */
object CoverArt {
    @Volatile private var cached: Bitmap? = null

    fun placeholderBitmap(context: Context): Bitmap = cached ?: synchronized(this) {
        cached ?: BitmapFactory.decodeResource(context.resources, R.drawable.album_fallback).also { cached = it }
    }
}
