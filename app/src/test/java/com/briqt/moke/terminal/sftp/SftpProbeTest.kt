package com.briqt.moke.terminal.sftp

import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class SftpProbeTest {
    @Test
    fun `只有明确不存在才返回空`() {
        assertEquals("existing", statOrMissing { "existing" })
        for (code in listOf(StatusCode.NO_SUCH_FILE, StatusCode.NO_SUCH_PATH)) {
            assertNull(statOrMissing<String> { throw SFTPException(code, "missing") })
        }
    }

    @Test
    fun `权限与断网探测错误不能跳过覆盖确认`() {
        val errors = listOf(
            SFTPException(StatusCode.PERMISSION_DENIED, "denied"),
            SFTPException(StatusCode.CONNECITON_LOST, "lost"),
            IOException("network failed"),
        )
        for (error in errors) {
            val result = runCatching { statOrMissing<String> { throw error } }
            assertSame(error, result.exceptionOrNull())
        }
    }
}
