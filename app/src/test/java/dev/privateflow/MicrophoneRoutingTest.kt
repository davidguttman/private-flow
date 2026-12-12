package dev.privateflow

import org.junit.Assert.*
import org.junit.Test

class MicrophoneRoutingTest {
    private fun device(id: Int = 1, address: String = "AA:BB:CC:DD:EE:01", local: Boolean = false) =
        RecordingInput(id, 7, address, "Earbuds", local, true)
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (_: RouteFailure) { }
    }
    @Test fun identitySurvivesReconnectButNotWrongAddress() {
        val key = InputPolicy.identity(device())!!
        assertEquals(42, InputPolicy.resolve(key, listOf(device(42))).id)
        rejects { InputPolicy.resolve(key, listOf(device(2, "AA:BB:CC:DD:EE:02"))) }
    }
    @Test fun duplicateAddressesAndRedactedExternalDevicesCannotBeSelected() {
        val key = InputPolicy.identity(device())!!
        rejects { InputPolicy.resolve(key, listOf(device(), device(2))) }
        for (address in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00")) {
            assertNull(InputPolicy.identity(device(address = address)))
        }
        assertNull(InputPolicy.identity(device(address = "  ")))
    }
    @Test fun builtinIdentityRequiresUniqueType() {
        val mic = device(address = "", local = true)
        val key = InputPolicy.identity(mic)!!
        assertEquals(9, InputPolicy.resolve(key, listOf(mic.copy(id = 9))).id)
        rejects { InputPolicy.resolve(key, listOf(mic, mic.copy(id = 9))) }
    }
    @Test fun usbPortAddressIsNotAStableAccessoryIdentity() {
        val usb = RecordingInput(1, 11, "card=2;device=0", "USB microphone", false, false)
        assertNull(InputPolicy.identity(usb))
        // A new USB accessory may occupy exactly the same ALSA address after reconnect.
        assertNull(InputPolicy.identity(usb.copy(id = 9, label = "Different USB microphone")))
    }
    @Test fun sameNamesAreNotAmbiguousWhenAddressesDiffer() {
        val earbuds = device()
        val car = device(2, "AA:BB:CC:DD:EE:02")
        assertEquals(earbuds, InputPolicy.resolve(InputPolicy.identity(earbuds)!!, listOf(car, earbuds)))
        assertEquals(InputPolicy.identity(earbuds), InputPolicy.identity(earbuds.copy(address = earbuds.address.lowercase())))
    }
    @Test fun bluetoothChoicesShareSaveEligibilityInBothDirections() {
        val source = device()
        val endpoint = device(70, "AA:BB:CC:DD:EE:02")
        val choices = InputPolicy.choices(listOf(source), listOf(endpoint), false)
        val disabled = choices.single { it.input == source }
        assertTrue(disabled.unavailableReason!!.contains("communication route"))
        rejects { InputPolicy.requireSelectable(disabled.identity!!, choices) }
        val enabled = choices.single { it.input == endpoint }
        assertNull(enabled.unavailableReason)
        assertEquals(endpoint, InputPolicy.requireSelectable(enabled.identity!!, choices))
        for (invalid in listOf(
            InputPolicy.choices(listOf(source), listOf(source, source.copy(id = 99)), false),
            InputPolicy.choices(listOf(source, source.copy(id = 99)), listOf(source), false),
            InputPolicy.choices(emptyList(), listOf(source), true),
        )) {
            assertTrue(invalid.all { it.unavailableReason != null })
            rejects { InputPolicy.requireSelectable(disabled.identity!!, invalid) }
        }
    }

    @Test fun sameNamedChoicesKeepDistinctLabelsAcrossReorderReconnectAndDisconnect() {
        val first = device()
        val second = device(2, "FF:01:CC:DD:EE:01") // Even identical address suffixes must differ.
        fun labels(vararg endpoints: RecordingInput) =
            InputPolicy.choices(emptyList(), endpoints.toList(), false).associate { it.identity to it.input.displayName() }
        val names = labels(first, second)
        assertEquals(2, names.values.toSet().size)
        assertEquals(names, labels(second.copy(id = 20), first.copy(id = 10)))
        for (input in listOf(first, second)) {
            val key = InputPolicy.identity(input)!!
            val name = names.getValue(key)
            assertTrue(name.startsWith("Earbuds"))
            assertFalse(name.contains(input.address))
            assertEquals(name, labels(input).getValue(key))
            assertEquals(name, inputDisplayName(input.baseName(), key)) // Saved name + identity, no live devices.
            assertFalse(input.copy(address = "", label = input.address).displayName().contains(input.address))
            assertFalse(input.copy(label = input.address).displayName().contains(input.address))
        }
    }
    @Test fun missingSelectionNeverFallsBack() {
        rejects { InputPolicy.resolve(InputPolicy.identity(device())!!, emptyList()) }
    }
    @Test fun actualRouteMustMatchAndFailureIsSticky() {
        val guard = ExplicitRouteGuard(device())
        guard.check(listOf(device()), 1)
        rejects { guard.check(listOf(device()), 2) }
        rejects { guard.check(listOf(device()), 1) }
    }
    @Test fun nullRouteDisconnectAndMidCaptureReconnectFail() {
        rejects { ExplicitRouteGuard(device()).check(listOf(device()), null) }
        rejects { ExplicitRouteGuard(device()).check(emptyList(), 1) }
        rejects { ExplicitRouteGuard(device()).check(listOf(device(9)), 9) }
    }
    @Test fun callbackFailurePreventsUploadEvenAfterRecovery() {
        val guard = ExplicitRouteGuard(device())
        guard.invalidate("Input disconnected")
        rejects { guard.check(listOf(device()), 1) }
    }

    @Test fun delayedNotificationAfterRouteReturnsRejectsUpload() {
        val guard = ExplicitRouteGuard(device())
        guard.check(listOf(device()), 1)
        // Both callbacks from selected -> wrong -> selected arrive after recovery.
        repeat(2) { guard.onRoutingChanged() }
        rejects { guard.seal(listOf(device()), 1) }
        rejects { guard.verifySealed() }
    }

    @Test fun sealedEvidenceSurvivesOurScoTeardownWithoutLiveInputEnumeration() {
        val guard = ExplicitRouteGuard(device())
        guard.check(listOf(device()), 1)
        guard.seal(listOf(device()), 1)
        // stop/clearCommunicationDevice removes SCO and may deliver already-queued callbacks.
        guard.invalidate("SCO source removed after intentional teardown")
        guard.verifySealed()
        guard.verifySealed() // Both pre-WAV and immediately-before-network checks use the proof.
        rejects { guard.check(emptyList(), null) } // Cannot resume capture on sealed evidence.
    }
    @Test fun captureRouteLossCannotBeSealedEvenAfterRecovery() {
        val guard = ExplicitRouteGuard(device())
        guard.check(listOf(device()), 1)
        guard.invalidate("Actual capture route lost")
        rejects { guard.seal(listOf(device()), 1) }
        rejects { guard.verifySealed() }
    }
    @Test fun sealingRequiresActualSourceAndDoesNotAuthorizeUnsealedCapture() {
        rejects { ExplicitRouteGuard(device()).verifySealed() }
        rejects { ExplicitRouteGuard(device()).seal(emptyList(), 1) }
        rejects { ExplicitRouteGuard(device()).seal(listOf(device()), 2) }
        rejects { ExplicitRouteGuard(device()).seal(listOf(device(9)), 9) }
    }
    @Test fun sourceAppearingDoesNotAuthorizeWrongActualRecorderRoute() {
        var clock = 0L
        val input = acquireRecordingInput(InputPolicy.identity(device())!!, {}, { listOf(device()) },
            { false }, { clock }, { clock += it })
        rejects { ExplicitRouteGuard(input).check(listOf(input), 2) }
    }
    @Test fun activationAndSourceWaitShareOneDeadline() {
        var clock = 0L
        rejects { acquireRecordingInput(InputPolicy.identity(device())!!, { clock += 20 }, { emptyList() },
            { false }, { clock }, { clock += it }, 30) }
        assertEquals(30L, clock)
    }
    @Test fun communicationOnlyEarbudsCanBeSelectedWhileCarIsTheOnlySource() {
        val earbuds = device(70)
        val car = device(2, "AA:BB:CC:DD:EE:02") // Same product name is deliberately irrelevant.
        val choices = InputPolicy.selectable(listOf(car), listOf(car.copy(id = 20), earbuds))
        assertEquals(2, choices.size)
        assertEquals(earbuds, InputPolicy.resolve(InputPolicy.identity(earbuds)!!, choices))
        assertEquals(car, InputPolicy.resolve(InputPolicy.identity(car)!!, choices))
    }
    @Test fun mergeDoesNotHideAmbiguousOrRedactedEndpoints() {
        val key = InputPolicy.identity(device())!!
        rejects { InputPolicy.resolve(key, InputPolicy.selectable(listOf(device()), listOf(device(70), device(71)))) }
        rejects { InputPolicy.resolve(key, InputPolicy.selectable(listOf(device(), device(2)), listOf(device(70)))) }
        val redacted = device(70, "")
        assertEquals(listOf(redacted), InputPolicy.selectable(emptyList(), listOf(redacted)))
        assertNull(InputPolicy.identity(redacted))
        val speaker = RecordingInput(99, 2, "", "Speaker", false, false)
        assertTrue(InputPolicy.selectable(emptyList(), listOf(speaker)).isEmpty())
    }
    @Test fun activateBeforeWaitingForMatchingRecordingSource() {
        val earbuds = device(70)
        val car = device(2, "AA:BB:CC:DD:EE:02")
        val key = InputPolicy.identity(earbuds)!!
        var clock = 0L
        var activated = false
        val result = acquireRecordingInput(key, { activated = true }, {
            assertTrue("Must request earbuds before looking for their input", activated)
            if (clock < 20) listOf(car) else listOf(car, earbuds.copy(id = 8))
        }, { false }, { clock }, { clock += it }, 30)
        assertEquals(8, result.id) // Never use the communication output's ID as a source ID.
        assertEquals(20L, clock)
    }
    @Test fun missingInputTimesOutAfterActivationAndNeverUsesCar() {
        var clock = 0L
        var activated = false
        rejects { acquireRecordingInput(InputPolicy.identity(device())!!, { activated = true },
            { listOf(device(2, "AA:BB:CC:DD:EE:02")) }, { false }, { clock }, { clock += it }, 30) }
        assertTrue(activated)
        assertEquals(30L, clock)
    }
    @Test fun cancellationBeforeOrDuringInputAcquisitionStopsIt() {
        var clock = 0L
        rejects { acquireRecordingInput(InputPolicy.identity(device())!!, { fail("Must not activate") },
            { listOf(device()) }, { true }, { clock }, { clock += it }, 30) }
        rejects { acquireRecordingInput(InputPolicy.identity(device())!!, {}, { emptyList() },
            { clock >= 10 }, { clock }, { clock += it }, 30) }
        assertEquals(10L, clock)
    }
    @Test fun inputAcquisitionRejectsAmbiguityRatherThanWaitingItAway() {
        var clock = 0L
        var activated = false
        rejects { acquireRecordingInput(InputPolicy.identity(device())!!, { activated = true },
            { listOf(device(), device(2)) }, { false }, { clock }, { clock += it }, 30) }
        assertTrue(activated)
        assertEquals(0L, clock)
    }

    private class Fake : CommunicationRouting {
        override var mode = 0
        override var deviceId: Int? = 3
        var permission = true
        var accept = true
        var clearCount = 0
        var throwRequest = false
        var throwClear = false
        override fun requirePermission() { if (!permission) throw RouteFailure("Permission denied") }
        override fun request(id: Int): Boolean { if (throwRequest) throw RouteFailure("Framework request failed"); if (accept) deviceId = id; return accept }
        override fun clear() { clearCount++; if (throwClear) throw RouteFailure("Framework clear failed"); deviceId = 3 }
    }
    @Test fun leaseRestoresModeAndClearsOnlyOwnRequest() {
        val fake = Fake()
        val lease = CommunicationLease(fake, 0, 3)
        lease.acquire(7)
        assertEquals(3, fake.mode)
        lease.close(); lease.close()
        assertEquals(0, fake.mode)
        assertEquals(1, fake.clearCount)
    }
    @Test fun deniedPermissionOrCallDoesNotTouchRouting() {
        val fake = Fake(); fake.permission = false
        rejects { CommunicationLease(fake, 0, 3).acquire(7) }
        assertEquals(0, fake.mode); assertEquals(0, fake.clearCount)
        fake.permission = true; fake.mode = 2
        rejects { CommunicationLease(fake, 0, 3).acquire(7) }
        assertEquals(2, fake.mode); assertEquals(0, fake.clearCount)
    }
    @Test fun failedRequestRestoresModeAndCancellationReleasesLease() {
        val fake = Fake(); fake.accept = false
        val lease = CommunicationLease(fake, 0, 3)
        rejects { lease.acquire(7) }; lease.close()
        assertEquals(0, fake.mode)
        fake.accept = true
        CommunicationLease(fake, 0, 3).use { it.acquire(7) /* cancelled capture exits use */ }
        assertEquals(0, fake.mode); assertEquals(1, fake.clearCount)
    }
    /** AudioService keeps requests per PID; effective mode need not equal our request. */
    private class OwnedModeFake : CommunicationRouting {
        var ownMode = 0
        var callMode = 0
        var delayed = false
        var releases = 0
        override var mode: Int
            get() = if (callMode != 0) callMode else if (delayed) 0 else ownMode
            set(value) { ownMode = value; if (value == 0) releases++ }
        override val deviceId: Int? = 7
        override fun requirePermission() = Unit
        override fun request(id: Int) = true
        override fun clear() = Unit
    }
    @Test fun interruptionReleasesOwnModeWithoutChangingOtherCall() {
        val fake = OwnedModeFake()
        val lease = CommunicationLease(fake, 0, 3)
        lease.acquire(7); fake.callMode = 2
        lease.close(); lease.close()
        assertEquals(0, fake.ownMode)
        assertEquals(2, fake.mode)
        assertEquals(1, fake.releases)
        fake.callMode = 0
        assertEquals(0, fake.mode) // No stale communication request after the call ends.
    }
    @Test fun delayedModeApplicationStillReleasesOwnRequest() {
        val fake = OwnedModeFake(); fake.delayed = true
        val lease = CommunicationLease(fake, 0, 3)
        lease.acquire(7)
        assertEquals(0, fake.mode)
        lease.close()
        assertEquals(0, fake.ownMode)
        fake.delayed = false
        assertEquals(0, fake.mode)
        assertEquals(1, fake.releases)
    }
    @Test fun frameworkExceptionsStillRestoreMode() {
        val fake = Fake(); fake.throwRequest = true
        rejects { CommunicationLease(fake, 0, 3).acquire(7) }
        assertEquals(0, fake.mode)
        fake.throwRequest = false; fake.throwClear = true
        val lease = CommunicationLease(fake, 0, 3); lease.acquire(7)
        rejects { lease.close() }
        assertEquals(0, fake.mode)
    }
    @Test fun acquisitionCanSettleButCancellationWinsOverReady() {
        var clock = 0L
        awaitInputRoute({ clock >= 20 }, { false }, { clock }, { clock += it }, 30)
        assertEquals(20L, clock)
        rejects { awaitInputRoute({ true }, { true }, { clock }, { clock += it }, 30) }
    }
    @Test fun startupBufferIsFullyDiscardedWithoutSleeping() {
        val reads = ArrayDeque(listOf(4096, 320, 0))
        assertTrue(discardPendingInput({ reads.removeFirst() }, { false }))
        assertTrue(reads.isEmpty())
    }
    @Test fun startupDrainIsBoundedAndCancellableAndRejectsReadErrors() {
        var calls = 0
        assertFalse(discardPendingInput({ calls++; 4096 }, { false }))
        assertEquals(8, calls)
        rejects { discardPendingInput({ fail("Cancelled drain must not read"); 0 }, { true }) }
        rejects { discardPendingInput({ -1 }, { false }) }
    }
    @Test fun acquisitionHasDeadlineAndCancellation() {
        var clock = 0L
        rejects { awaitInputRoute({ false }, { false }, { clock }, { clock += it }, 30) }
        assertEquals(30L, clock)
        rejects { awaitInputRoute({ true }, { true }, { clock }, { clock += it }, 30) }
    }
}
