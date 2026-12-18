package com.briqt.moke

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.MokeSessionService
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

class SessionServiceReviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun disconnectingTheLastTransportStopsTheNotificationButKeepsItsLocalRecord() {
        assumeTrue("Session fixtures belong on the dedicated emulator", Build.MODEL.contains("sdk_gphone"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = (context.applicationContext as MokeApplication).sessions
        assumeTrue("This isolated check requires no live test sessions", manager.sessions.value.none { it.alive.value })
        compose.setContent { MokeTheme { Text("后台连接状态检查") } }
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        lateinit var session: TermSession
        var created = false
        try {
            instrumentation.runOnMainSync {
                session = manager.open(Host(id = "service-review-fixture", host = "fixture.invalid"))
                created = true
                ContextCompat.startForegroundService(context, Intent(context, MokeSessionService::class.java))
            }
            await { notifications.activeNotifications.any { it.id == 1001 } }
            val shown = notifications.activeNotifications.single { it.id == 1001 }.notification
            assertEquals(context.getString(R.string.app_name), shown.extras.getString(Notification.EXTRA_TITLE))
            session.session.onTransportFinished(0)
            await { !session.alive.value && notifications.activeNotifications.none { it.id == 1001 } }
            assertSame("Disconnecting must preserve the reconnect entry", session, manager.get(session.id))
        } finally {
            if (created) instrumentation.runOnMainSync { manager.close(session.id) }
            context.stopService(Intent(context, MokeSessionService::class.java))
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("Expected service state was not reached", condition())
    }
}
