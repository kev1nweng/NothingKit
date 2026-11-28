package io.github.kev1nweng.nothingkit.ui

import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Holds the framework binder once LSPosed 2 / Vector connects to the module app. */
object FrameworkState {
    private val _service = MutableStateFlow<XposedService?>(null)
    val service: StateFlow<XposedService?> = _service.asStateFlow()

    private var initialized = false

    fun init() {
        if (initialized) return
        initialized = true
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                _service.value = service
            }

            override fun onServiceDied(service: XposedService) {
                if (_service.value === service) _service.value = null
            }
        })
    }
}
