package com.example.di

import android.content.Context
import com.example.data.MeshRepository
import com.example.network.MeshKtorServer
import com.example.network.MeshSyncEngine
import com.example.network.TsnetNodeManager
import com.example.network.WebSocketHub
import kotlinx.serialization.json.Json

class MeshContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = true
    }

    val wsHub = WebSocketHub(json)
    val repository = MeshRepository(appContext, json, wsHub)
    val tsnetManager = TsnetNodeManager(appContext, json)
    val syncEngine = MeshSyncEngine(repository, tsnetManager, wsHub)
    val ktorServer = MeshKtorServer(repository, tsnetManager, syncEngine, wsHub, json)
}
