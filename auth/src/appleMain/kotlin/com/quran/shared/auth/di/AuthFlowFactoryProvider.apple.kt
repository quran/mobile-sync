package com.quran.shared.auth.di

import com.quran.shared.auth.flow.WebSessionCodeAuthFlowFactory

/**
 * Extension to initialize the factory on iOS/Apple platforms.
 * Can be called directly from Swift.
 */
fun AuthFlowFactoryProvider.doInitialize() {
    this.initialize(WebSessionCodeAuthFlowFactory())
}
