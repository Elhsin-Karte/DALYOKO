package com.example.dalyoko

import android.content.Context

object AppContextHolder {
    @Volatile
    private var application: Context? = null

    fun install(context: Context) {
        application = context.applicationContext
    }

    fun require(): Context =
        application ?: error("Application context is not initialized")
}
