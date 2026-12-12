package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class WearActivity : FlutterFragmentActivity() {
    private var bluetoothReply: MethodChannel.Result? = null
    private var fallPermissionReply: (() -> Unit)? = null
    private val fallPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        finishFallPermissions()
    }

    internal fun requestFallPermissions(finish: () -> Unit) {
        if (!hasWindowFocus() || isFinishing || fallPermissionReply != null) {
            finish()
            return
        }
        fallPermissionReply = finish
        try {
            fallPermissions.launch(buildList {
                add(Manifest.permission.ACTIVITY_RECOGNITION)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.toTypedArray())
        } catch (_: Exception) {
            finishFallPermissions()
        }
    }

    private fun finishFallPermissions() {
        val original = fallPermissionReply
        fallPermissionReply = null
        original?.invoke()
    }

    private val bluetoothPrompt = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        bluetoothReply?.success(it.resultCode == Activity.RESULT_OK)
        bluetoothReply = null
        WearRuntime.refresh(this)
    }

    internal fun enableBluetooth(reply: MethodChannel.Result) {
        if (bluetoothReply != null || !hasWindowFocus() || isFinishing) {
            reply.success(false)
            return
        }
        bluetoothReply = reply
        try {
            bluetoothPrompt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: ActivityNotFoundException) {
            finishBluetoothPrompt()
        } catch (_: SecurityException) {
            finishBluetoothPrompt()
        }
    }

    private fun finishBluetoothPrompt() {
        bluetoothReply?.success(false)
        bluetoothReply = null
    }

    override fun provideFlutterEngine(context: Context): FlutterEngine =
        WearRuntime.engine(context)

    override fun shouldDestroyEngineWithHost(): Boolean = false

    override fun onStart() {
        super.onStart()
        WearRuntime.attach(this)
    }

    override fun onPostResume() {
        super.onPostResume()
        WearRuntime.refresh(this)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) &&
            event.actionMasked == MotionEvent.ACTION_SCROLL && hasWindowFocus()) {
            val rotation = event.getAxisValue(MotionEvent.AXIS_SCROLL)
            val pixels = -rotation * ViewConfiguration.get(this).scaledVerticalScrollFactor
            if (pixels.isFinite() && pixels != 0f) {
                WearRuntime.rotary(this, pixels / resources.displayMetrics.density)
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        WearRuntime.fallWindowDestroyed(this)
        finishFallPermissions()
        finishBluetoothPrompt()
        super.onDestroy()
    }

    override fun onStop() {
        WearRuntime.detach(this)
        super.onStop()
    }
}
