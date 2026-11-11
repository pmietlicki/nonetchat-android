package fr.pmietlicki.nonetchat

import android.content.Context
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun provideFlutterEngine(context: Context): FlutterEngine = DiscoveryRuntime.forUi(context)
    override fun shouldDestroyEngineWithHost(): Boolean = false
    override fun onResume() {
        super.onResume()
        DiscoveryRuntime.radiosChanged()
    }
}
