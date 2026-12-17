package music.tune.android

import android.content.Context
import android.hardware.*

internal class ShakeGate {
    private var last = -3000L
    private var first = 0L
    private var count = 0
    private var direction = 0f
    private var fired = -3000L
    fun accept(t: Long, x: Float, y: Float, z: Float): Boolean {
        if (t - fired < 2400 || t - last < 65 || x*x+y*y+z*z < 430f) return false
        val axis = if (kotlin.math.abs(x) > kotlin.math.abs(y)) x else y
        if (kotlin.math.abs(axis) < 14f) return false
        if (t - first > 670 || count == 0) { first = t; count = 0 }
        if (count > 0 && axis * direction >= 0) return false
        last = t
        direction = axis
        if (++count < 3) return false
        count = 0
        fired = t
        return true
    }
}
internal class WaveShake(context: Context, private val action: () -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private var enabled = false
    private var gate = ShakeGate()
    fun listen(on: Boolean) {
        if (on == enabled) return
        enabled = on
        if (!on) { manager?.unregisterListener(this); gate = ShakeGate(); return }
        manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }
    override fun onSensorChanged(e: SensorEvent) {
        if (enabled && gate.accept(e.timestamp/1000000, e.values[0], e.values[1], e.values[2])) action()
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
