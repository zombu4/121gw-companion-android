// The application object: it owns the MeterController (and with it the Bluetooth link, the recording and the loops), so
// they live as long as the process, not as long as the screen.  The foreground service (MeterService) keeps the process
// alive while the connection is wanted or a recording runs.

package io.github.zombu4.meter121

import android.app.Application
import io.github.zombu4.meter121.model.AppInfo
import io.github.zombu4.meter121.model.MeterController

class MeterApplication : Application() {
    lateinit var meter: MeterController
        private set

    override fun onCreate() {
        super.onCreate()
        AppInfo.init(this)
        meter = MeterController(this)
    }
}
