package com.borgorninja.ariadroid

import android.app.Application
import com.borgorninja.ariadroid.service.AriaDroidCoordinator

class AriaDroidApp : Application() {
    val coordinator: AriaDroidCoordinator by lazy { AriaDroidCoordinator(this) }
}
