package com.example

import android.app.Application
import com.example.di.MeshContainer

class MeshChatApplication : Application() {
    lateinit var container: MeshContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = MeshContainer(this)
    }
}
