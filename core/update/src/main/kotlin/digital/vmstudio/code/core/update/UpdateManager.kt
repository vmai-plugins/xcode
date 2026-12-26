package digital.vmstudio.code.core.update

import digital.vmstudio.code.core.common.dispatcher.ApplicationScope
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for the self-update flow, shared by every screen that
 * shows it (a dashboard banner and a Settings entry both reflect the same check
 * and the same in-flight download, rather than each running its own).
 *
 * Runs on [ApplicationScope] rather than a ViewModel's scope: a download started
 * from one screen must survive navigating away from it.
 */
@Singleton
class UpdateManager @Inject constructor(
    private val checker: UpdateChecker,
    private val downloader: ApkDownloader,
    private val installer: ApkInstaller,
    @ApplicationScope private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val operation = Mutex()

    fun checkForUpdate() {
        if (!operation.tryLock()) return
        _state.value = UpdateState.Checking
        scope.launch {
            try {
                _state.value = when (val result = checker.checkForUpdate()) {
                    is VmResult.Success -> result.value?.let { info ->
                        UpdateState.Available(info)
                    } ?: UpdateState.UpToDate
                    is VmResult.Failure -> UpdateState.Failed(result.error)
                }
            } catch (cancellation: CancellationException) {
                if (_state.value == UpdateState.Checking) {
                    _state.value = UpdateState.Idle
                }
                throw cancellation
            } catch (exception: Exception) {
                _state.value = UpdateState.Failed(
                    VmError.Unexpected(
                        summary = "Could not check for updates",
                        reason = exception.message,
                        cause = exception,
                    ),
                )
            } finally {
                operation.unlock()
            }
        }
    }

    /** Downloads the update found by the last [checkForUpdate] and installs it. */
    fun downloadAndInstall() {
        if (!operation.tryLock()) return
        val info = (_state.value as? UpdateState.Available)?.info ?: return operation.unlock()
        _state.value = UpdateState.Downloading(info, progress = 0f)
        scope.launch {
            try {
                when (
                    val result = downloader.download(info.apkDownloadUrl, info.apkAssetName) { progress ->
                        _state.value = UpdateState.Downloading(info, progress)
                    }
                ) {
                    is VmResult.Success -> {
                        verifyAndLaunch(UpdateState.ReadyToInstall(info, result.value))
                    }
                    is VmResult.Failure -> _state.value = UpdateState.Failed(result.error)
                }
            } catch (cancellation: CancellationException) {
                if ((_state.value as? UpdateState.Downloading)?.info == info) {
                    _state.value = UpdateState.Available(info)
                }
                throw cancellation
            } catch (exception: Exception) {
                _state.value = UpdateState.Failed(
                    VmError.Unexpected(
                        summary = "Could not download the update",
                        reason = exception.message,
                        cause = exception,
                    ),
                )
            } finally {
                operation.unlock()
            }
        }
    }

    fun retryInstall() {
        if (!operation.tryLock()) return
        val ready = _state.value as? UpdateState.ReadyToInstall ?: return operation.unlock()
        scope.launch {
            try {
                verifyAndLaunch(ready)
            } catch (cancelled: CancellationException) {
                _state.value = ready
                throw cancelled
            } finally {
                operation.unlock()
            }
        }
    }

    private suspend fun verifyAndLaunch(ready: UpdateState.ReadyToInstall) {
        _state.value = UpdateState.Downloading(ready.info, 1f, verifying = true)
        val verified = withContext(Dispatchers.IO) {
            installer.verify(ready.apkFile, ready.info.versionCode)
        }
        if (!verified) {
            runCatching { ready.apkFile.delete() }
            _state.value = UpdateState.Failed(
                VmError.Security(
                    summary = "Update could not be verified",
                    reason = "The APK is missing, invalid, not newer, or has a different package or signing certificate.",
                    suggestedAction = "Check for updates again. Do not install an unverified file.",
                ),
            )
            return
        }
        _state.value = when (val result = installer.install(ready.apkFile)) {
            is VmResult.Failure -> UpdateState.Failed(result.error)
            is VmResult.Success -> ready.copy(needsPermission = result.value == ApkInstaller.Launch.PERMISSION_SETTINGS)
        }
    }

    fun dismiss() {
        if (!operation.tryLock()) return
        try {
            _state.value = UpdateState.Idle
        } finally {
            operation.unlock()
        }
    }
}
