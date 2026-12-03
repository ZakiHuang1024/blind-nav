package nav.blind.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-4：健康状态机。模型缺失永不 ACTIVE；无帧 3 秒降级；连续出错降级；恢复回 ACTIVE；
 * 降级/恢复只通知一次。
 */
class ProtectionHealthTest {

    @Test
    fun beforeCameraRequest_staysStoppedThroughWatchdog() {
        val health = ProtectionHealth(noFrameTimeoutMs = 3_000)
        var changes = 0
        health.onChanged = { changes++ }

        health.tick(100_000)

        assertEquals(ProtectionState.STOPPED, health.snapshot.state)
        assertEquals("未请求相机", health.snapshot.detail)
        assertFalse(health.isProtectionActive)
        assertEquals(0, changes)
    }

    @Test
    fun cameraRequestedWithoutAnyFrame_degradesAtThreshold() {
        val health = ProtectionHealth(noFrameTimeoutMs = 3_000)
        health.start(1_000)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)

        health.tick(3_999)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)

        health.tick(4_001)
        assertEquals(ProtectionState.NO_FRAMES, health.snapshot.state)
    }

    @Test
    fun modelMissing_neverActive() {
        val health = ProtectionHealth()
        health.start(0)
        health.onModelMissing(10)
        health.onFrameOk(20)
        health.tick(100_000)
        assertFalse(health.isProtectionActive)
        assertEquals(ProtectionState.MODEL_FAILED, health.snapshot.state)
    }

    @Test
    fun modelFailureBeforeCameraRequest_isReportedOnlyAfterMonitoringStarts() {
        val health = ProtectionHealth()
        var changes = 0
        health.onChanged = { changes++ }
        health.onModelMissing(10)
        assertEquals(ProtectionState.STOPPED, health.snapshot.state)
        assertEquals(0, changes)

        health.start(20)
        assertEquals(ProtectionState.MODEL_FAILED, health.snapshot.state)
        assertEquals(1, changes)
    }

    @Test
    fun noFrames_degradeAfterThreeSeconds_thenRecover() {
        val health = ProtectionHealth(noFrameTimeoutMs = 3_000)
        health.start(0)
        health.onFrameOk(1_000)

        health.tick(3_000)                       // 才 2 秒，还算正常
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)

        health.tick(4_500)                       // 3.5 秒没帧
        assertEquals(ProtectionState.NO_FRAMES, health.snapshot.state)

        health.onFrameOk(5_000)                  // 恢复帧
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)
    }

    @Test
    fun consecutiveInferenceErrors_degradeOnce_thenRecover() {
        val health = ProtectionHealth(errorLimit = 3)
        var changes = 0
        health.onChanged = { changes++ }
        health.start(0)
        val base = changes

        health.onInferenceFailed(10)
        health.onInferenceFailed(11)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)

        health.onInferenceFailed(12)
        assertEquals(ProtectionState.INFERENCE_FAILED, health.snapshot.state)
        health.onInferenceFailed(13)
        assertEquals(base + 1, changes)           // 只播一次

        health.onFrameOk(20)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)
    }

    @Test
    fun ttsFailureAndRecovery_eachNotifiedOnce() {
        val health = ProtectionHealth()
        var changes = 0
        health.onChanged = { changes++ }
        health.start(0)
        val base = changes

        health.onTtsFailed(10)
        health.onTtsFailed(11)
        assertEquals(ProtectionState.TTS_FAILED, health.snapshot.state)
        assertEquals(base + 1, changes)

        health.onTtsOk(20)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)
        assertEquals(base + 2, changes)

        health.onTtsOk(21)                        // 已经是正常，不重复通知
        assertEquals(base + 2, changes)
    }

    @Test
    fun audioFailuresBeforeCameraRequest_arePreservedForLaterHealthReport() {
        val tts = ProtectionHealth()
        tts.onTtsFailed(10)
        assertEquals(ProtectionState.STOPPED, tts.snapshot.state)
        tts.start(20)
        assertEquals(ProtectionState.TTS_FAILED, tts.snapshot.state)

        val asr = ProtectionHealth()
        asr.onAsrFailed(10)
        assertEquals(ProtectionState.STOPPED, asr.snapshot.state)
        asr.start(20)
        assertEquals(ProtectionState.ASR_FAILED, asr.snapshot.state)
        assertEquals("语音输入暂时用不了，可以用屏幕上的按钮操作", asr.snapshot.spoken())
    }

    @Test
    fun cameraBlocked_beatsNoFrames_andRecovers() {
        val health = ProtectionHealth(noFrameTimeoutMs = 3_000)
        health.start(0)
        health.onFrameOk(1_000)
        health.onCameraBlocked(true, 1_100)
        assertEquals(ProtectionState.CAMERA_BLOCKED, health.snapshot.state)

        health.tick(10_000)                       // 被挡住时不报“没有画面”
        assertEquals(ProtectionState.CAMERA_BLOCKED, health.snapshot.state)

        health.onCameraBlocked(false, 11_000)
        assertEquals(ProtectionState.ACTIVE, health.snapshot.state)
    }

    @Test
    fun stopped_isNotActive() {
        val health = ProtectionHealth()
        health.start(0)
        assertTrue(health.isProtectionActive)
        health.stop(5)
        assertEquals(ProtectionState.STOPPED, health.snapshot.state)
        assertFalse(health.isProtectionActive)
    }
}
