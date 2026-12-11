package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.sftp.model.RemoteFileEntry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAccessCheckTest {
    @Test
    fun `backend access question uses the built in folder check`() {
        assertTrue(isWorkspaceAccessQuestion("can you see it's backend on our vps?"))
        assertTrue(isWorkspaceAccessQuestion("Could you locate its backend directory on the server?"))
        assertTrue(isWorkspaceAccessQuestion("Can you see my VPS folder?"))
        assertFalse(isWorkspaceAccessQuestion("Can you see its backend on our VPS and restart it?"))
        assertFalse(isWorkspaceAccessQuestion("Check my VPS for failing jobs"))
    }

    @Test
    fun `verification lists only the selected folder and exposes recognized visible markers`() = runTest {
        val files = mockk<RemoteFileSystem>()
        val wordpress = mockk<RemoteFileEntry> {
            every { name } returns "wp-admin"
            every { isHidden } returns false
        }
        val hidden = mockk<RemoteFileEntry> { every { isHidden } returns true }
        coEvery { files.list("saved-server", "/site", any()) } returns VmResult.Success(listOf(wordpress, hidden))

        val (verified, message) = verifySftpWorkspace(files, "saved-server", "/site", "Production")
        assertTrue(verified)
        assertTrue(message.contains("wp-admin"))
        assertTrue(message.contains("1 visible entries"))
        coVerify(exactly = 1) { files.list("saved-server", "/site", any()) }
    }

    @Test
    fun `virtual folders do not touch SFTP and access errors stay visible`() = runTest {
        val files = mockk<RemoteFileSystem>()
        assertFalse(verifySftpWorkspace(files, "saved-server", "/github/org/project", "Production").first)
        coVerify(exactly = 0) { files.list(any(), any(), any()) }
        coEvery { files.list("saved-server", "/site", any()) } returns VmResult.Failure(VmError.Network(summary = "SSH disconnected"))
        val (verified, message) = verifySftpWorkspace(files, "saved-server", "/site", "Production")
        assertFalse(verified)
        assertTrue(message.contains("SSH disconnected"))
    }
}
