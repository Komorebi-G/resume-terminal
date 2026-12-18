package com.briqt.moke

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.Host
import com.briqt.moke.ui.FilesScreen
import com.briqt.moke.ui.FilesUiState
import com.briqt.moke.ui.UploadConflict
import com.briqt.moke.ui.UploadTarget
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Check the real native confirmation dialog identifies the destination bound to the upload. */
class FilesDestinationReviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun confirmationDisplaysTheOriginalDestinationAfterTheDirectoryChanges() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val host = Host(label = "开发主机", host = "fixture.invalid")
        val target = UploadTarget(host, "/home/fixture/原目标目录")
        val conflict = UploadConflict(emptyList(), listOf("重要文件.txt"), target)
        var confirmed: UploadTarget? = null
        compose.setContent {
            MokeTheme {
                FilesScreen(state = FilesUiState(host, "/home/fixture/当前目录"), tasks = emptyList(),
                    sort = FilesSort.NAME, showHidden = false, hasDownloadDir = true,
                    onNavigate = {}, onUp = {}, onRefresh = {}, onGoto = {}, onMkdir = {},
                    onSort = {}, onShowHidden = {}, onUpload = {}, overwrite = conflict,
                    onOverwriteConfirm = { confirmed = conflict.target }, onOverwriteCancel = {},
                    onDownload = {}, onPickDownloadDir = {}, onSendToTerminal = null,
                    onClearError = {}, onTaskResume = {}, onTaskCancel = {}, onTaskRemove = {},
                    onClearFinished = {}, onBack = {})
            }
        }
        compose.onNodeWithText("开发主机 · /home/fixture/原目标目录").assertIsDisplayed()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(context.getExternalFilesDir(null), "review-upload-destination.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        compose.onNodeWithText(context.getString(R.string.files_overwrite_confirm)).performClick()
        assertSame(target, confirmed)
    }
}
