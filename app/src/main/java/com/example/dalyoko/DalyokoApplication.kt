package com.example.dalyoko

import android.app.Application

class DalyokoApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        AppContextHolder.install(this)
        container = AppContainer(this)
        container.chatQueueDrainer.start()
    }
}
