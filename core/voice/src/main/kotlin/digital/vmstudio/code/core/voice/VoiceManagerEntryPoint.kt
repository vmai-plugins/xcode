package digital.vmstudio.code.core.voice

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Exposes [VoiceManager] to Composables that cannot use field injection
 * (only ViewModels can). Obtain it with:
 *
 * ```
 * EntryPointAccessors.fromApplication(context, VoiceManagerEntryPoint::class.java).voiceManager()
 * ```
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface VoiceManagerEntryPoint {
    fun voiceManager(): VoiceManager
}