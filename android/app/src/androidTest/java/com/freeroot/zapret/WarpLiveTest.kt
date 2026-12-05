package com.freeroot.zapret

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freeroot.zapret.engine.vpn.WarpGenerationState
import com.freeroot.zapret.engine.vpn.WarpGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WarpLiveTest {
    @Test
    fun registersDisposableProfileAndChecksTunnel() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveWarp") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var registered = false
        val result = withTimeout(9 * 60_000L) {
            WarpGenerator().generateWarpProfile(
                context = instrumentation.targetContext,
                previous = null,
                saveRegistration = {
                    registered = true
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\nWARP registration accepted\n")
                    })
                }
            ) { state ->
                if (state is WarpGenerationState.Generating) {
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "\n${state.stepMessage}\n")
                    })
                }
            }
        }
        assertTrue("Cloudflare profile was registered", registered)
        assertTrue("At least one endpoint was verified through the tunnel", result.endpointResults.any { it.isWorking })
    }
}
