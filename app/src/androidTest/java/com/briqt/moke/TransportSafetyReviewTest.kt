package com.briqt.moke

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.MokeTransferService
import com.briqt.moke.terminal.MoshTransport
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

class TransportSafetyReviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun closingMoshTwiceDoesNotSubmitToItsStoppedWriter() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val transport = MoshTransport(Host(host = "fixture.invalid"), instrumentation.targetContext)
        instrumentation.runOnMainSync {
            transport.close()
            transport.close()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun serviceStartAfterTheTransferQueueEmptiesDoesNotCrash() {
        assumeTrue("Service fixtures belong on the dedicated emulator", Build.MODEL.contains("sdk_gphone"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue("No active user transfers may be interrupted", (context.applicationContext as MokeApplication).transfers.tasks.value.none { it.active })
        compose.setContent { MokeTheme { Text("文件传输状态检查") } }
        val intent = Intent(context, MokeTransferService::class.java)
        try {
            instrumentation.runOnMainSync { ContextCompat.startForegroundService(context, intent) }
            Thread.sleep(200)
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && activityManager.getRunningServices(100)
                    .any { it.service.className == MokeTransferService::class.java.name }) Thread.sleep(20)
            assertTrue(activityManager.getRunningServices(100).none { it.service.className == MokeTransferService::class.java.name })
            assertTrue(notifications.activeNotifications.none { it.id == 1002 })
        } finally {
            context.stopService(intent)
        }
    }
}
