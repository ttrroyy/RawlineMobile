package app.rawline.mobile.deploy

import org.junit.Assert.*
import org.junit.Test

/** The guard scripts are the desktop's, character for character in what they do; the shell runs are tested there. */
class QwdttDeployGuardTest {
    @Test fun foreignProbeAnswerIsParsedStrictly() {
        assertEquals(true, DeployProtocol.qwdttForeign("x\nQWDTT_FOREIGN=1\n"))
        assertEquals(false, DeployProtocol.qwdttForeign("QWDTT_FOREIGN=0"))
        assertNull(DeployProtocol.qwdttForeign("sudo: a password is required"))
        assertTrue(DeployProtocol.qwdttForeignProbe("/tmp/root'x").startsWith("p='/tmp/root'\"'\"'x'\n"))
    }
    @Test fun wdttPlusLeavesQwdttAlone() = kotlinx.coroutines.runBlocking {
        fun ops(answer: String, seen: MutableList<String> = mutableListOf()) = WdttPlusDeployOps { command, _ ->
            seen += command
            when {
                "WDTT_QWDTT_KEPT" in command -> "WDTT_QWDTT_KEPT=/var/backups/rawline-qwdtt-access"
                "WDTT_QWDTT=server" in command -> "WDTT_QWDTT=$answer"
                else -> listOf("STANDALONE_MANAGED", "ANDROID_DEPLOY_MANAGED", "LEGACY_ANDROID_DEPLOY_CANDIDATE", "ANDROID_DATA_PRESERVED",
                    "INCOMPLETE_ANDROID_DEPLOY_CANDIDATE", "INSTALL_TRACE").joinToString("\n") { "WDTT_$it=0" }
            }
        }
        val refusal = runCatching { ops("server").withoutQwdtt(DeploymentOwnership.LegacyAndroidDeploy, true) }.exceptionOrNull()
        assertEquals(DeployProtocol.WDTT_PLUS_QWDTT_REFUSAL, refusal?.message)
        assertEquals(DeploymentOwnership.NoInstall, ops("left").withoutQwdtt(DeploymentOwnership.IncompleteAndroidDeploy, true))
        assertEquals(DeploymentOwnership.IncompleteAndroidDeploy, ops("left").withoutQwdtt(DeploymentOwnership.IncompleteAndroidDeploy, false))
        assertEquals(DeploymentOwnership.LegacyAndroidDeploy, ops("none").withoutQwdtt(DeploymentOwnership.LegacyAndroidDeploy, true))
        assertNotNull(runCatching { ops("?").withoutQwdtt(DeploymentOwnership.LegacyAndroidDeploy, true) }.exceptionOrNull())
        val asked = mutableListOf<String>()
        assertEquals(DeploymentOwnership.AndroidDeploy, ops("server", asked).withoutQwdtt(DeploymentOwnership.AndroidDeploy, true))
        assertTrue(asked.isEmpty())
        assertTrue(DeployProtocol.wdttPlusQwdttProbe().contains("\n  printf 'WDTT_QWDTT=left\\n'\n"))
    }
    @Test fun guardedInstallKeepsTheOldServerUntilTheNewOneConfirms() {
        val script = DeployProtocol.qwdttGuardedInstall("env A=1 bash /tmp/deploy.sh install")
        assertTrue(script.contains("env A=1 bash /tmp/deploy.sh install 2>&1 | tee \"\$log\""))
        assertTrue(script.indexOf("cp -p \"\$bin\" \"\$keep/wdtt-server\"") < script.indexOf("/tmp/deploy.sh install"))
        assertTrue(script.contains("grep -q WDTT_DEPLOY_OK"))
        assertTrue(DeployProtocol.qwdttInstallFailure(1, "WDTT_RESTORED=1").contains("восстановлен"))
        assertTrue(DeployProtocol.qwdttInstallFailure(70, "WDTT_BACKUP_FAILED=1").contains("не начиналась"))
    }
}
