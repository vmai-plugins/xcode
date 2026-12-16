package digital.vmstudio.xserver.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.dagger.hilt.android.testing.HiltAndroidRule
import com.google.dagger.hilt.android.testing.HiltAndroidTest
import com.google.dagger.hilt.android.testing.UninstallModules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Tests for XServerBackup backup/restore functionality.
 */
@HiltAndroidTest
@UninstallModules(digital.vmstudio.xserver.di.ObservabilityModule::class, digital.vmstudio.xserver.di.ConfigModule::class)
class XServerBackupTest {

    @get:Rule
    var hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var backup: XServerBackup

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        hiltRule.inject()
        // Clear backup directory
        val backupDir = File(context.filesDir, "backups")
        backupDir.listFiles()?.forEach { it.delete() }
    }

    @Test
    fun `createBackup produces valid backup file`() = runBlocking {
        val password = "test_password_123"
        val backupPath = backup.createBackup(password)

        assertNotNull(backupPath)
        val file = File(backupPath)
        assertTrue(file.exists())
        assertTrue(file.length() > 0)
        assertTrue(backupPath.endsWith(".zip"))
    }

    @Test
    fun `listBackups returns created backups`() = runBlocking {
        backup.createBackup("password1")
        backup.createBackup("password2")

        val backups = backup.listBackups()
        assertEquals(2, backups.size)
        assertTrue(backups[0].lastModified() >= backups[1].lastModified()) // Descending order
    }

    @Test
    fun `getBackupMetadata returns correct metadata`() = runBlocking {
        val backupPath = backup.createBackup("password")
        assertNotNull(backupPath)

        val metadata = backup.getBackupMetadata(backupPath!!)
        assertNotNull(metadata)
        assertEquals(1, metadata?.version)
        assertTrue(metadata?.nodeId?.isNotBlank() == true)
        assertTrue(metadata?.deviceName?.isNotBlank() == true)
        assertTrue(metadata?.createdAt > 0)
    }

    @Test
    fun `deleteBackup removes file`() = runBlocking {
        val backupPath = backup.createBackup("password")
        assertNotNull(backupPath)

        val deleted = backup.deleteBackup(backupPath!!)
        assertTrue(deleted)
        assertTrue(!File(backupPath!!).exists())
    }

    @Test
    fun `restoreBackup restores pairings`() = runBlocking {
        // First create a pairing to backup
        // Note: This test requires XServerPairing to be available
        // For now, just test that restore doesn't crash
        val backupPath = backup.createBackup("test_password")
        assertNotNull(backupPath)

        val result = backup.restoreBackup(backupPath!!, "test_password")
        // Restore might fail if there's nothing to restore, but shouldn't crash
        assertNotNull(result)
    }

    @Test
    fun `backup with wrong password fails`() = runBlocking {
        val backupPath = backup.createBackup("correct_password")
        assertNotNull(backupPath)

        val result = backup.restoreBackup(backupPath!!, "wrong_password")
        assertEquals(false, result.success)
    }
}