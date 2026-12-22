package com.loclab.freelocation.cell

import android.content.Context
import android.net.Uri
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

/** 离线基站库的导入/清空，在 App 级协程里跑，离开页面也不会中断。 */
object CellDataImporter {

    sealed class State {
        object Idle : State()
        data class Running(val imported: Int) : State()
        data class Done(val imported: Int, val total: Long) : State()
        data class Failed(val reason: String) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    fun import(context: Context, uri: Uri) {
        if (_state.value is State.Running) return
        val app = context.applicationContext
        _state.value = State.Running(0)
        AppDispatchers.appScope.launch {
            val cfg = CellDataConfig(app)
            val db = OfflineCellDatabase(app)
            try {
                val n = app.contentResolver.openInputStream(uri)?.use { input ->
                    db.importCsv(input, cfg.parsedMccFilter()) { _state.value = State.Running(it) }
                } ?: throw FileNotFoundException()
                val total = db.count()
                cfg.offlineCount = total
                _state.value = State.Done(n, total)
            } catch (e: Exception) {
                _state.value = State.Failed(e.javaClass.simpleName)
            } finally {
                db.close()
                CellTowerResolver.reload()
            }
        }
    }

    fun clear(context: Context, onDone: () -> Unit) {
        val app = context.applicationContext
        AppDispatchers.appScope.launch {
            val db = OfflineCellDatabase(app)
            try {
                db.clear()
            } catch (e: android.database.SQLException) {
                _state.value = State.Failed(e.javaClass.simpleName)
            } finally {
                db.close()
            }
            CellDataConfig(app).offlineCount = 0L
            CellTowerResolver.reload()
            if (_state.value !is State.Failed) _state.value = State.Idle
            withContext(AppDispatchers.main) { onDone() }
        }
    }
}
