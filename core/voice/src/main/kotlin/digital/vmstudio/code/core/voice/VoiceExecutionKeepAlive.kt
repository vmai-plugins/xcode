package digital.vmstudio.code.core.voice

/**
 * Bridges long-running voice listening sessions in `core:voice` to foreground services
 * in `:app`, ensuring Android Doze mode and screen locks do not terminate active
 * microphone / speech recognition sessions.
 */
interface VoiceExecutionKeepAlive {
    fun onListeningStarted()
    fun onListeningStopped()
}