package tk.glucodata

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the receiver's hard-off boundary across Kotlin and native ICE.
 *
 * These are source checks because the native mirror, Android preferences, and
 * sensor callback roster cannot be constructed in a local JVM test. Each check
 * names a separate layer deliberately: losing any one reopens the race where a
 * late authenticated packet restores a Clone sensor after the user turned the
 * receiver off.
 */
class CloneReceptionSafetyTests {
    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/java/tk/glucodata/CloneSensorRegistry.kt").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("Common/src not found from ${System.getProperty("user.dir")}")
    }

    private fun source(relative: String): String = File(repoRoot(), relative).readText()

    @Test
    fun disablingCloneClearsPersistedAndTransientReceiverState() {
        val registry = source("Common/src/main/java/tk/glucodata/CloneSensorRegistry.kt")
            .replace(Regex("\\s+"), " ")

        assertTrue(registry.contains("remove(KEY_SENSOR_IDS)"))
        assertTrue(registry.contains("remove(KEY_SENSOR_CONNECTIONS)"))
        assertTrue(registry.contains("CloneIobSnapshot.clear()"))
        assertTrue(registry.contains("getBoolean(KEY_RECEPTION_ENABLED, true)"))
        assertTrue(registry.contains("fun markCloneSensor(") && registry.contains("): Boolean"))
    }

    @Test
    fun disabledIceCannotReconnectOrInterpretCommands() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val commands = source("Common/src/main/cpp/net/getcommand.cpp")
            .replace(Regex("\\s+"), " ")
        val host = source("Common/src/main/cpp/datbackup.hpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(ice.contains("if(host.deactivated)"))
        assertTrue(ice.contains("if (!host.ICE || host.deactivated)"))
        assertTrue(commands.contains("std::lock_guard<std::mutex> commandLock(receiverCommandsMutex)"))
        assertTrue(commands.contains("host->deactivated || !receiverCommandsEnabled.load"))
        val closeGate = host.indexOf("connection->setReceiverCommandsEnabled(false)")
        val quiesce = host.indexOf("connection->waitForReceiverCommandsIdle()")
        assertTrue(closeGate >= 0 && quiesce > closeGate)
        assertTrue(host.contains("connection->endConnection()"))
        assertTrue(host.contains("if (host.ICE) startReceiverThread(index)"))
        assertTrue(ice.contains("startReceiverThread(%d): already running"))
        assertTrue(ice.contains("con->wakeReceiver=true"))
    }

    @Test
    fun lateJniSensorSyncRequiresTheLocalReceptionGate() {
        val bridge = source("Common/src/main/cpp/curve/javacurve.cpp")
            .replace(Regex("\\s+"), " ")
        val access = source("Common/src/main/java/tk/glucodata/HistorySyncAccess.kt")
            .replace(Regex("\\s+"), " ")

        assertTrue(bridge.contains("(Ljava/lang/String;ILjava/lang/String;)Z"))
        assertTrue(bridge.contains("if (!accepted)"))
        assertTrue(access.contains("CloneSensorRegistry.whileReceptionEnabled"))
    }

    @Test
    fun cloneStreamCatchUpWindowSyncUsesStartposAndHonorsReceptionGate() {
        val bridge = source("Common/src/main/cpp/curve/javacurve.cpp")
            .replace(Regex("\\s+"), " ")
        val commands = source("Common/src/main/cpp/net/getcommand.cpp")
            .replace(Regex("\\s+"), " ")
        val cmdline = source("Common/src/main/cpp/cmdline/main.cpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(bridge.contains("\"syncSensorWindowFromNative\""))
        val helperFn = bridge.substring(
            bridge.indexOf("static void invokeMirrorAuthorizedSensorSync("),
            bridge.indexOf("void javaMirrorSyncRecentSensor("),
        )
        val markCall = helperFn.indexOf("jhistoryMarkCloneSensor")
        val rejectCheck = helperFn.indexOf("if (!accepted)")
        val invokeCall = helperFn.indexOf("invoke(env, jserial, timeArg)")
        assertTrue(markCall >= 0 && rejectCheck > markCall && invokeCall > rejectCheck)
        val windowFn = bridge.substring(
            bridge.indexOf("void javaMirrorSyncSensorWindow("),
            bridge.indexOf("void javaMirrorReconcilePrimarySensor("),
        )
        assertTrue(windowFn.contains("invokeMirrorAuthorizedSensorSync("))
        assertTrue(windowFn.contains("jhistorySyncSensorWindow"))
        assertTrue(cmdline.contains("void javaMirrorSyncSensorWindow("))

        assertTrue(commands.contains("mirrorSyncRecentSensorForPath(namesv, sendindex, startpos, cloneTransport"))
        assertTrue(commands.contains("mirrorPollHasExportableReading(hist, el, libreLanes)"))
        assertTrue(commands.contains("hist->getRawForPoll(el)"))
        assertTrue(commands.contains("earliestUpdatedTimeMs < anchorTimeMs"))
        assertTrue(commands.contains("javaMirrorSyncSensorWindow(serial.c_str(), windowStartMs"))
    }

    @Test
    fun cloneRetirementAndRosterRebuildShareOneMonitor() {
        val bluetooth = source("Common/src/main/java/tk/glucodata/SensorBluetooth.java")
            .replace(Regex("\\s+"), " ")
        val retireStart = bluetooth.indexOf("public static void retireCloneSensor")
        val rosterStart = bluetooth.indexOf("boolean updateDevicers()")
        assertTrue(retireStart >= 0 && rosterStart >= 0)
        assertTrue(bluetooth.substring(retireStart).contains("synchronized (gattcallbacks)"))
        val roster = bluetooth.substring(rosterStart)
        val rosterLock = roster.indexOf("synchronized (gattcallbacks)")
        val activeSnapshot = roster.indexOf("Natives.activeSensors()")
        assertTrue(rosterLock >= 0 && activeSnapshot > rosterLock)
    }

    @Test
    fun reconcileAndIobImportCommitUnderTheReceiverGate() {
        val registry = source("Common/src/main/java/tk/glucodata/CloneSensorRegistry.kt")
            .replace(Regex("\\s+"), " ")
        val access = source("Common/src/main/java/tk/glucodata/HistorySyncAccess.kt")
            .replace(Regex("\\s+"), " ")
        val snapshots = source("Common/src/mobile/java/tk/glucodata/OutboundApiJournalSnapshot.kt")
            .replace(Regex("\\s+"), " ")

        val reconcile = registry.substring(registry.indexOf("fun reconcilePrimaryCloneSensor"))
        assertTrue(reconcile.contains("whileReceptionEnabled"))
        assertTrue(access.contains("CloneSensorRegistry.whileReceptionEnabled"))

        val importStart = snapshots.indexOf("fun importCloneIobSnapshot")
        val importEnd = snapshots.indexOf("fun importFromJson", importStart)
        assertTrue(importStart >= 0 && importEnd > importStart)
        val importBody = snapshots.substring(importStart, importEnd)
        assertTrue(importBody.contains("CloneIobSnapshot.update(remote)"))
        assertTrue(importBody.contains("scheduleCloneIobRefresh(remote.timestampMillis)"))
        assertFalse(importBody.contains("broadcastIobSnapshot("))
        assertFalse(importBody.contains("JournalIobAccess.pushWatchserver("))
        assertFalse(importBody.contains("Notify.showoldglucose()"))
        assertTrue(snapshots.contains("cloneIobRefreshJob = journalChangedScope.launch"))

        val journalImport = snapshots.substring(
            snapshots.indexOf("fun importCloneJournalSnapshot"),
            snapshots.indexOf("fun importFromJson"),
        )
        assertTrue(journalImport.contains("cloneJournalImportMutex.withLock"))
        assertTrue(snapshots.contains("CloneSensorRegistry.whileReceptionEnabled"))
        val nativeSender = source("Common/src/main/cpp/datbackup.cpp")
        assertTrue(nativeSender.contains("senderConnectionGeneration()"))
        assertFalse(nativeSender.contains("lastConnectionIdentity"))
        val commandLine = source("Common/src/main/cpp/cmdline/main.cpp")
        assertTrue(commandLine.contains("javaExportCloneJournalSnapshot()"))
        assertTrue(commandLine.contains("javaImportCloneJournalSnapshot(const char *, int)"))

    }

    @Test
    fun cloneDisableClosesTheNativeGateBeforeWorkerTeardown() {
        val screen = source("Common/src/mobile/java/tk/glucodata/ui/MirrorSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")

        val prepare = screen.indexOf("Natives::prepareHostDeactivation")
        val worker = screen.indexOf("executor.execute")
        assertTrue(prepare >= 0 && worker > prepare)
        assertTrue(screen.contains("Natives.setHostDeactivated(index, deactivated)"))
        assertTrue(screen.contains("controlsEnabled = cloneConnections.isNotEmpty() && !CloneHostTransitionRunner.isRunning()"))
    }

    @Test
    fun turnRetransmissionNeverEntersLibjuiceWithTheAckMutexHeld() {
        val transport = source("Common/src/main/cpp/net/ICE/ICE_data.cpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(transport.contains("std::lock_guard<std::mutex> sendLock(sendMutex)"))
        assertTrue(transport.contains("lck.unlock(); rel_msec= sendpacket"))
        assertTrue(transport.contains("rel_msec= sendpacket(agent, trans_id,data,len, index, starttime2); lck.lock();"))
        assertTrue(transport.contains("lck.unlock(); con->endConnection();"))
    }

    @Test
    fun startHandshakeCannotTerminateANewerOrNotYetConnectedIceGeneration() {
        val transport = source("Common/src/main/cpp/net/ICE/ICE_data.cpp")
            .replace(Regex("\\s+"), " ")
        val receiveStart = transport.substring(
            transport.indexOf("case START:"),
            transport.indexOf("case ASK:"),
        )
        val sendStart = transport.substring(
            transport.indexOf("void ICE_data::sendStart"),
            transport.indexOf("uint32_t ICE_data::sendpacket"),
        )

        assertTrue(receiveStart.contains("con->isCurrentAgent(agent)"))
        assertTrue(sendStart.contains("con->isCurrentAgent(agent,generation)"))
        assertTrue(sendStart.contains("juice_get_state(agent)"))
        assertTrue(sendStart.contains("JUICE_STATE_CONNECTED"))
        assertTrue(sendStart.contains("JUICE_STATE_COMPLETED"))
        assertTrue(sendStart.contains("requestReconnectIfCurrent(agent,generation)"))
        assertFalse(sendStart.contains("sendWithError("))
    }

    @Test
    fun completedIceAndDuplicateIdentityLookupExposeTheLiveCloneRoute() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val status = source("Common/src/main/cpp/mirrorstatus.cpp")
            .replace(Regex("\\s+"), " ")

        val completed = ice.substring(
            ice.indexOf("case JUICE_STATE_COMPLETED:"),
            ice.indexOf("case JUICE_STATE_FAILED:"),
        )
        assertTrue(completed.contains("refreshSelectedCloneTransport(con,agent)"))
        assertTrue(status.contains("if (candidateTransport != clone_transport_unknown)"))
        assertTrue(status.contains("transport=candidateTransport; break;"))
    }

    @Test
    fun rendezvousRequestsAreBoundedAndCancelledWithTheirIceGeneration() {
        val https = source("Common/src/main/cpp/net/ICE/ContextHTTPS.cpp")
            .replace(Regex("\\s+"), " ")
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")
        val retryWait = ice.substring(
            ice.indexOf("static bool waitForCurrentAgent"),
            ice.indexOf("static HTTPSRequestOptions")
        )

        assertTrue(https.contains("O_NONBLOCK"))
        assertTrue(https.contains("deadline.pollMilliseconds()"))
        assertTrue(https.contains("cancelled->load(std::memory_order_acquire)"))
        assertTrue(https.contains("elapsedRealtimeMilliseconds()"))
        val attemptWait = ice.substring(
            ice.indexOf("static bool waitForAttempt"),
            ice.indexOf("static RendezvousAttemptResult stoppedAttempt"),
        )

        val failover = source("Common/src/main/cpp/net/ICE/RendezvousFailover.hpp")
            .replace(Regex("\\s+"), " ")
        assertTrue(ice.contains(".timeoutMilliseconds=10000"))
        assertTrue(ice.contains(".superseded=attempt?attempt->superseded:nullptr"))
        assertTrue(https.contains("superseded->load(std::memory_order_acquire)"))
        assertTrue(ice.contains("waitForAttempt(con,agent,generation,attempt,retryDelay)"))
        assertTrue(retryWait.contains("std::min<int64_t>(remaining,250)"))
        assertTrue(!retryWait.contains("sleep(1)"))
        assertTrue(attemptWait.contains("rendezvousRetryWake.wait("))
        assertTrue(attemptWait.contains("!attempt.isSuperseded()"))
        assertFalse(attemptWait.contains("sleep_for"))
        assertTrue(failover.contains("elapsedRealtimeMilliseconds"))
        assertTrue(failover.contains("std::min(remaining, maxSlice)"))
        assertTrue(connection.contains("cancelRendezvous();"))
    }

    @Test
    fun failedIceInitializationReleasesDiscoveryBeforeDestroyingAgent() {
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
        val localSignalHeader = source("Common/src/main/cpp/net/ICE/LocalICESignal.hpp")
        val failed = connection.substringAfter("if(!initAgent(theagent,allindex)||endConnect.load()||finish.load())")
            .substringBefore("return -1;")
        assertTrue(failed.indexOf("cancelLocalSignal();") in 0 until failed.indexOf("juice_destroy(current)"))
        val endConn = connection.substringAfter("void endConnection() override{")
            .substringAfter("if(initrunning.test_and_set())")
            .substringBefore("int  connect(")
        assertTrue(endConn.indexOf("cancelLocalSignal();") in 0 until endConn.indexOf("juice_destroy(wasagent)"))
        assertTrue(localSignalHeader.contains("class LocalICESignalSlot"))
        assertTrue(localSignalHeader.contains("std::lock_guard<std::mutex> lifecycleLock(lifecycleMutex)"))
    }

    @Test
    fun rejectedRendezvousGenerationRestartsWithoutWaitingForPacTimeout() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")
        val recovery = source("Common/src/main/cpp/net/ICE/RecoveryWakeLease.hpp")

        assertTrue(ice.contains("restartRejectedNegotiation(con,agent,generation,allindex"))
        assertTrue(ice.contains("local candidate rejected"))
        assertTrue(ice.contains("remote candidate stream unavailable"))
        assertTrue(ice.contains("generation rejected"))
        assertTrue(ice.contains("if(con->endConnect.load()||!stillworking(allindex))"))
        assertTrue(connection.contains("requestReconnectIfCurrent"))
        assertTrue(connection.contains("return claimIceRestart(endConnect,scope,"))
        assertTrue(recovery.replace(Regex("\\s+"), "").contains(
            "endConnect.compare_exchange_strong(expected,true)",
        ))
    }

    @Test
    fun peerGenerationWatchPublishesOffersAndSurvivesConnectionSuccess() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(ice.contains("static constexpr std::string_view path=\"/generation\""))
        assertTrue(ice.contains(".timeoutMilliseconds=50000"))
        assertTrue(ice.contains("if(code==400)"))
        assertTrue(ice.contains("generationWatchCapability.store(-1"))
        val startWatch = ice.substring(
            ice.indexOf("static void startPeerGenerationWatch"),
            ice.indexOf("static void getAddressesThread"),
        )
        assertTrue(startWatch.contains("if(side==givefirst) { std::thread(publishRendezvousGeneration"))
        assertTrue(startWatch.contains("else { std::thread(watchPeerGeneration"))
        assertTrue(ice.contains("peer generation changed\");"))
        assertFalse(ice.contains("con->cancelGenerationWatch(); con->setConnected();"))
        assertTrue(ice.contains("makerandom(random.data(),random.size())"))
        assertTrue(connection.contains("generationWatchCancellation"))
        assertTrue(connection.contains("generationWatchCapability.store(0"))
        assertFalse(connection.contains("preserveNextRendezvousGeneration"))
        assertFalse(ice.contains("preserveRendezvousGeneration"))
        assertTrue(connection.contains("cancelGenerationWatch();"))
        assertFalse(ice.contains("rendezvousGeneration.data()"))
    }

    @Test
    fun localSignalingWinnerReconcilesItsGenerationWithTheRemoteWatch() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val applyDescription = ice.substring(
            ice.indexOf("static bool applyRemoteDescription"),
            ice.indexOf("bool applyLocalICEDescription"),
        )
        val generationWatch = ice.substring(
            ice.indexOf("static void watchPeerGeneration"),
            ice.indexOf("static void startPeerGenerationWatch"),
        )
        val localSignal = source("Common/src/main/cpp/net/ICE/LocalICESignal.cpp")
            .replace(Regex("\\s+"), " ")
        val afterGenerationRequest = generationWatch.substring(
            generationWatch.indexOf("auto [body,code]=ContextHTTPS::getContext().putRequest"),
            generationWatch.indexOf("if(code==400)"),
        )

        assertTrue(applyDescription.contains("if(fromLocalNetwork) { con->cancelRendezvous(); }"))
        assertFalse(applyDescription.contains("con->cancelGenerationWatch();"))
        assertFalse(generationWatch.contains("con->isConnected.load()"))
        assertTrue(afterGenerationRequest.contains("cancellation&&cancellation->load(std::memory_order_acquire)"))
        assertTrue(ice.contains("currentAcceptedLocalPeerGeneration()"))
        assertTrue(ice.contains("PeerGenerationUpdate::AlignWithAuthenticatedLocal"))
        assertTrue(ice.contains("peer generation watch aligned with authenticated LAN generation"))
        assertTrue(localSignal.contains("data, generation"))
    }

    @Test
    fun localPeerGenerationChangesKeepTheOffererStable() {
        val localSignal = source("Common/src/main/cpp/net/ICE/LocalICESignal.cpp")
            .replace(Regex("\\s+"), " ")
        val peerChangeStart = localSignal.indexOf("if (peerChanged)")
        val peerChange = localSignal.substring(
            peerChangeStart,
            localSignal.indexOf("if (!echoMatches)", peerChangeStart),
        )

        assertTrue(peerChange.contains("if (side) {"))
        assertTrue(peerChange.contains("localICEPeerGenerationChanged(allindex, agent, agentGeneration)"))
        assertTrue(peerChange.contains("sendSnapshot(generation, SnapshotKind::Reply)"))
    }

    @Test
    fun iceStatusEscapesHtmlResetsStateOnTeardownAndAvoidsPollingLogSpam() {
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")
        val iceStatus = source("Common/src/main/cpp/ICEstatus.cpp")
        val mirrorStatus = source("Common/src/main/cpp/mirrorstatus.cpp")
        val backupJava = source("Common/src/main/cpp/backupjava.cpp")
        val wearSync = source("Common/src/main/java/tk/glucodata/WearSync2.kt")

        assertTrue(connection.contains("state.store(JUICE_STATE_DISCONNECTED);"))
        assertTrue(connection.contains("connectTime.store(0);"))
        assertTrue(iceStatus.contains("escapeHtml(host.getICEname())"))
        assertTrue(iceStatus.contains("escapeHtml(host.getnameif())"))
        assertTrue(iceStatus.contains("con->selectedAddresses()"))
        assertFalse(iceStatus.contains("juice_get_selected_addresses_inc_type"))
        assertFalse(iceStatus.contains("con->agent"))
        assertFalse(iceStatus.contains("ICEstatus size="))
        assertTrue(mirrorStatus.contains("activeRendezvousEndpoint()"))
        assertTrue(mirrorStatus.contains("escapeHtml(host.getnameif())"))
        assertFalse(backupJava.contains("isWearos("))
        val calibrationGuard = wearSync.substringAfter("fun onCalibrationChanged()")
            .substringBefore("fun onRequest(")
        assertTrue(calibrationGuard.indexOf("if (!wearCompanionEnabled()) return@execute") in
            0 until calibrationGuard.indexOf("serveDeep("))
    }

    @Test
    fun acceptedIceIdentityAndPersistentWatchAreWiredIntoRecovery() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
        val applyDescription = ice.substring(
            ice.indexOf("static bool applyRemoteDescription"),
            ice.indexOf("bool applyLocalICEDescription"),
        )
        assertTrue(applyDescription.indexOf("local->setAcceptedRemoteDescription(description)") >
            applyDescription.indexOf("if(result!=JUICE_ERR_SUCCESS)"))
        val watch = ice.substring(
            ice.indexOf("static void watchPeerGeneration"),
            ice.indexOf("static void publishRendezvousGeneration"),
        )
        assertTrue(watch.contains("runGenerationWatchRequests(active"))
        assertFalse(watch.contains("transientErrors"))
        assertTrue(watch.substringAfter("if(code!=200)").substringBefore("generationWatchCapability")
            .contains("return GenerationWatchResult::Retry"))
        assertTrue(watch.substringAfter("},[&](int seconds)").contains("while(active())"))
        assertTrue(watch.contains("cancellation->load(std::memory_order_acquire)"))
    }

    @Test
    fun rendezvousReceiverStillPublishesItsDescriptionAfterFetchingThePeer() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")
        val waitForDescription = ice.substring(
            ice.indexOf("static RendezvousAttemptResult waitonDescription"),
            ice.indexOf("static bool prepareLocalDescription"),
        )
        val putDescription = ice.substring(
            ice.indexOf("static RendezvousAttemptResult putDescription"),
            ice.indexOf("static bool exchangeDescriptions"),
        )
        val exchange = ice.substring(
            ice.indexOf("static bool exchangeDescriptions"),
            ice.indexOf("bool initAgent"),
        )

        // Only the LAN source may abandon a rendezvous request; a remote
        // description fetched through rendezvous must not skip the answer.
        assertTrue(waitForDescription.contains("if(con->remoteDescriptionWasLocal.load())"))
        assertFalse(waitForDescription.contains("if(con->remoteDescriptionSet.load()) { con->beginRendezvous()"))
        assertTrue(putDescription.contains("if(con->remoteDescriptionWasLocal.load())"))
        assertFalse(putDescription.contains("if(con->remoteDescriptionSet.load()) { con->beginRendezvous()"))
        // The answer upload never looks at remoteDescriptionSet before its PUT;
        // the flag only settles side 0 when another server's answer won.
        assertFalse(putDescription.substringBefore("putRequest(").contains("remoteDescriptionSet"))
        assertTrue(putDescription.indexOf("remoteDescriptionSet") >
            putDescription.indexOf("if(side!=givefirst|| applyRemoteDescription("))
        // The attempt that fetched the offer goes on to upload this side's answer.
        val afterOffer = exchange.substringAfter("if(offer!=RendezvousAttemptResult::Won) return offer;")
        assertTrue(afterOffer.indexOf("prepareLocalDescription(") in 0 until afterOffer.indexOf("putDescription("))
    }

    @Test
    fun candidateCompletionRequiresCurrentConnectedAgent() {
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
        val reader = ice.substring(ice.indexOf("static void getAddressesThread"),
            ice.indexOf("static void on_candidate1(juice_agent_t *agent, const char *sdp, void *user_ptr) {"))
        assertTrue(reader.contains("readRendezvousCandidates(active"))
        assertTrue(reader.contains("!con->endConnect.load()"))
        assertTrue(reader.contains("!con->remoteDescriptionWasLocal.load()"))
        assertTrue(reader.contains("cancellation->load(std::memory_order_acquire)"))
        assertTrue(reader.contains("if(!active()) return;"))
        assertTrue(reader.contains("CandidateStreamResult::ConnectedEnd&&con->isConnected.load()"))
        assertFalse(reader.contains("resbody.size()>= (sizeof(BackDescription )+20)"))
    }

    @Test
    fun recoveryWakeIsReceiverScopedBoundedAndJniReachable() {
        val policy = source("Common/src/main/java/tk/glucodata/CloneRecoveryWake.kt")
        assertTrue(policy.contains("@Keep"))
        assertTrue(policy.contains("wake.acquire(timeout)"))
        assertTrue(policy.contains("setReferenceCounted(false)"))
        assertFalse(policy.contains("wake.acquire()"))
        val bridge = source("Common/src/main/cpp/net/ICE/RecoveryWakeBridge.hpp")
        assertTrue(bridge.contains("\"acquire\", \"()J\""))
        assertTrue(bridge.contains("\"release\", \"(J)V\""))
        assertTrue(source("Common/src/main/cpp/backupjava.cpp").contains("initializeCloneRecoveryWake(env)"))
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
        assertTrue(connection.contains("protectRecovery&&side"))
        assertTrue(connection.contains("recoveryWake.connected(currentAgentGeneration())"))
        assertTrue(connection.contains("recoveryWake.cancel()"))
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
        assertTrue(ice.contains("\"local peer generation changed\",true"))
        assertTrue(ice.contains("\"peer generation changed\",true"))
        assertFalse(ice.contains("\"remote candidate stream unavailable\",true"))
        assertTrue(source("Common/src/main/java/tk/glucodata/CloneSensorRegistry.kt")
            .contains("CloneRecoveryWake.setReceptionEnabled(enabled)"))
        assertTrue(source("Common/src/main/java/tk/glucodata/keeprunning.java")
            .contains("CloneRecoveryWake.releaseAll();"))
    }

    @Test
    fun recoveryTraceSeparatesSuspendFromActiveWaitWithoutWakeLock() {
        val trace = source("Common/src/main/cpp/net/ICE/RecoveryTrace.hpp")
        assertTrue(trace.contains("CLOCK_MONOTONIC"))
        assertTrue(trace.contains("elapsedRealtimeMilliseconds()"))
        assertTrue(trace.contains("boot_ms=%lld mono_ms=%lld"))
        assertTrue(trace.contains("#ifndef NOLOG"))
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
        listOf("restart-requested", "restart-notified", "receiver-wait-begin", "receiver-wait-end",
            "receiver-commands-returned", "receiver-retry-pause-begin", "receiver-retry-pause-end",
            "receiver-connect-begin", "receiver-connect-end").forEach {
            assertTrue("Missing recovery stage $it", ice.contains("\"$it\""))
        }
    }

    /**
     * Managed-driver readings wake the stream without reconnecting, but the stream carries polls
     * only: a host lacking a sensor in sensors.dat gets one full update first, and
     * only that host, so one that stays offline costs the others nothing.
     */
    @Test
    fun streamOnlyWakeSendsANewSensorFirst() {
        val jni = source("Common/src/main/cpp/backupjava.cpp").replace(Regex("\\s+"), " ")

        assertTrue(jni.contains("host.startsensors <= lastsensor"))
        assertTrue(jni.contains("backup->wakeeach([data, lastsensor](int h)"))
        assertTrue(jni.contains("? Backup::wakeall : Backup::wakestream;"))
    }

    /** A web request asks only the phones this one mirrors from to send; it reconnected every peer. */
    @Test
    fun webRequestsWakeOnlyTheHostsThisPhoneReceivesFrom() {
        val backup = source("Common/src/main/cpp/datbackup.cpp").replace(Regex("\\s+"), " ")

        assertTrue(backup.contains("else if(sourcesOnly&&!host.receivedatafrom()) {"))
        assertTrue(backup.contains("void wakesender() { backup->getupdatedata()->wakesender(8 /*wakeall*/,true); }"))
    }

    /**
     * 2026-11-02: after overlapping reconnects the sender sat in s_recvni for hours waiting
     * for a handshake reply the receiver had already given up on. Its reads end like a TCP
     * socket's 60 s SO_RCVTIMEO; the receiver's stay open, since it idles between readings.
     */
    @Test
    fun senderReadsEndWhileReceiverReadsWait() {
        val transport = source("Common/src/main/cpp/net/ICE/ICE_data.cpp")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(connection.contains("icedata[0].receive(agent.load(),(char *)buf, len,60)"))
        assertTrue(connection.contains("icedata[1].receive(agent.load(),(char *)buf, len)"))
        assertTrue(transport.contains("std::chrono::steady_clock::now()+std::chrono::seconds(timeoutSecs)"))
    }

    @Test
    fun fastLocalConnectionPreservesTheFirstPeerRequest() {
        val transport = source("Common/src/main/cpp/net/ICE/ICE_data.hpp")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(transport.contains("void reStarted(bool preservePeerRequest=false)"))
        assertTrue(transport.contains("if(!preservePeerRequest) certain_try_acquire(doSend)"))
        assertTrue(connection.contains("const bool preservePeerRequest=isConnected.load()"))
        assertTrue(connection.contains("icedata[0].reStarted(preservePeerRequest)"))
        assertTrue(connection.contains("icedata[1].reStarted(preservePeerRequest)"))
    }

    /**
     * The screen saves itself and never rebuilds a live connection on its own: switches
     * are written as they are flipped, servers when the screen is left, and neither
     * path resets the network. The one explicit action is Apply, which exists only
     * while a changed server would otherwise wait for the next reconnect.
     */
    @Test
    fun hybridSettingsSaveThemselvesAndOnlyApplyRebuildsAConnection() {
        val screen = source("Common/src/mobile/java/tk/glucodata/ui/TurnServerSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")
        val hybrid = source("Common/src/mobile/java/tk/glucodata/ui/HybridSettingsContent.kt")
            .replace(Regex("\\s+"), " ")
        val connection = source("Common/src/main/cpp/net/ICE/ICEConnect.hpp")
            .replace(Regex("\\s+"), " ")

        // The content composable never touches native or the store.
        assertFalse(hybrid.contains("Natives."))
        assertFalse(hybrid.contains("CloneIceNetworkConfigStore"))
        // Leaving the screen saves the servers without a reconnect.
        assertTrue(screen.contains("onDispose { persistServers(draft, reconnect = false) }"))
        // Switches save as flipped, through a path with no reset in it.
        val switches = screen.substring(screen.indexOf("fun persistSwitches("), screen.indexOf("DisposableEffect"))
        assertFalse(switches.contains("resetnetwork"))
        assertTrue(screen.contains("if (next.switchesChanged(saved)) persistSwitches(next)"))
        // The only reset is behind the explicit Apply.
        assertTrue(Regex("Natives.resetnetwork\\(\\)").findAll(screen).count() == 1)
        assertTrue(screen.contains("if (reconnect) Natives.resetnetwork()"))
        assertTrue(screen.contains("saved = persistServers(draft.copy("))
        assertTrue(connection.contains("reloadNetworkConfig(getBackupHosts()[allindex])"))
    }

    /** Apply is inside the server it applies, and only while pressing it does something. */
    @Test
    fun applyLivesInsideTheChangedServerAndOnlyWhileARouteIsUp() {
        val hybrid = source("Common/src/mobile/java/tk/glucodata/ui/HybridSettingsContent.kt")
            .replace(Regex("\\s+"), " ")
        assertTrue(hybrid.contains("showApply = liveConnection && draft.turnValid && draft.turnChanged(saved)"))
        assertTrue(hybrid.contains("showApply = liveConnection && draft.rendezvousValid && draft.rendezvousChanged(saved)"))
        // Both rows sit inside the disclosed content of their card.
        assertTrue(Regex("ApplyRow\\(visible = showApply, onApply = onApply\\)").findAll(hybrid).count() == 2)
        // No footer, no dialog, nothing to explain.
        assertFalse(hybrid.contains("clone_switches_apply"))
        assertFalse(hybrid.contains("BackHandler"))
        assertFalse(hybrid.contains("AlertDialog( onDismissRequest = { confirmDiscard"))
    }

    /**
     * STUN over TURN needs a TURN server to point at. The switch cannot be reached
     * without one in the draft, and a draft that clears the server clears it too.
     */
    @Test
    fun stunOverTurnIsUnreachableWithoutATurnServer() {
        val hybrid = source("Common/src/mobile/java/tk/glucodata/ui/HybridSettingsContent.kt")
            .replace(Regex("\\s+"), " ")

        assertTrue(hybrid.contains("useTurnForStun = useTurnForStun && turnEndpoint != null"))
        val stunSwitch = hybrid.substring(hybrid.indexOf("R.string.clone_stun_short"))
            .substringBefore("position = CardPosition.BOTTOM")
        assertTrue(stunSwitch.contains("enabled = turnAvailable"))
        assertTrue(stunSwitch.contains("R.string.clone_stun_needs_server"))
    }

    @Test
    fun applyRollsBackTheTurnServerWhenTheStoreRefuses() {
        val screen = source("Common/src/mobile/java/tk/glucodata/ui/TurnServerSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")
        assertTrue(screen.contains("readTurnEndpoint() != nextTurn"))
        assertTrue(screen.contains("writeTurnEndpoint(previousTurn)"))
    }

    @Test
    fun cloneDiagnosticsExposeTheWinningSignalingPathSeparatelyFromDataRoute() {
        val status = source("Common/src/main/cpp/mirrorstatus.cpp")
            .replace(Regex("\\s+"), " ")
        val screen = source("Common/src/mobile/java/tk/glucodata/ui/MirrorSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")

        assertTrue(status.contains("getCloneSignalingSource"))
        assertTrue(status.contains("remoteDescriptionWasLocal.load() ? 1 : 2"))
        assertTrue(screen.contains("CloneDiagnosticRow(stringResource(R.string.clone_signaling), signaling)"))
        assertTrue(screen.contains("R.string.clone_lan_discovery_status"))
    }

    @Test
    fun turnDiagnosticsStaySpecific() {
        val mirrorSettings = source("Common/src/mobile/java/tk/glucodata/ui/MirrorSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")
        assertTrue(mirrorSettings.contains("CloneDiagnosticRow(stringResource(R.string.turnserver), turn)"))
    }

    @Test
    fun backgroundLivenessIsOptionalAndReceiverScoped() {
        val policy = source("Common/src/main/java/tk/glucodata/CloneBackgroundLiveness.kt")
            .replace(Regex("\\s+"), " ")
        val registry = source("Common/src/main/java/tk/glucodata/CloneSensorRegistry.kt")
            .replace(Regex("\\s+"), " ")
        val service = source("Common/src/main/java/tk/glucodata/keeprunning.java")
            .replace(Regex("\\s+"), " ")

        assertTrue(policy.contains("getBoolean(KEY_ENABLED, false)"))
        assertTrue(policy.contains("enabled && receptionEnabled && hasReceiver"))
        assertTrue(policy.contains("PowerManager.PARTIAL_WAKE_LOCK"))
        assertTrue(policy.contains("(Natives.getbackuphostreceive(index) and 2) != 0"))
        assertTrue(registry.contains("CloneBackgroundLiveness.sync()"))
        assertTrue(service.contains("CloneBackgroundLiveness.sync();"))
        assertTrue(service.contains("CloneBackgroundLiveness.release();"))

        assertFalse(CloneBackgroundLiveness.shouldHold(false, receptionEnabled = true, hasReceiver = true))
        assertFalse(CloneBackgroundLiveness.shouldHold(true, receptionEnabled = false, hasReceiver = true))
        assertFalse(CloneBackgroundLiveness.shouldHold(true, receptionEnabled = true, hasReceiver = false))
        assertTrue(CloneBackgroundLiveness.shouldHold(true, receptionEnabled = true, hasReceiver = true))
    }

    @Test
    fun hybridQrAppliesItsIceServicesBeforeStartingTheConnection() {
        val generator = source("Common/src/main/cpp/hostJson.cpp")
            .replace(Regex("\\s+"), " ")
        val screen = source("Common/src/mobile/java/tk/glucodata/ui/MirrorSettingsScreen.kt")
            .replace(Regex("\\s+"), " ")
        val startup = source("Common/src/main/java/tk/glucodata/Applic.java")
            .replace(Regex("\\s+"), " ")
        val configStore = source("Common/src/main/java/tk/glucodata/CloneIceNetworkConfig.kt")
            .replace(Regex("\\s+"), " ")
        val ice = source("Common/src/main/cpp/net/ICE/ICE.cpp")
            .replace(Regex("\\s+"), " ")

        assertTrue(generator.contains("const auto iceConfig=currentICEConfig()"))
        assertTrue(generator.contains("insertbool(inserter,\"stun\""))
        assertTrue(generator.contains("insertbool(inserter,\"cv\",false)"))
        assertTrue(generator.contains("R\"(,\"rv\":"))

        val saveConfig = screen.indexOf("CloneIceNetworkConfigStore.save")
        val createHost = screen.indexOf("val pos = Natives.changebackuphost")
        assertTrue(saveConfig >= 0 && createHost > saveConfig)
        assertTrue(screen.contains("rollbackNetworkConfiguration()"))

        val prepareConfig = startup.indexOf("CloneIceNetworkConfigStore.prepareForNativeStartup(this)")
        val loadNative = startup.indexOf("numio.setlibrary(this)")
        val validateConfig = startup.indexOf("CloneIceNetworkConfigStore.initialize(this)")
        assertTrue(prepareConfig >= 0 && loadNative > prepareConfig && validateConfig > loadNative)
        val prepareBody = configStore.substring(
            configStore.indexOf("fun prepareForNativeStartup"),
            configStore.indexOf("fun initialize"),
        )
        assertTrue(prepareBody.contains("applyToNative(load(context))"))
        assertFalse(prepareBody.contains("TurnServerNR"))
        assertTrue(ice.contains("const auto networkConfig=currentICEConfig()"))
        assertTrue(ice.contains("networkConfig.useTurnForStun&&has_configured_turn"))
        assertTrue(ice.contains("hostname,rendezvousPort"))
    }

}
