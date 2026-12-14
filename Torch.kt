package com.apple.siri.clean

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

/** Фонарик: включить / выключить / переключить, с проверкой, что вспышка реально сменила состояние. */
object Torch {
    enum class Status { OK, NO_FLASH, BUSY, FAILED }
    data class Outcome(val status: Status, val on: Boolean)

    private val state = ConcurrentHashMap<String, Boolean>()
    private var registered = false

    private fun manager(ctx: Context) = ctx.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** Колбэк сразу присылает текущее состояние вспышки и потом следит за ним (в т.ч. если выключили из шторки). */
    private fun track(cm: CameraManager) {
        if (registered) return
        registered = true
        try {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { state[cameraId] = enabled }
                override fun onTorchModeUnavailable(cameraId: String) { state.remove(cameraId) }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) { registered = false }
    }

    /** Камера со вспышкой: сначала задняя. */
    private fun flashId(cm: CameraManager): String? {
        val withFlash = cm.cameraIdList.filter {
            try { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } catch (_: Exception) { false }
        }
        val back = withFlash.firstOrNull {
            try { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } catch (_: Exception) { false }
        }
        return back ?: withFlash.firstOrNull()
    }

    /** want = true включить, false выключить, null переключить. */
    suspend fun set(ctx: Context, want: Boolean?): Outcome {
        val cm = manager(ctx)
        val id = try { flashId(cm) } catch (_: Exception) { null }
        if (id == null) return Outcome(Status.NO_FLASH, false)
        track(cm)
        delay(150)   // дать колбэку прислать текущее состояние (нужно для «переключи»)
        val target = want ?: !(state[id] ?: false)
        return try {
            cm.setTorchMode(id, target)
            var waited = 0
            while (waited < 900 && state[id] != target) { delay(100); waited += 100 }
            val now = state[id]
            // now == null: система не прислала состояние, но и ошибки не было: считаем успехом
            if (now == null || now == target) Outcome(Status.OK, target) else Outcome(Status.FAILED, now)
        } catch (e: CameraAccessException) {
            val busy = e.reason == CameraAccessException.CAMERA_IN_USE || e.reason == CameraAccessException.MAX_CAMERAS_IN_USE
            Outcome(if (busy) Status.BUSY else Status.FAILED, false)
        } catch (_: Exception) {
            Outcome(Status.FAILED, false)
        }
    }
}
