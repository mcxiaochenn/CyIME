package com.kingzcheung.xime.speech

import android.content.Context
import com.kingzcheung.xime.model.DefaultModelInstaller
import com.kingzcheung.xime.model.ModelInfo
import com.kingzcheung.xime.model.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * TinyASR 的共享组件（silero_vad.onnx + tinylid.bin）跟着任一语言包走：语言包下好时一起下。
 *
 * VAD 是 tinyasr_load 的必填输入（缺它报 "no VAD model"），不能省；tinylid 只在设置里打开自动语种时用。
 * 用户在模型管理里手动删过就不再补（[DefaultModelInstaller.isHandled]）。
 */
object TinyAsrSharedPack {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 任一 TinyASR 语言包装好以后（[ModelManager] 调用）：共享组件没装就排队并马上开始下载。 */
    internal fun afterInstall(context: Context, model: ModelInfo) {
        if (!SpeechModelCatalog.isTinyAsrPack(model.id)) return
        val app = context.applicationContext ?: context
        // 下载器、队列和它记的「删掉了、处理过」都只在主进程里算数；别的进程叫进来会和主进程抢同一批文件。
        if (!DefaultModelInstaller.isMainProcess(app)) return
        val shared = ModelManager.getModel(SpeechModelCatalog.TINYASR_SHARED) ?: return
        if (ModelManager.isModelDownloaded(app, shared)) return
        if (DefaultModelInstaller.isHandled(app, shared.id)) return
        DefaultModelInstaller.requestGuided(app, setOf(shared.id), allowMetered = false)
        // 用移动数据时只排队，等 Wi-Fi 由队列来下（和别的默认模型一样，不悄悄用流量）。
        if (!DefaultModelInstaller.meteredAllowed(app)) return
        scope.launch {
            ModelManager.loadFromRemote(app)
            val fresh = ModelManager.getModel(SpeechModelCatalog.TINYASR_SHARED) ?: return@launch
            if (ModelManager.isModelDownloaded(app, fresh)) return@launch
            ModelManager.downloadModelInBackground(app, fresh, version = fresh.resolvedVersion(), onlyIfDefaultPending = true)
        }
    }
}
