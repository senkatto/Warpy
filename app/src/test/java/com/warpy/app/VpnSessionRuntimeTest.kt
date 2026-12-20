package com.warpy.app

import com.warpy.app.model.VpnState
import com.warpy.app.vpn.session.ConnectionRecoveryResult
import com.warpy.app.vpn.session.ElapsedClock
import com.warpy.app.vpn.session.OutboundSwitchResult
import com.warpy.app.vpn.session.RecoveryRequest
import com.warpy.app.vpn.session.SessionValidationResult
import com.warpy.app.vpn.session.ValidationReason
import com.warpy.app.vpn.session.VpnSessionEvent
import com.warpy.app.vpn.session.VpnSessionOperations
import com.warpy.app.vpn.session.VpnSessionReducer
import com.warpy.app.vpn.session.VpnSessionRuntime
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VpnSessionRuntimeTest {
    @Test
    fun `backup never replaces preferred VLESS and stale failback cannot override manual choice`() = runBlocking {
        val operations = FakeOperations(
            networkAvailable = true,
            validation = { SessionValidationResult(true, runtimeProfileTag = "profile_1") },
        )
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitProfile(runtime, "profile_1")
            assertEquals("profile_0", runtime.snapshot().preferredProfileTag)
            val restore = VpnSessionEvent.RecoveryRequested(
                runtime.snapshot().generation,
                RecoveryRequest("vless-restored", false, false, returnToPreferred = true),
            )
            runtime.dispatch(restore)
            awaitProfile(runtime, "profile_0")
            runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
            awaitProfile(runtime, "profile_1")
            runtime.dispatch(restore)
            assertEquals("profile_1", runtime.snapshot().preferredProfileTag)
            assertEquals("profile_1", runtime.snapshot().runtimeProfileTag)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `immediate stop invalidates queued startup and late success`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            val oldGeneration = runtime.snapshot().generation
            runtime.dispatch(VpnSessionEvent.StopRequested)
            awaitState(runtime, VpnState.Stopped)
            runtime.dispatch(VpnSessionEvent.ValidationSucceeded(oldGeneration, "profile_0"))
            assertEquals(VpnState.Stopped, runtime.snapshot().state)
            assertEquals(false, runtime.snapshot().shouldRun)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `exception during background recovery restarts instead of waiting forever`() = runBlocking {
        val operations = FakeOperations(recovery = { throw java.io.IOException("network reset") })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            runtime.dispatch(
                VpnSessionEvent.RecoveryRequested(
                    runtime.snapshot().generation,
                    RecoveryRequest("wake", false, true),
                ),
            )
            awaitCall(operations, "start:2:profile_0")
            awaitState(runtime, VpnState.Connected)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `validation IO exception recovers without disabling VPN`() = runBlocking {
        val operations = FakeOperations(validation = { throw java.io.IOException("network reset") })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            assertEquals(true, runtime.snapshot().shouldRun)
            assertEquals(1, operations.calls.count { it.startsWith("recover:") })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `successful start publishes connected only after validation`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        assertEquals(listOf("start:1:profile_0", "validate:1:Initial"), operations.calls)
        assertEquals("profile_0", runtime.snapshot().runtimeProfileTag)
        runtime.close()
    }

    @Test
    fun `stop cancels a stalled validation and closes resources exactly once`() = runBlocking {
        val validationStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            validation = {
                validationStarted.complete(Unit)
                CompletableDeferred<SessionValidationResult>().await()
            },
        )
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        validationStarted.await()
        runtime.dispatch(VpnSessionEvent.StopRequested)
        awaitState(runtime, VpnState.Stopped)

        assertEquals(1, operations.calls.count { it.startsWith("stop:") })
        runtime.close()
    }

    @Test
    fun `replacement session stops the old core before starting the new one`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_1"))
        awaitState(runtime, VpnState.Connected)

        assertEquals(
            listOf("cancel:1", "stop:1", "start:2:profile_1", "validate:2:Initial"),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `forced restart rebuilds the active profile and validates the new core`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(VpnSessionEvent.RestartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        assertEquals(
            listOf("cancel:1", "stop:1", "start:2:profile_0", "validate:2:Initial"),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `startup failure cleans resources once and remains error`() = runBlocking {
        val operations = FakeOperations(startFailure = IllegalStateException("broken config"))
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Error)
        awaitCall(operations, "stop:1")

        assertEquals("broken config", runtime.snapshot().lastError)
        assertEquals(1, operations.calls.count { it == "stop:1" })
        runtime.close()
    }

    @Test
    fun `network lost during startup waits and reconnects without another callback`() = runBlocking {
        var starts = 0
        val operations = FakeOperations(
            start = {
                if (++starts == 1) {
                    throw IllegalStateException("VPN startup failed", IOException("Network is gone"))
                }
            },
        )
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Recovering)
            assertEquals(true, runtime.snapshot().shouldRun)
            operations.networkAvailable = true
            awaitState(runtime, VpnState.Connected)
            assertEquals(2, starts)
            assertEquals("validate:2:Recovery", operations.calls.last())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `manual stop cancels retry after network loss during startup`() = runBlocking {
        val operations = FakeOperations(startFailure = IOException("Network is gone"))
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Recovering)
            runtime.dispatch(VpnSessionEvent.StopRequested)
            awaitState(runtime, VpnState.Stopped)
            operations.networkAvailable = true
            delay(50L)
            assertEquals(VpnState.Stopped, runtime.snapshot().state)
            assertEquals(false, runtime.snapshot().shouldRun)
            assertEquals(1, operations.calls.count { it.startsWith("start:") })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `stop cancels stalled startup and closes resources exactly once`() = runBlocking {
        val startupStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            start = {
                startupStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            },
        )
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        startupStarted.await()
        runtime.dispatch(VpnSessionEvent.StopRequested)
        awaitState(runtime, VpnState.Stopped)

        assertEquals(1, operations.calls.count { it == "stop:1" })
        assertEquals(0, operations.calls.count { it.startsWith("validate:") })
        runtime.close()
    }

    @Test
    fun `terminal initial validation failure closes resources exactly once`() = runBlocking {
        val operations = FakeOperations(
            validation = {
                SessionValidationResult(
                    succeeded = false,
                    message = "invalid credentials",
                    recoverable = false,
                )
            },
        )
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Error)
        awaitCall(operations, "stop:1")

        assertEquals("invalid credentials", runtime.snapshot().lastError)
        assertEquals(1, operations.calls.count { it == "stop:1" })
        runtime.close()
    }

    @Test
    fun `recoverable initial network outage preserves intent without closing core`() = runBlocking {
        val operations = FakeOperations(
            validation = {
                SessionValidationResult(
                    succeeded = false,
                    message = "Ожидание сети",
                    recoverable = true,
                )
            },
            recovery = {
                ConnectionRecoveryResult.Deferred("Ожидание сети")
            },
        )
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitCall(operations, "recover:1:initial:false:false")
        awaitState(runtime, VpnState.Recovering)

        assertEquals(true, runtime.snapshot().shouldRun)
        assertEquals("Ожидание сети", runtime.snapshot().lastError)
        assertEquals(0, operations.calls.count { it.startsWith("stop:") })
        runtime.close()
    }

    @Test
    fun `exhausted initial recovery stops core and reports error`() = runBlocking {
        val operations = FakeOperations(
            validation = {
                SessionValidationResult(
                    succeeded = false,
                    message = "connection failed",
                    recoverable = true,
                )
            },
            recovery = {
                ConnectionRecoveryResult.Exhausted("Не удалось установить соединение")
            },
        )
        val runtime = newRuntime(this, operations)

        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Error)
        awaitCall(operations, "stop:1")

        assertEquals(false, runtime.snapshot().shouldRun)
        assertEquals("Не удалось установить соединение", runtime.snapshot().lastError)
        assertEquals(1, operations.calls.count { it == "stop:1" })
        runtime.close()
    }

    @Test
    fun `exhausted background recovery fully restarts tunnel resources`() = runBlocking {
        val operations = FakeOperations(
            recovery = {
                ConnectionRecoveryResult.Exhausted("Соединение прервано")
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(
                runtime.snapshot().generation,
                RecoveryRequest("network-handoff", false, true),
            ),
        )
        awaitState(runtime, VpnState.Connected)

        assertEquals(true, runtime.snapshot().shouldRun)
        assertEquals(null, runtime.snapshot().lastError)
        assertEquals(1, operations.calls.count { it.startsWith("stop:") })
        assertEquals(1, operations.calls.count { it.startsWith("start:") })
        runtime.close()
    }

    @Test
    fun `successful switch publishes the selected runtime profile`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        awaitProfile(runtime, "profile_1")

        assertEquals(
            listOf("cancel:1", "switch:2:profile_0:profile_1"),
            operations.calls,
        )
        assertEquals(VpnState.Connected, runtime.snapshot().state)
        runtime.close()
    }

    @Test
    fun `verified rollback remains connected to the previous profile`() = runBlocking {
        val operations = FakeOperations(
            switch = { OutboundSwitchResult.RolledBack("target failed") },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        awaitState(runtime, VpnState.Connected)

        assertEquals("profile_0", runtime.snapshot().preferredProfileTag)
        assertEquals("profile_0", runtime.snapshot().runtimeProfileTag)
        assertEquals("target failed", runtime.snapshot().lastError)
        runtime.close()
    }

    @Test
    fun `failed target and rollback restart the preferred profile transactionally`() = runBlocking {
        val operations = FakeOperations(
            switch = { OutboundSwitchResult.Failed("rollback failed") },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        awaitProfile(runtime, "profile_1")

        assertEquals(
            listOf(
                "cancel:1",
                "switch:2:profile_0:profile_1",
                "cancel:2",
                "stop:2",
                "start:3:profile_1",
                "validate:3:Recovery",
            ),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `latest switch cancels a stalled previous switch`() = runBlocking {
        val firstSwitchStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            switch = { profileTag ->
                if (profileTag == "profile_1") {
                    firstSwitchStarted.complete(Unit)
                    CompletableDeferred<OutboundSwitchResult>().await()
                } else {
                    OutboundSwitchResult.Succeeded(profileTag)
                }
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        firstSwitchStarted.await()
        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_2"))
        awaitProfile(runtime, "profile_2")

        assertEquals(
            listOf(
                "cancel:1",
                "switch:2:profile_0:profile_1",
                "cancel:2",
                "switch:3:profile_0:profile_2",
            ),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `late non cancellable switch result cannot overwrite the latest profile`() = runBlocking {
        val firstSwitchStarted = CompletableDeferred<Unit>()
        val firstSwitchResult = CompletableDeferred<OutboundSwitchResult>()
        val operations = FakeOperations(
            switch = { profileTag ->
                if (profileTag == "profile_1") {
                    firstSwitchStarted.complete(Unit)
                    withContext(NonCancellable) { firstSwitchResult.await() }
                } else {
                    OutboundSwitchResult.Succeeded(profileTag)
                }
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        firstSwitchStarted.await()
        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_2"))
        awaitProfile(runtime, "profile_2")
        firstSwitchResult.complete(OutboundSwitchResult.RolledBack("late rollback"))
        delay(20L)

        assertEquals(VpnState.Connected, runtime.snapshot().state)
        assertEquals("profile_2", runtime.snapshot().preferredProfileTag)
        assertEquals("profile_2", runtime.snapshot().runtimeProfileTag)
        runtime.close()
    }

    @Test
    fun `stop cancels a stalled profile switch and closes resources once`() = runBlocking {
        val switchStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            switch = {
                switchStarted.complete(Unit)
                CompletableDeferred<OutboundSwitchResult>().await()
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        runtime.dispatch(VpnSessionEvent.SwitchRequested("profile_1"))
        switchStarted.await()
        runtime.dispatch(VpnSessionEvent.StopRequested)
        awaitState(runtime, VpnState.Stopped)

        assertEquals(1, operations.calls.count { it.startsWith("stop:") })
        runtime.close()
    }

    @Test
    fun `successful bounded recovery returns to connected`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()
        val request = RecoveryRequest("network-handoff", true, true)

        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(runtime.snapshot().generation, request),
        )
        awaitState(runtime, VpnState.Connected)

        assertEquals(
            listOf("recover:1:network-handoff:true:true"),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `latest recovery cancels a stalled previous recovery`() = runBlocking {
        val firstRecoveryStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            recovery = { request ->
                if (request.reason == "first") {
                    firstRecoveryStarted.complete(Unit)
                    CompletableDeferred<ConnectionRecoveryResult>().await()
                } else {
                    ConnectionRecoveryResult.Succeeded("profile_0")
                }
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)
        operations.calls.clear()
        val generation = runtime.snapshot().generation

        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(
                generation,
                RecoveryRequest("first", false, true),
            ),
        )
        firstRecoveryStarted.await()
        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(
                generation,
                RecoveryRequest("second", false, true),
            ),
        )
        awaitState(runtime, VpnState.Connected)

        assertEquals(
            listOf(
                "recover:1:first:false:true",
                "recover:1:second:false:true",
            ),
            operations.calls,
        )
        runtime.close()
    }

    @Test
    fun `stop cancels stalled recovery and closes resources once`() = runBlocking {
        val recoveryStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(
            recovery = {
                recoveryStarted.complete(Unit)
                CompletableDeferred<ConnectionRecoveryResult>().await()
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(
                runtime.snapshot().generation,
                RecoveryRequest("wake", false, true),
            ),
        )
        recoveryStarted.await()
        runtime.dispatch(VpnSessionEvent.StopRequested)
        awaitState(runtime, VpnState.Stopped)

        assertEquals(1, operations.calls.count { it.startsWith("stop:") })
        runtime.close()
    }

    @Test
    fun `late recovery success after network loss is rejected`() = runBlocking {
        val recoveryStarted = CompletableDeferred<Unit>()
        val recoveryResult = CompletableDeferred<ConnectionRecoveryResult>()
        val operations = FakeOperations(
            recovery = {
                recoveryStarted.complete(Unit)
                withContext(NonCancellable) { recoveryResult.await() }
            },
        )
        val runtime = newRuntime(this, operations)
        runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
        awaitState(runtime, VpnState.Connected)

        runtime.dispatch(
            VpnSessionEvent.RecoveryRequested(
                runtime.snapshot().generation,
                RecoveryRequest("wake", false, true),
            ),
        )
        recoveryStarted.await()
        runtime.dispatch(VpnSessionEvent.UpstreamChanged(available = false))
        val lostGeneration = runtime.snapshot().generation
        recoveryResult.complete(ConnectionRecoveryResult.Succeeded("profile_0"))
        delay(20L)

        assertEquals(VpnState.Recovering, runtime.snapshot().state)
        assertEquals(lostGeneration, runtime.snapshot().generation)
        runtime.close()
    }

    @Test
    fun `network return rebuilds an established tunnel without another callback`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            runtime.dispatch(VpnSessionEvent.UpstreamChanged(false))
            awaitNetworkCheck(operations)
            assertEquals(VpnState.Recovering, runtime.snapshot().state)

            operations.networkAvailable = true
            awaitState(runtime, VpnState.Connected)
            assertEquals(2, operations.calls.count { it.startsWith("start:") })
            assertEquals(1, operations.calls.count { it.startsWith("stop:") })
            assertEquals("validate:3:Recovery", operations.calls.last())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `handoff replaces a connected core before a successful proxy probe can reuse its TUN`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            operations.calls.clear()

            runtime.dispatch(VpnSessionEvent.UpstreamChanged(true))
            awaitState(runtime, VpnState.Connected)

            assertEquals(
                listOf("cancel:1", "stop:1", "start:2:profile_0", "validate:2:Recovery"),
                operations.calls,
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `temporary startup error after handoff retries while mobile network remains available`() = runBlocking {
        var starts = 0
        val operations = FakeOperations(networkAvailable = true, start = {
            if (++starts == 2) throw IOException("Network is unreachable")
        })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)

            runtime.dispatch(VpnSessionEvent.UpstreamChanged(true))
            awaitCall(operations, "start:3:profile_0")
            awaitState(runtime, VpnState.Connected)

            assertEquals(3, starts)
            assertEquals("validate:3:Recovery", operations.calls.last())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `failed readiness on replacement tunnel retries without resetting the same core`() = runBlocking {
        var validations = 0
        val operations = FakeOperations(networkAvailable = true, validation = {
            SessionValidationResult(succeeded = ++validations != 2, recoverable = true)
        })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)

            runtime.dispatch(VpnSessionEvent.UpstreamChanged(true))
            awaitCall(operations, "start:3:profile_0")
            awaitState(runtime, VpnState.Connected)

            assertEquals(3, validations)
            assertTrue(operations.calls.none { it.startsWith("recover:") })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `manual stop cancels a handoff rebuild without reconnecting`() = runBlocking {
        var starts = 0
        val replacementStarted = CompletableDeferred<Unit>()
        val operations = FakeOperations(start = {
            if (++starts == 2) {
                replacementStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            runtime.dispatch(VpnSessionEvent.UpstreamChanged(true))
            replacementStarted.await()
            runtime.dispatch(VpnSessionEvent.StopRequested)
            awaitState(runtime, VpnState.Stopped)

            assertEquals(false, runtime.snapshot().shouldRun)
            assertEquals(2, starts)
            assertEquals(listOf("validate:1:Initial"), operations.calls.filter { it.startsWith("validate:") })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `network wait survives cancellation of startup and its monitor`() = runBlocking {
        val startupStarted = CompletableDeferred<Unit>()
        var starts = 0
        val operations = FakeOperations(start = {
            if (++starts == 1) {
                startupStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        })
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            startupStarted.await()
            runtime.dispatch(VpnSessionEvent.UpstreamChanged(false))
            awaitNetworkCheck(operations)
            operations.networkAvailable = true
            awaitState(runtime, VpnState.Connected)
            assertEquals(2, starts)
            assertEquals("profile_0", runtime.snapshot().runtimeProfileTag)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `deferred initial recovery retries after network returns without a callback`() = runBlocking {
        var validations = 0
        val operations = FakeOperations(
            validation = {
                SessionValidationResult(succeeded = ++validations > 1, recoverable = true)
            },
            recovery = { ConnectionRecoveryResult.Deferred("Waiting for network") },
        )
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitNetworkCheck(operations)
            assertEquals(VpnState.Recovering, runtime.snapshot().state)
            operations.networkAvailable = true
            awaitState(runtime, VpnState.Connected)
            assertEquals(2, validations)
            assertEquals(true, runtime.snapshot().shouldRun)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `stop while waiting for network prevents automatic reconnection`() = runBlocking {
        val operations = FakeOperations()
        val runtime = newRuntime(this, operations)
        try {
            runtime.dispatch(VpnSessionEvent.StartRequested("profile_0"))
            awaitState(runtime, VpnState.Connected)
            runtime.dispatch(VpnSessionEvent.UpstreamChanged(false))
            awaitNetworkCheck(operations)
            val waitingGeneration = runtime.snapshot().generation
            runtime.dispatch(VpnSessionEvent.StopRequested)
            awaitState(runtime, VpnState.Stopped)
            val checksAfterStop = operations.networkChecks
            operations.networkAvailable = true
            runtime.dispatch(VpnSessionEvent.UpstreamAvailable(waitingGeneration))
            delay(50L)
            assertEquals(VpnState.Stopped, runtime.snapshot().state)
            assertEquals(checksAfterStop, operations.networkChecks)
            assertEquals(1, operations.calls.count { it.startsWith("start:") })
        } finally {
            runtime.close()
        }
    }

    private suspend fun awaitNetworkCheck(operations: FakeOperations) {
        withTimeout(2_000L) {
            while (operations.networkChecks == 0) delay(5L)
        }
    }

    private fun newRuntime(
        scope: CoroutineScope,
        operations: FakeOperations,
    ) = VpnSessionRuntime(
        scope = scope,
        reducer = VpnSessionReducer(ElapsedClock { 5_000L }),
        operations = operations,
        networkRetryDelayMillis = 10L,
    )

    private suspend fun awaitState(runtime: VpnSessionRuntime, state: VpnState) {
        withTimeout(2_000L) {
            while (runtime.snapshot().state != state) delay(5L)
        }
    }

    private suspend fun awaitCall(operations: FakeOperations, call: String) {
        withTimeout(2_000L) {
            while (call !in operations.calls) delay(5L)
        }
    }

    private suspend fun awaitProfile(runtime: VpnSessionRuntime, profileTag: String) {
        withTimeout(2_000L) {
            while (runtime.snapshot().runtimeProfileTag != profileTag ||
                runtime.snapshot().state != VpnState.Connected
            ) {
                delay(5L)
            }
        }
    }

    private class FakeOperations(
        @Volatile var networkAvailable: Boolean = false,
        private val startFailure: Throwable? = null,
        private val start: suspend () -> Unit = {},
        private val validation: suspend () -> SessionValidationResult = {
            SessionValidationResult(succeeded = true)
        },
        private val switch: suspend (String) -> OutboundSwitchResult = { profileTag ->
            OutboundSwitchResult.Succeeded(profileTag)
        },
        private val recovery: suspend (RecoveryRequest) -> ConnectionRecoveryResult = {
            ConnectionRecoveryResult.Succeeded("profile_0")
        },
    ) : VpnSessionOperations {
        val calls = CopyOnWriteArrayList<String>()

        var networkChecks = 0
            private set

        override fun hasUpstreamNetwork(): Boolean {
            networkChecks++
            return networkAvailable
        }

        override suspend fun startCore(generation: Long, profileTag: String) {
            calls += "start:$generation:$profileTag"
            startFailure?.let { throw it }
            start()
        }

        override suspend fun stopCore(coreGeneration: Long) {
            calls += "stop:$coreGeneration"
        }

        override suspend fun validateTunnel(
            generation: Long,
            reason: ValidationReason,
        ): SessionValidationResult {
            calls += "validate:$generation:$reason"
            return validation()
        }

        override suspend fun switchOutbound(
            generation: Long,
            profileTag: String,
            previousRuntimeProfileTag: String,
        ): OutboundSwitchResult {
            calls += "switch:$generation:$previousRuntimeProfileTag:$profileTag"
            return switch(profileTag)
        }

        override suspend fun recoverConnection(
            generation: Long,
            request: RecoveryRequest,
        ): ConnectionRecoveryResult {
            calls += "recover:$generation:${request.reason}:${request.probeBeforeRefresh}:${request.resetConnectionsOnSuccess}"
            return recovery(request)
        }

        override fun cancelOperations(generation: Long) {
            calls += "cancel:$generation"
        }
    }
}
