package dev.sebastiano.indexino.api

import dev.sebastiano.indexino.core.cache.ContentAddressedPackCache
import dev.sebastiano.indexino.core.cache.WorkspaceGenerationManifestStore
import dev.sebastiano.indexino.engine.AutoRefreshController
import dev.sebastiano.indexino.engine.FakeAutoRefreshScheduler
import dev.sebastiano.indexino.engine.NativeWorkspaceWatcher
import dev.sebastiano.indexino.engine.RuntimeSession
import dev.sebastiano.indexino.engine.RuntimeSnapshotDispatcher
import dev.sebastiano.indexino.engine.RuntimeSnapshotProtocol
import dev.sebastiano.indexino.model.CallQuery
import dev.sebastiano.indexino.model.CheckRequest
import dev.sebastiano.indexino.model.IndexFailureCategory
import dev.sebastiano.indexino.model.IndexinoInternalApi
import dev.sebastiano.indexino.model.NameMatchMode
import dev.sebastiano.indexino.model.PluginId
import dev.sebastiano.indexino.model.QueryOptions
import dev.sebastiano.indexino.model.ReferenceQuery
import dev.sebastiano.indexino.model.ResourceQuery
import dev.sebastiano.indexino.model.SourceFile
import dev.sebastiano.indexino.model.SourceOriginId
import dev.sebastiano.indexino.model.SymbolQuery
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@OptIn(IndexinoInternalApi::class)
@Suppress("TooManyFunctions", "LargeClass")
class InProcessIndexinoTest {
    private val tempDirs = mutableListOf<Path>()
    private var previousCacheDir: String? = null
    private lateinit var cacheDir: Path

    @BeforeEach
    fun setUp() {
        previousCacheDir = System.getProperty("indexino.cache.dir")
        cacheDir = Files.createTempDirectory("indexino-inproc-cache-")
        tempDirs.add(cacheDir)
        System.setProperty("indexino.cache.dir", cacheDir.toString())
    }

    @AfterEach
    fun tearDown() {
        if (previousCacheDir == null) {
            System.clearProperty("indexino.cache.dir")
        } else {
            System.setProperty("indexino.cache.dir", previousCacheDir)
        }
        tempDirs.asReversed().forEach { deleteRecursively(it) }
        tempDirs.clear()
    }

    @Test
    fun `repo scope publishes each manifest project without indexing workspace root`() =
        runBlocking {
            val workspace = copyGradleFixture()
            writeFile(
                workspace.resolve(".repo/manifest.xml"),
                """
                <manifest>
                  <project name="widgets" path="ui" revision="expected-ui"/>
                  <project name="library" path="core" revision="expected-core"/>
                </manifest>
                """
                    .trimIndent(),
            )
            val scope = IndexScope.repo()
            Indexino.connectBlocking(workspace).use { index ->
                val result = index.refresh(RefreshRequest.forScope(scope)).await()
                assertEquals(scope, result.scope)
                assertEquals(
                    mapOf("repo:widgets" to "expected-ui", "repo:library" to "expected-core"),
                    result.revision.origins.associate { it.originId.value to it.expectedRevision },
                )
                index.snapshot().use { snapshot ->
                    assertEquals(1, symbolCount(snapshot, "ActionButton"))
                    assertEquals(1, symbolCount(snapshot, "coreUtil"))
                    assertEquals(0, symbolCount(snapshot, "RootPanel"))
                }
            }
        }

    @Test
    fun `indexes a CRLF Kotlin source with original-file positions`() = runBlocking {
        val workspace = copyGradleFixture().toRealPath()
        val panel = workspace.resolve("ui/src/main/kotlin/Panel.kt")
        val crlf = Files.readString(panel).replace("\r\n", "\n").replace("\n", "\r\n")
        Files.writeString(panel, crlf, StandardCharsets.UTF_8)
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            index.snapshot().use { snapshot ->
                assertEquals(1, symbolCount(snapshot, "Panel"))
                assertEquals(1, symbolCount(snapshot, "ActionButton"))
                val callText = "ActionButton()"
                val callStart = crlf.indexOf(callText)
                val callEnd = callStart + callText.length - 1
                val expectedStart = positionAt(crlf, callStart)
                val expectedEnd = positionAt(crlf, callEnd)
                val call =
                    snapshot
                        .findCalls(CallQuery.to("ActionButton"), QueryOptions.page(limit = 10))
                        .items
                        .single()
                assertEquals(expectedStart.first, call.range.start.line)
                assertEquals(expectedStart.second, call.range.start.column)
                assertEquals(callStart, call.range.start.offset)
                assertEquals(expectedEnd.first, call.range.end.line)
                assertEquals(expectedEnd.second, call.range.end.column)
                assertEquals(callEnd, call.range.end.offset)

                val resourceOffset = crlf.indexOf("panel_label")
                val expectedResource = positionAt(crlf, resourceOffset)
                val usage =
                    snapshot
                        .findResourceUsages(
                            ResourceQuery.of(
                                packageName = null,
                                type = "string",
                                name = "panel_label",
                            ),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                        .single()
                assertEquals(expectedResource.first, usage.location.line)
                assertEquals(expectedResource.second, usage.location.column)
                assertEquals(resourceOffset, usage.location.offset)
            }
        }
    }

    @Test
    fun `rejected tentative parent hint audits an aliased source`() {
        runTentativeParentScenario(forceLaterFallback = true)
    }

    @Test
    fun `tentative parent refresh includes a same-length sibling without its own callback`() {
        runTentativeParentScenario(forceLaterFallback = false)
    }

    @Test
    fun `vanished same-parent temporary burst publishes provisional sibling facts`() {
        val workspace = copyGradleFixture().toRealPath()
        val source = workspace.resolve("ui/src/main/kotlin/Panel.kt")
        val sibling =
            writeFile(source.resolveSibling("Other.kt"), "package sample\nclass SourceB0\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val scheduler = FakeAutoRefreshScheduler()
        val index = Indexino.connectBlocking(workspace)
        val controller = createWiredController(workspace, index, scheduler)
        controllerRef = controller
        index.onSourcesResolvedForRuntime = controller::register
        index.onNativeFenceForRuntime = controller::beforeDiscoveryFence
        index.onBoundedParentInventoryForRuntime = controller::captureWarmParents
        try {
            runBlocking {
                index.refresh(request).await()
                Files.writeString(source, "package sample\nclass WarmA\n")
                val beforeWarm = scheduler.immediateSubmitted()
                controller.onPathChangedForTests(source)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                scheduler.awaitAndDrainImmediate(beforeWarm + 1)
                index.snapshot().use { assertEquals(1, symbolCount(it, "WarmA")) }
                assertEquals(
                    SnapshotFreshness.CURRENT,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )
                index.refresh(request).await()
                index.snapshot().use { pinned ->
                    assertEquals(1, symbolCount(pinned, "WarmA"))
                    val siblingMtime = Files.getLastModifiedTime(sibling)
                    Files.writeString(sibling, "package sample\nclass SourceB1\n")
                    Files.setLastModifiedTime(sibling, siblingMtime)
                    val temps =
                        (0 until 4).map { i ->
                            val temp = source.resolveSibling("burst-$i.tmp")
                            Files.writeString(temp, "package sample\nclass Burst$i\n")
                            Files.move(
                                temp,
                                source,
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                            temp
                        }
                    val beforeBurst = scheduler.immediateSubmitted()
                    temps.forEach(controller::onPathChangedForTests)
                    controller.onPathChangedForTests(source)
                    scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                    scheduler.awaitAndDrainImmediate(beforeBurst + 1)
                    index.snapshot().use { current ->
                        assertEquals(1, symbolCount(current, "Burst3"))
                        assertEquals(1, symbolCount(current, "SourceB1"))
                        assertEquals(SnapshotFreshness.PROVISIONAL, current.freshnessAtAcquisition)
                    }
                    assertEquals(1, symbolCount(pinned, "WarmA"))
                    assertEquals(1, symbolCount(pinned, "SourceB0"))
                    assertEquals(0, symbolCount(pinned, "Burst3"))
                    val failure =
                        assertThrows<IndexinoException> {
                            runBlocking { index.snapshot(FreshnessPolicy.AWAIT_CURRENT).close() }
                        }
                    assertEquals("current_unverified", failure.failure.code)
                    index.refresh(request).await()
                    index.snapshot(FreshnessPolicy.AWAIT_CURRENT).use { verified ->
                        assertEquals(SnapshotFreshness.CURRENT, verified.freshnessAtAcquisition)
                        assertEquals(1, symbolCount(verified, "Burst3"))
                    }
                }
            }
        } finally {
            controllerRef = null
            controller.close()
            index.close()
        }
    }

    @Test
    fun `unavailable published origin cannot supply a watcher capture`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        Indexino.connectBlocking(workspace).use { index ->
            index.onSourcesResolvedForRuntime = { _, _, _ -> }
            index.refresh(request).await()
            assertNotNull(index.topologyForWatch(request))
            WorkspaceGenerationManifestStore(
                    InProcessCacheLayout.cacheRoot(),
                    InProcessCacheLayout.workspaceId(workspace),
                )
                .markOriginsUnavailable(setOf("workspace"))
            assertNull(index.topologyForWatch(request))
        }
    }

    @Test
    fun `external publication during hinted refresh invalidates its capture`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val manifests =
            WorkspaceGenerationManifestStore(
                InProcessCacheLayout.cacheRoot(),
                InProcessCacheLayout.workspaceId(workspace),
            )
        Indexino.connectBlocking(workspace).use { index ->
            index.onSourcesResolvedForRuntime = { _, _, _ -> }
            index.refresh(request).await()
            val topology = checkNotNull(index.topologyForWatch(request))
            val external = checkNotNull(manifests.current()).copy(generation = "other-publisher")
            val edited = workspace.resolve("ui/src/main/kotlin/Panel.kt")
            Files.writeString(edited, "package sample\nclass Conflict\n")
            assertThrows<IndexinoException> {
                runBlocking {
                    index
                        .refresh(
                            request,
                            progress = { message ->
                                if (message == "index phase=publication state=started") {
                                    manifests.publish(external)
                                }
                            },
                            machineProgress = null,
                            topologyOverride = topology,
                            hintedPaths = setOf(edited),
                        )
                        .await()
                }
            }
            assertEquals(external.generation, manifests.current()?.generation)
        }
    }

    @Test
    fun `watcher coverage loss during inherited analysis cannot publish`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val manifests =
            WorkspaceGenerationManifestStore(
                InProcessCacheLayout.cacheRoot(),
                InProcessCacheLayout.workspaceId(workspace),
            )
        Indexino.connectBlocking(workspace).use { index ->
            index.onSourcesResolvedForRuntime = { _, _, _ -> }
            val first = index.refresh(request).await()
            val topology = checkNotNull(index.topologyForWatch(request))
            val edited = workspace.resolve("ui/src/main/kotlin/Panel.kt")
            Files.writeString(edited, "package sample\nclass BeforeOverflow\n")
            assertThrows<IndexinoException> {
                runBlocking {
                    index
                        .refresh(
                            request,
                            progress = {},
                            machineProgress = null,
                            topologyOverride = topology,
                            hintedPaths = setOf(edited),
                            watcherCoverageValid = { false },
                        )
                        .await()
                }
            }
            assertEquals(first.generation.value, manifests.current()?.generation)
            val reconciled = index.refresh(request).await()
            assertNotEquals(first.generation, reconciled.generation)
        }
    }

    @Test
    fun `covered hinted edit resolves origins incrementally and exactly`() = runBlocking {
        val workspace = copyGradleFixture().toRealPath()
        writeFile(workspace.resolve("notes.txt"), "untracked non-source\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val panel = workspace.resolve("ui/src/main/kotlin/Panel.kt")
        Indexino.connectBlocking(workspace).use { index ->
            index.onSourcesResolvedForRuntime = { _, _, _ -> }
            index.refresh(request).await()
            val topology = checkNotNull(index.topologyForWatch(request))
            Files.writeString(panel, "package sample\nclass IncrementalOrigins\n")
            val progress = CopyOnWriteArrayList<String>()
            val originStarted = CountDownLatch(1)
            val releaseOrigin = CountDownLatch(1)
            val storeStarted = CountDownLatch(1)
            val hintedRun = CompletableFuture.supplyAsync {
                runBlocking {
                    index
                        .refresh(
                            request,
                            progress = { message ->
                                progress.add(message)
                                if (message == "index phase=origin-resolution state=started") {
                                    originStarted.countDown()
                                    releaseOrigin.await(LONG_WAIT_SECONDS, TimeUnit.SECONDS)
                                }
                                if (message == "index phase=store-build state=started") {
                                    storeStarted.countDown()
                                }
                            },
                            machineProgress = null,
                            topologyOverride = topology,
                            hintedPaths = setOf(panel),
                            recursiveWatchRoot = workspace,
                        )
                        .await()
                }
            }
            val hinted =
                try {
                    assertTrue(originStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    assertTrue(storeStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    assertFalse(hintedRun.isDone)
                    releaseOrigin.countDown()
                    hintedRun.get(LONG_WAIT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    releaseOrigin.countDown()
                }
            assertEquals(RefreshOutcome.UPDATED, hinted.outcome)
            assertTrue(
                progress.contains("index origins incremental=1 full=0"),
                "progress=$progress",
            )
            listOf("refresh-queue", "refresh").forEach { phase ->
                val pattern = Regex("index phase=$phase state=completed durationMillis=\\d+")
                assertTrue(progress.any(pattern::matches), "Missing $phase completion in $progress")
            }
            val full = index.refresh(request).await()
            assertEquals(RefreshOutcome.UNCHANGED, full.outcome)
            assertEquals(hinted.generation, full.generation)

            Files.writeString(panel, "package sample\nclass UncoveredOrigins\n")
            val uncoveredProgress = CopyOnWriteArrayList<String>()
            val nextTopology = checkNotNull(index.topologyForWatch(request))
            index
                .refresh(
                    request,
                    progress = uncoveredProgress::add,
                    machineProgress = null,
                    topologyOverride = nextTopology,
                    hintedPaths = setOf(panel),
                )
                .await()
            assertTrue(
                uncoveredProgress.contains("index origins incremental=0 full=1"),
                "progress=$uncoveredProgress",
            )
        }
    }

    @Test
    fun `hinted edit inherits only from the generation this runtime captured`() = runBlocking {
        val workspace = copyGradleFixture().toRealPath()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val panel = workspace.resolve("ui/src/main/kotlin/Panel.kt")
        Indexino.connectBlocking(workspace).use { first ->
            first.onSourcesResolvedForRuntime = { _, _, _ -> }
            first.refresh(request).await()
            val capturedTopology = checkNotNull(first.topologyForWatch(request))
            Files.writeString(panel, "package sample\nclass WatcherUpdated\n")
            val progress = CopyOnWriteArrayList<String>()
            val updated =
                first
                    .refresh(
                        request,
                        progress = progress::add,
                        machineProgress = null,
                        topologyOverride = capturedTopology,
                        hintedPaths = setOf(panel),
                    )
                    .await()
            assertEquals(RefreshOutcome.UPDATED, updated.outcome)
            assertTrue(
                progress.any(Regex("index source-capture read=1 inherited=[1-9]\\d*")::matches),
                "progress=$progress",
            )
            assertTrue(progress.contains("index sources=reused watcher-capture"))
            assertFalse(progress.contains("index phase=source-resolution state=started"))
            first.snapshot().use { assertEquals(1, symbolCount(it, "WatcherUpdated")) }

            Indexino.connectBlocking(workspace).use { other ->
                Files.writeString(panel, "package sample\nclass OtherPublisher\n")
                other.refresh(request).await()
            }
            Files.writeString(panel, "package sample\nclass AfterOtherPublisher\n")
            val staleProgress = CopyOnWriteArrayList<String>()
            val reconciled =
                first
                    .refresh(
                        request,
                        progress = staleProgress::add,
                        machineProgress = null,
                        topologyOverride = capturedTopology,
                        hintedPaths = setOf(panel),
                    )
                    .await()
            assertEquals(RefreshOutcome.UPDATED, reconciled.outcome)
            assertFalse(staleProgress.contains("index topology=reused watcher-source-edit"))
            assertTrue(staleProgress.contains("index phase=source-resolution state=started"))
            assertTrue(
                staleProgress.any(Regex("index source-capture read=[1-9]\\d*.*")::matches),
                "progress=$staleProgress",
            )
            first.snapshot(FreshnessPolicy.AWAIT_CURRENT).use { snapshot ->
                assertEquals(SnapshotFreshness.CURRENT, snapshot.freshnessAtAcquisition)
                assertEquals(1, symbolCount(snapshot, "AfterOtherPublisher"))
                assertEquals(0, symbolCount(snapshot, "OtherPublisher"))
            }
        }
    }

    @Test
    fun `refresh reports generation publication separately from store build`() = runBlocking {
        val workspace = copyGradleFixture()
        val lines = CopyOnWriteArrayList<String>()
        Indexino.connectBlocking(workspace).use { index ->
            index.onSourcesResolvedForRuntime = { _, _, _ -> }
            index
                .refresh(
                    RefreshRequest.forScope(IndexScope.gradle(":ui")),
                    progress = lines::add,
                    machineProgress = null,
                )
                .await()
        }
        val started = lines.indexOf("index phase=publication state=started")
        val watcher = lines.indexOf("index phase=watcher-registration state=started")
        val capture = lines.indexOf("index phase=source-capture state=started")
        assertTrue(started >= 0, "Missing publication start in $lines")
        assertTrue(
            lines
                .subList(started + 1, lines.size)
                .any(Regex("index phase=publication state=completed durationMillis=\\d+")::matches),
            "Missing publication completion in $lines",
        )
        assertTrue(
            watcher >= 0 && watcher < capture && capture < started,
            "Bad phase order: $lines",
        )
        assertTrue(
            lines
                .subList(watcher + 1, capture)
                .any(
                    Regex("index phase=watcher-registration state=completed durationMillis=\\d+")::
                        matches
                ),
            "Missing watcher registration completion in $lines",
        )
    }

    @Test
    fun `unchanged refresh reuses current generation without packing the writer again`() =
        runBlocking {
            val workspace = copyGradleFixture()
            val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
            val manifests =
                WorkspaceGenerationManifestStore(
                    InProcessCacheLayout.cacheRoot(),
                    InProcessCacheLayout.workspaceId(workspace),
                )
            val original =
                Indexino.connectBlocking(workspace).use { first ->
                    val initial = first.refresh(request).await()
                    checkNotNull(manifests.current()).also {
                        assertEquals(initial.generation.value, it.generation)
                    }
                }
            val progress = CopyOnWriteArrayList<String>()
            Indexino.connectBlocking(workspace).use { second ->
                val result =
                    second
                        .refresh(request, progress = progress::add, machineProgress = null)
                        .await()
                assertEquals(RefreshOutcome.UNCHANGED, result.outcome)
                assertEquals(original, manifests.current())
                assertFalse(progress.contains("index phase=publication state=started"))
                second.snapshot().use { assertEquals(1, symbolCount(it, "Panel")) }
            }
        }

    @Test
    fun `manual refresh exposes paged symbols and references through a stable snapshot`() =
        runBlocking {
            val workspace = copyGradleFixture()
            val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
            Indexino.connectBlocking(workspace).use { index ->
                val handle = index.refresh(request)
                val result = handle.await()
                assertEquals(handle.id, result.refreshId)
                assertEquals(RefreshOutcome.UPDATED, result.outcome)
                assertTrue(result.changes.changedFileCount > 0)
                val snapshot = index.snapshot()
                assertEquals(SnapshotFreshness.UNKNOWN, snapshot.freshnessAtAcquisition)
                assertEquals(result.generation, snapshot.generation)
                assertEquals(result.revision, snapshot.revision)
                assertEquals(6, snapshot.basicFactSchemaVersion.value)

                val sourceFile =
                    SourceFile.of(
                        SourceOriginId.of("workspace"),
                        "ui/src/main/kotlin/Panel.kt",
                        "ui/src/main/kotlin/Panel.kt",
                    )
                val page =
                    snapshot.findSymbols(
                        SymbolQuery.inFile(sourceFile),
                        QueryOptions.page(limit = 2),
                    )
                assertEquals(2, page.items.size)
                assertTrue(page.hasMore)
                val cursor = checkNotNull(page.nextCursor)
                assertTrue(cursor.startsWith("indexino:v1:"))

                verifyHostQueryLimits(snapshot, cursor)
                assertTrue(
                    snapshot
                        .findSymbols(
                            SymbolQuery.inFile(sourceFile),
                            QueryOptions.after(limit = 10, cursor = cursor),
                        )
                        .items
                        .isNotEmpty()
                )
                val actionButton =
                    snapshot
                        .findSymbols(
                            SymbolQuery.named("ActionButton"),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                        .single()
                val legacyPanel =
                    snapshot
                        .findSymbols(
                            SymbolQuery.named("LegacyPanel")
                                .withKind("class")
                                .withMatch(NameMatchMode.EXACT),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                        .single()
                assertEquals(1, actionButton.location.column)
                assertEquals(1, legacyPanel.location.column)
                assertEquals(
                    1,
                    snapshot
                        .findReferences(
                            ReferenceQuery.to(actionButton.id),
                            QueryOptions.page(limit = 1),
                        )
                        .items
                        .size,
                )
                verifyInvalidAndClosedSnapshotQueries(
                    index = index,
                    snapshot = snapshot,
                    request = request,
                    workspace = workspace,
                    sourceFile = sourceFile,
                )
            }
        }

    @Test
    fun `selection plugin persists ranged findings and pages memoized check results`() =
        runBlocking {
            val workspace = copyGradleFixture()
            val pluginId = PluginId.of("dev.sebastiano.selection-context")
            val request = RefreshRequest.forScope(IndexScope.gradle(":ui")).withPlugin(pluginId)
            val check = CheckRequest.of(pluginId, "interactive-in-selection")
            val manifests =
                WorkspaceGenerationManifestStore(
                    InProcessCacheLayout.cacheRoot(),
                    InProcessCacheLayout.workspaceId(workspace),
                )
            Indexino.connectBlocking(workspace).use { index ->
                val base = index.refresh(request).await().generation
                index.snapshot().use { snapshot ->
                    val first = snapshot.runCheck(check, QueryOptions.page(limit = 1, offset = 0))
                    val second = snapshot.runCheck(check, QueryOptions.page(limit = 1, offset = 1))
                    assertEquals(1, first.items.size)
                    assertEquals(first.totalCount, first.items.size + second.items.size)
                    val finding = first.items.single()
                    assertEquals("ActionButton", finding.properties["callee"])
                    assertEquals("ui/src/main/kotlin/Panel.kt", finding.range?.start?.file?.path)
                    assertNotNull(finding.range?.start?.line)
                }
                Files.writeString(
                    workspace.resolve("ui/build.gradle.kts"),
                    Files.readString(workspace.resolve("ui/build.gradle.kts")) +
                        "\nandroid { namespace = \"test.new\" }\n",
                )
                index.refresh(request).await()
                assertEquals(base.value, manifests.current()?.baseGeneration)
                index.snapshot().use { overlaySnapshot ->
                    val findings =
                        overlaySnapshot.runCheck(check, QueryOptions.page(limit = 10)).items
                    assertEquals(listOf("ActionButton"), findings.map { it.properties["callee"] })
                }
            }
        }

    @Test
    fun `plugins do not analyze unless selected for refresh`() = runBlocking {
        val workspace = copyGradleFixture()
        val check =
            CheckRequest.of(
                PluginId.of("dev.sebastiano.selection-context"),
                "interactive-in-selection",
            )
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            index.snapshot().use { snapshot ->
                assertTrue(snapshot.runCheck(check, QueryOptions.page(limit = 10)).items.isEmpty())
            }
        }
    }

    @Test
    fun `refresh removes plugin findings for deleted source files`() = runBlocking {
        val workspace = copyGradleFixture()
        val pluginId = PluginId.of("dev.sebastiano.selection-context")
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui")).withPlugin(pluginId)
        val check = CheckRequest.of(pluginId, "interactive-in-selection")
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(request).await()
            Files.delete(workspace.resolve("ui/src/main/kotlin/Panel.kt"))
            index.refresh(request).await()
            index.snapshot().use { snapshot ->
                assertTrue(snapshot.runCheck(check, QueryOptions.page(limit = 10)).items.isEmpty())
            }
        }
    }

    @Test
    fun `stopping a refresh is idempotent and replays stopped terminal event`() = runBlocking {
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            val handle = index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui")))
            handle.stop()
            handle.stop()
            assertThrows<CancellationException> { runBlocking { handle.await() } }
            val events = handle.events().toList()
            assertEquals(2, events.size)
            assertTrue(events.first() is RefreshStarted)
            assertEquals(RefreshStopped::class, events.last()::class)
        }
    }

    @Test
    fun `completed refresh events replay to each collector`() = runBlocking {
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            val handle = index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui")))
            val first = handle.events().toList()
            val second = handle.events().toList()
            assertEquals(first, second)
            assertEquals(2, first.size)
            assertTrue(first.first() is RefreshStarted)
            assertTrue(first.last() is RefreshCompleted)
        }
    }

    @Test
    fun `connecting to a missing workspace reports invalid request`() {
        val missing = Files.createTempDirectory("indexino-missing-")
        Files.delete(missing)
        val failure = assertThrows<IndexinoException> { Indexino.connectBlocking(missing) }
        assertEquals(IndexFailureCategory.INVALID_REQUEST, failure.failure.category)
    }

    @Test
    fun `refreshes a non-Git Gradle workspace`() = runBlocking {
        val workspace = copyGradleFixture()
        deleteRecursively(workspace.resolve(".git"))
        Indexino.connectBlocking(workspace).use { index ->
            val result = index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            val origin = result.revision.origins.single()
            assertNull(origin.revision)
            assertTrue(origin.stateFingerprint.isNotBlank())
        }
    }

    @Test
    fun `embedded refresh persists one content snapshot across a concurrent edit and reopen`() =
        runBlocking {
            val workspace = copyGradleFixture()
            val panel = workspace.resolve("ui/src/main/kotlin/Panel.kt")
            Files.writeString(panel, "package sample\nclass AnalyzedPanel\n")
            val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
            val edited = AtomicBoolean()
            Indexino.connectBlocking(workspace).use { first ->
                first
                    .refresh(
                        request,
                        progress = { message ->
                            if (
                                message.contains("FileHashProducer") &&
                                    edited.compareAndSet(false, true)
                            ) {
                                Files.writeString(panel, "package sample\nclass ConcurrentPanel\n")
                            }
                        },
                        machineProgress = null,
                    )
                    .await()
                first.snapshot().use { snapshot ->
                    assertEquals(1, symbolCount(snapshot, "AnalyzedPanel"))
                    assertEquals(0, symbolCount(snapshot, "ConcurrentPanel"))
                }
            }
            assertTrue(edited.get())
            Indexino.connectBlocking(workspace).use { reopened ->
                reopened.snapshot().use { snapshot ->
                    assertEquals(1, symbolCount(snapshot, "AnalyzedPanel"))
                    assertEquals(0, symbolCount(snapshot, "ConcurrentPanel"))
                }
                val refreshed = reopened.refresh(request).await()
                assertEquals(RefreshOutcome.UPDATED, refreshed.outcome)
                reopened.snapshot().use { snapshot ->
                    assertEquals(0, symbolCount(snapshot, "AnalyzedPanel"))
                    assertEquals(1, symbolCount(snapshot, "ConcurrentPanel"))
                }
            }
        }

    @Test
    fun `a second client reopens the published pack snapshot`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val initialGeneration =
            Indexino.connectBlocking(workspace).use { first ->
                first.refresh(request).await().generation
            }
        Indexino.connectBlocking(workspace).use { second ->
            second.snapshot().use { assertEquals(1, symbolCount(it, "ActionButton")) }
        }
        val duringPublication = mutableListOf<Triple<String, Int, Int>>()
        Indexino.connectBlocking(workspace).use { third ->
            third.afterPublishGenerationStoreForTests = {
                third.afterPublishGenerationStoreForTests = null
                runBlocking {
                    third.snapshot().use { snapshot ->
                        assertEquals(SnapshotFreshness.UNKNOWN, snapshot.freshnessAtAcquisition)
                        duringPublication.add(
                            Triple(
                                snapshot.generation.value,
                                symbolCount(snapshot, "ActionButton"),
                                symbolCount(snapshot, "ChangedButton"),
                            )
                        )
                    }
                }
            }
            val panel = workspace.resolve("ui/src/main/kotlin/Panel.kt")
            Files.writeString(
                panel,
                Files.readString(panel).replace("ActionButton", "ChangedButton"),
            )
            third.refresh(request).await()
            assertEquals(listOf(Triple(initialGeneration.value, 1, 0)), duringPublication)
            third.snapshot().use { snapshot ->
                assertEquals(0, symbolCount(snapshot, "ActionButton"))
                assertEquals(1, symbolCount(snapshot, "ChangedButton"))
            }
        }
    }

    @Test
    fun `failed child origin refresh retains the published snapshot`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        Indexino.connectBlocking(workspace).use { index ->
            val initial = index.refresh(request).await()
            val settings = workspace.resolve("settings.gradle.kts")
            Files.writeString(
                settings,
                Files.readString(settings) + "\nincludeBuild(\"../missing-build\")\n",
            )
            assertThrows<IndexinoException> { runBlocking { index.refresh(request).await() } }
            index.snapshot().use { snapshot ->
                assertEquals(initial.generation, snapshot.generation)
                assertEquals(1, symbolCount(snapshot, "ActionButton"))
            }
        }
    }

    @Test
    fun `refresh maps topology resolution failures to IndexinoException`() {
        val workspace = Files.createTempDirectory("indexino-empty-repo-")
        tempDirs.add(workspace)
        writeFile(workspace.resolve("README"), "empty\n")
        initGitRepo(workspace)
        Indexino.connectBlocking(workspace).use { index ->
            val failure =
                assertThrows<IndexinoException> {
                    runBlocking {
                        index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
                    }
                }
            assertEquals(IndexFailureCategory.INTERNAL, failure.failure.category)
            assertEquals("internal", failure.failure.code)
            assertNotNull(failure.cause)
        }
    }

    @Test
    fun `refresh fails when observed includeDeps mismatches the requested scope`() {
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            index.observedIncludeDepsOverrideForTests = false
            try {
                val failure =
                    assertThrows<IndexinoException> {
                        runBlocking {
                            index
                                .refresh(
                                    RefreshRequest.forScope(
                                        IndexScope.gradle(":ui").includingDependencies()
                                    )
                                )
                                .await()
                        }
                    }
                assertEquals(IndexFailureCategory.TOPOLOGY, failure.failure.category)
                assertEquals("scope_include_deps_mismatch", failure.failure.code)
                assertTrue(failure.failure.retryable)
            } finally {
                index.observedIncludeDepsOverrideForTests = null
            }
        }
    }

    @Test
    fun `bazel scopes without includingDependencies refresh the target-only source set`() =
        runBlocking {
            val workspace = copyFixture(Path.of("src/test/resources/fixtures/bazel"), "bazel")
            Indexino.connectBlocking(workspace).use { index ->
                val result =
                    index
                        .refresh(RefreshRequest.forScope(IndexScope.bazel("//plugins/foo/ui:ui")))
                        .await()
                assertEquals(RefreshOutcome.UPDATED, result.outcome)
                assertFalse(result.scope.includesDependencies)
            }
        }

    @Test
    fun `gradle root scopes without includingDependencies fail rather than misreporting whole-repo`() {
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            val failure =
                assertThrows<IndexinoException> {
                    runBlocking {
                        index.refresh(RefreshRequest.forScope(IndexScope.gradle(":"))).await()
                    }
                }
            assertEquals(IndexFailureCategory.TOPOLOGY, failure.failure.category)
            assertEquals("scope_include_deps_mismatch", failure.failure.code)
            assertTrue(failure.failure.retryable)
        }
    }

    @Test
    fun `gradle root scopes refresh when includingDependencies matches whole-build topology`() =
        runBlocking {
            val workspace = copyGradleFixture()
            Indexino.connectBlocking(workspace).use { index ->
                val result =
                    index
                        .refresh(
                            RefreshRequest.forScope(IndexScope.gradle(":").includingDependencies())
                        )
                        .await()
                assertTrue(result.generation.value.isNotBlank())
            }
        }

    @Test
    fun `snapshot maps store open failures to IndexinoException INTERNAL`() = runBlocking {
        val canonicalCache = cacheDir.toRealPath()
        System.setProperty("indexino.cache.dir", canonicalCache.toString())
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            val chunksDir = canonicalCache.resolve("chunks")
            Files.walk(chunksDir).use { paths ->
                paths.filter(Files::isRegularFile).forEach { file ->
                    Files.writeString(file, "not a segment file")
                }
            }
            val failure = assertThrows<IndexinoException> { runBlocking { index.snapshot() } }
            assertEquals(IndexFailureCategory.INTERNAL, failure.failure.category)
            assertEquals("internal", failure.failure.code)
            assertNotNull(failure.cause)
        }
    }

    @Test
    fun `connect maps unresolvable workspace paths to IO IndexinoException`() {
        val workspace = copyGradleFixture()
        val previous = Indexino.canonicalWorkspacePathForTests
        Indexino.canonicalWorkspacePathForTests = {
            throw IOException("simulated unresolvable workspace")
        }
        try {
            val failure = assertThrows<IndexinoException> { Indexino.connectBlocking(workspace) }
            assertEquals(IndexFailureCategory.IO, failure.failure.category)
            assertEquals("workspace_path_unresolvable", failure.failure.code)
            assertTrue(failure.failure.retryable)
            assertTrue(failure.cause is IOException)
        } finally {
            Indexino.canonicalWorkspacePathForTests = previous
        }
    }

    @Test
    fun `close retains the shared generation without client copies`() = runBlocking {
        val workspace = copyGradleFixture()
        val index = Indexino.connectBlocking(workspace)
        val generation =
            index
                .refresh(RefreshRequest.forScope(IndexScope.gradle(":ui")))
                .await()
                .generation
                .value
        val shared = publishedPackFile(workspace, generation)
        assertTrue(Files.isRegularFile(shared))
        assertFalse(generationCopyExists(workspace, generation))
        index.close()
        assertTrue(Files.isRegularFile(shared))
        assertFalse(generationCopyExists(workspace, null))
    }

    @Test
    fun `published overlay reuses the shared base between unpinned snapshots`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val manifests =
            WorkspaceGenerationManifestStore(
                InProcessCacheLayout.cacheRoot(),
                InProcessCacheLayout.workspaceId(workspace),
            )
        val index = Indexino.connectBlocking(workspace)
        try {
            val base = index.refresh(request).await().generation
            Files.writeString(
                workspace.resolve("ui/src/main/kotlin/Panel.kt"),
                "package sample\nclass RetainedBasePanel\n",
            )
            val overlay = index.refresh(request).await().generation
            assertEquals(base.value, manifests.current()?.baseGeneration)
            val basePack = publishedPackFile(workspace, base.value)
            assertTrue(Files.isRegularFile(basePack))
            assertFalse(generationCopyExists(workspace, base.value))
            repeat(2) {
                index.snapshot().use { snapshot -> assertEquals(overlay, snapshot.generation) }
                assertTrue(Files.isRegularFile(basePack))
                assertFalse(generationCopyExists(workspace, base.value))
            }
            index.close()
            assertTrue(Files.isRegularFile(basePack))
            assertFalse(generationCopyExists(workspace, base.value))
        } finally {
            index.close()
        }
    }

    @Test
    fun `namespace edit replaces inherited resource facts in a published overlay`() = runBlocking {
        val workspace = Files.createTempDirectory("indexino-ns-edit-")
        tempDirs.add(workspace)
        writeFile(workspace.resolve("settings.gradle.kts"), "include(\":app\")\n")
        val buildFile =
            writeFile(
                workspace.resolve("app/build.gradle.kts"),
                "android { namespace = \"com.example.old\" }\n",
            )
        writeFile(
            workspace.resolve("app/src/main/res/values/strings.xml"),
            "<resources><string name=\"title\">Hello</string></resources>",
        )
        writeFile(
            workspace.resolve("app/src/main/kotlin/Screen.kt"),
            "class Screen { val title = R.string.title }\n",
        )
        initGitRepo(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val manifests =
            WorkspaceGenerationManifestStore(
                InProcessCacheLayout.cacheRoot(),
                InProcessCacheLayout.workspaceId(workspace),
            )
        Indexino.connectBlocking(workspace).use { index ->
            val base = index.refresh(request).await().generation
            Files.writeString(buildFile, "android { namespace = \"com.example.new\" }\n")
            index.refresh(request).await()
            assertEquals(base.value, manifests.current()?.baseGeneration)
            index.snapshot().use { snapshot ->
                val query = ResourceQuery.of(packageName = null, type = "string", name = "title")
                val resources = snapshot.findResources(query, QueryOptions.page(limit = 10)).items
                val usages = snapshot.findResourceUsages(query, QueryOptions.page(limit = 10)).items
                assertEquals(listOf("com.example.new"), resources.map { it.id.packageName })
                assertEquals(listOf("com.example.new"), usages.map { it.id.packageName })
            }
        }
    }

    @Test
    fun `refresh continues after initiator close and another client reopens it`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val index = Indexino.connectBlocking(workspace)
        index.afterPublishGenerationStoreForTests = { index.close() }
        val result =
            try {
                index.refresh(request).await()
            } finally {
                index.afterPublishGenerationStoreForTests = null
                index.close()
            }
        Indexino.connectBlocking(workspace).use { reopened ->
            reopened.snapshot().use { assertEquals(result.generation, it.generation) }
        }
    }

    @Test
    fun `close during same-generation refresh keeps pinned snapshot stores`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        val index = Indexino.connectBlocking(workspace)
        val first = index.refresh(request).await()
        val pinned = index.snapshot()
        index.afterPublishGenerationStoreForTests = { index.close() }
        try {
            val refreshed = index.refresh(request).await()
            assertEquals(first.generation, refreshed.generation)
            assertEquals(
                1,
                pinned
                    .findSymbols(SymbolQuery.named("ActionButton"), QueryOptions.page(limit = 1))
                    .items
                    .size,
            )
        } finally {
            index.afterPublishGenerationStoreForTests = null
            pinned.close()
            index.close()
        }
        assertFalse(generationCopyExists(workspace, first.generation.value))
    }

    @Test
    fun `findSymbols does not expose resource definitions before S10`() = runBlocking {
        val workspace = copyGradleFixture()
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            index.snapshot().use { snapshot ->
                assertTrue(
                    snapshot
                        .findSymbols(
                            SymbolQuery.named("main").withKind("resource"),
                            QueryOptions.page(limit = 20),
                        )
                        .items
                        .isEmpty()
                )
            }
        }
    }

    @Test
    fun `equal concurrent refresh requests join one shared handle`() = runBlocking {
        val workspace = copyGradleFixture()
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        Indexino.connectBlocking(workspace).use { clientA ->
            Indexino.connectBlocking(workspace).use { clientB ->
                val futureA = CompletableFuture.supplyAsync {
                    runBlocking { clientA.refresh(request).await() }
                }
                val futureB = CompletableFuture.supplyAsync {
                    runBlocking { clientB.refresh(request).await() }
                }
                val first = futureA.get(LONG_WAIT_SECONDS, TimeUnit.SECONDS)
                val second = futureB.get(LONG_WAIT_SECONDS, TimeUnit.SECONDS)
                assertEquals(first.refreshId, second.refreshId)
                clientA.snapshot().use {
                    assertEquals(first.generation, it.generation)
                    assertEquals(1, symbolCount(it, "ActionButton"))
                }
                clientB.snapshot().use {
                    assertEquals(second.generation, it.generation)
                    assertEquals(1, symbolCount(it, "ActionButton"))
                }
            }
        }
    }

    @Test
    fun `clients keep independent generation copies so reclaim cannot delete peers`() =
        runBlocking {
            val workspace = copyGradleFixture()
            val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
            Indexino.connectBlocking(workspace).use { clientA ->
                val firstGeneration = clientA.refresh(request).await().generation
                clientA.snapshot().use { pinned ->
                    Indexino.connectBlocking(workspace).use { clientB ->
                        clientB.refresh(request).await()
                        writeFile(
                            workspace.resolve("ui/src/main/kotlin/PeerRefresh.kt"),
                            "fun PeerRefresh() = Unit\n",
                        )
                        val secondGeneration = clientB.refresh(request).await().generation
                        assertNotEquals(firstGeneration, secondGeneration)
                        assertEquals(firstGeneration, pinned.generation)
                        assertEquals(1, symbolCount(pinned, "ActionButton"))
                    }
                }
            }
        }

    @Test
    fun `symbol ownerId prefers the enclosing definition in the same file`() = runBlocking {
        val workspace = copyGradleFixture()
        writeFile(
            workspace.resolve("ui/src/main/kotlin/OwnerA.kt"),
            "package owners\nclass SharedOwner { fun memberA() = Unit }\n",
        )
        writeFile(
            workspace.resolve("ui/src/main/kotlin/OwnerB.kt"),
            "package owners\nclass SharedOwner { fun memberB() = Unit }\n",
        )
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            index.snapshot().use { snapshot ->
                val owners =
                    snapshot
                        .findSymbols(
                            SymbolQuery.named("SharedOwner"),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                assertEquals(2, owners.size)
                val ownerA = owners.single { it.location.file.path.endsWith("OwnerA.kt") }
                val ownerB = owners.single { it.location.file.path.endsWith("OwnerB.kt") }
                val memberA =
                    snapshot
                        .findSymbols(SymbolQuery.named("memberA"), QueryOptions.page(limit = 10))
                        .items
                        .single()
                val memberB =
                    snapshot
                        .findSymbols(SymbolQuery.named("memberB"), QueryOptions.page(limit = 10))
                        .items
                        .single()
                assertEquals(ownerA.id, memberA.ownerId)
                assertEquals(ownerB.id, memberB.ownerId)
            }
        }
    }

    @Test
    fun `findReferences does not attach call sites to same-name properties`() = runBlocking {
        val workspace = copyGradleFixture()
        writeFile(
            workspace.resolve("ui/src/main/kotlin/SharedName.kt"),
            "val shared = 1\nfun shared(value: Int) = value\nfun useShared() { shared(2) }\n",
        )
        Indexino.connectBlocking(workspace).use { index ->
            index.refresh(RefreshRequest.forScope(IndexScope.gradle(":ui"))).await()
            index.snapshot().use { snapshot ->
                val symbols =
                    snapshot
                        .findSymbols(SymbolQuery.named("shared"), QueryOptions.page(limit = 10))
                        .items
                val property = symbols.single { it.kind == "property" }
                val function = symbols.single { it.kind == "function" }
                assertNotEquals(property.id, function.id)
                val propRefs =
                    snapshot
                        .findReferences(
                            ReferenceQuery.to(property.id),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                assertTrue(propRefs.none { it.arity != null })
                val funcRefs =
                    snapshot
                        .findReferences(
                            ReferenceQuery.to(function.id),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                assertEquals(1, funcRefs.size)
                val ref = funcRefs.single()
                assertEquals(function.id, ref.symbolId)
                assertEquals(1, ref.arity)
                assertFalse(property.id in ref.candidateSymbolIds)
            }
        }
    }

    @Test
    fun `snapshots pin immutable generations and definition identities`() = runBlocking {
        val workspace = copyGradleFixture()
        writeFile(
            workspace.resolve("ui/src/main/kotlin/Overloads.kt"),
            "fun overloaded() {}\nfun overloaded(value: Int) {}\nfun callOverloads() { overloaded(); overloaded(1) }\n",
        )
        val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        Indexino.connectBlocking(workspace).use { index ->
            val firstResult = index.refresh(request).await()
            val firstSnapshot = index.snapshot()
            val overloads =
                firstSnapshot
                    .findSymbols(SymbolQuery.named("overloaded"), QueryOptions.page(limit = 10))
                    .items
            assertEquals(2, overloads.map { it.id }.distinct().size)
            overloads.forEach { overload ->
                val refs =
                    firstSnapshot
                        .findReferences(
                            ReferenceQuery.to(overload.id),
                            QueryOptions.page(limit = 10),
                        )
                        .items
                assertEquals(1, refs.size)
                assertEquals(overload.id, refs.single().symbolId)
            }
            writeFile(
                workspace.resolve("ui/src/main/kotlin/AddedAfterSnapshot.kt"),
                "fun AddedAfterSnapshot() = Unit\n",
            )
            val secondResult = index.refresh(request).await()
            assertNotEquals(firstResult.generation, secondResult.generation)
            assertEquals(0, symbolCount(firstSnapshot, "AddedAfterSnapshot"))
            index.snapshot().use { secondSnapshot ->
                assertEquals(1, symbolCount(secondSnapshot, "AddedAfterSnapshot"))
            }
            val pluginResult =
                index
                    .refresh(request.withPlugin(PluginId.of("dev.sebastiano.selection-context")))
                    .await()
            assertEquals(secondResult.revision, pluginResult.revision)
            assertNotEquals(secondResult.generation, pluginResult.generation)
            assertEquals(firstResult.generation, firstSnapshot.generation)
            assertEquals(0, symbolCount(firstSnapshot, "AddedAfterSnapshot"))
            firstSnapshot.close()
            assertFalse(generationCopyExists(workspace, firstResult.generation.value))
        }
    }

    private fun runTentativeParentScenario(forceLaterFallback: Boolean) {
        val scenario = TentativeScenario(copyGradleFixture().toRealPath(), forceLaterFallback)
        scenario.run()
    }

    private fun createWiredController(
        workspace: Path,
        index: Indexino,
        scheduler: FakeAutoRefreshScheduler,
    ): AutoRefreshController =
        AutoRefreshController(
            workspace = workspace,
            mode = AutoRefreshMode.ENABLED,
            refresh = { received ->
                runBlocking {
                    val handle = index.refresh(received)
                    controllerRef?.onRefreshStarted(received, handle)
                    handle.await()
                }
            },
            topologyProvider = index::topologyForWatch,
            refreshWithTopology = { received, topology, paths, valid, root, tentative ->
                runBlocking {
                    val handle =
                        index.refresh(
                            received,
                            progress = {},
                            machineProgress = null,
                            topologyOverride = topology,
                            hintedPaths = paths,
                            watcherCoverageValid = valid,
                            recursiveWatchRoot = root,
                            tentative = tentative,
                        )
                    controllerRef?.onRefreshStarted(received, handle)
                    handle.await()
                }
            },
            nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
            tentativeParentHint = index::tentativeParentHint,
            nativeFlushForTests = {},
            clockNanos = scheduler::nowNanos,
            scheduler = scheduler,
        )

    private fun verifyInvalidAndClosedSnapshotQueries(
        index: Indexino,
        snapshot: IndexSnapshot,
        request: RefreshRequest,
        workspace: Path,
        sourceFile: SourceFile,
    ) = runBlocking {
        val invalidCursor =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findSymbols(
                        SymbolQuery.inFile(sourceFile),
                        QueryOptions.after(limit = 10, cursor = "not-a-cursor"),
                    )
                }
            }
        assertEquals(IndexFailureCategory.INVALID_REQUEST, invalidCursor.failure.category)
        val otherOrigin =
            SourceFile.of(
                SourceOriginId.of("other"),
                "ui/src/main/kotlin/Panel.kt",
                "ui/src/main/kotlin/Panel.kt",
            )
        assertTrue(
            snapshot
                .findSymbols(SymbolQuery.inFile(otherOrigin), QueryOptions.page(limit = 10))
                .items
                .isEmpty()
        )
        snapshot.close()
        val closedFailure =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findSymbols(SymbolQuery.named("Panel"), QueryOptions.page(limit = 10))
                }
            }
        assertEquals(IndexFailureCategory.CLOSED, closedFailure.failure.category)
        assertFalse(Files.exists(workspace.resolve(".indexino")))
        val unknownPlugin =
            assertThrows<IndexinoException> {
                runBlocking {
                    index.refresh(request.withPlugin(PluginId.of("dev.example.unknown")))
                }
            }
        assertEquals(IndexFailureCategory.INVALID_REQUEST, unknownPlugin.failure.category)
    }

    private fun verifyHostQueryLimits(snapshot: IndexSnapshot, cursor: String) = runBlocking {
        val hostMax = 10_000
        val sourceFile =
            SourceFile.of(
                SourceOriginId.of("workspace"),
                "ui/src/main/kotlin/Panel.kt",
                "ui/src/main/kotlin/Panel.kt",
            )
        val windowFailure =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findSymbols(
                        SymbolQuery.inFile(sourceFile),
                        QueryOptions.page(limit = hostMax, offset = 1),
                    )
                }
            }
        assertEquals("page_window_exceeds_maximum", windowFailure.failure.code)
        assertNull(
            snapshot
                .findSymbols(SymbolQuery.inFile(sourceFile), QueryOptions.page(limit = hostMax))
                .totalCount
        )
        val limitFailure =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findSymbols(
                        SymbolQuery.inFile(sourceFile),
                        QueryOptions.page(limit = hostMax + 1),
                    )
                }
            }
        assertEquals(IndexFailureCategory.INVALID_REQUEST, limitFailure.failure.category)
        assertEquals("limit_exceeds_maximum", limitFailure.failure.code)
        assertTrue(limitFailure.message.orEmpty().contains("10001"))
        assertTrue(limitFailure.message.orEmpty().contains("10000"))

        val afterFailure =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findSymbols(
                        SymbolQuery.inFile(sourceFile),
                        QueryOptions.after(limit = hostMax + 1, cursor = cursor),
                    )
                }
            }
        assertEquals("limit_exceeds_maximum", afterFailure.failure.code)

        val actionButton =
            snapshot
                .findSymbols(SymbolQuery.named("ActionButton"), QueryOptions.page(limit = 10))
                .items
                .single()
        val refLimitFailure =
            assertThrows<IndexinoException> {
                runBlocking {
                    snapshot.findReferences(
                        ReferenceQuery.to(actionButton.id),
                        QueryOptions.page(limit = hostMax + 1),
                    )
                }
            }
        assertEquals("limit_exceeds_maximum", refLimitFailure.failure.code)
    }

    private fun copyGradleFixture(): Path {
        val target = Files.createTempDirectory("indexino-gradle-ws-")
        tempDirs.add(target)
        copyTree(gradleTemplate, target)
        return target
    }

    private fun copyFixture(source: Path, prefix: String): Path {
        val target = Files.createTempDirectory("indexino-$prefix-")
        tempDirs.add(target)
        copyTree(source, target)
        initGitRepo(target)
        return target
    }

    private fun symbolCount(snapshot: IndexSnapshot, name: String): Int = runBlocking {
        snapshot.findSymbols(SymbolQuery.named(name), QueryOptions.page(limit = 10)).items.size
    }

    private fun publishedPackFile(workspace: Path, generation: String): Path {
        val cacheRoot = InProcessCacheLayout.cacheRoot()
        val manifest =
            WorkspaceGenerationManifestStore(
                    cacheRoot,
                    InProcessCacheLayout.workspaceId(workspace.toRealPath()),
                )
                .readGeneration(generation) ?: error("Missing manifest for generation $generation")
        val firstKey = (manifest.packKeys + manifest.overlayPackKeys).first()
        return ContentAddressedPackCache(cacheRoot).packPath(firstKey)
    }

    private fun generationCopyExists(workspace: Path, generation: String?): Boolean {
        val refsDir = InProcessCacheLayout.workspaceRoot(workspace.toRealPath()).resolve("refs")
        if (!Files.exists(refsDir)) return false
        val targetName = generation ?: "store"
        Files.walk(refsDir).use { paths ->
            return paths.anyMatch { Files.isDirectory(it) && it.fileName?.toString() == targetName }
        }
    }

    private fun positionAt(text: String, targetOffset: Int): Pair<Int, Int> {
        var line = 1
        var column = 1
        var index = 0
        while (index < targetOffset) {
            when (text[index]) {
                '\r' -> {
                    line++
                    column = 1
                    if (index + 1 < targetOffset && text[index + 1] == '\n') index++
                }
                '\n' -> {
                    line++
                    column = 1
                }
                else -> column++
            }
            index++
        }
        return line to column
    }

    private inner class TentativeScenario(
        private val workspace: Path,
        private val forceLaterFallback: Boolean,
    ) {
        private val source = workspace.resolve("ui/src/main/kotlin/Panel.kt")
        private val sibling =
            writeFile(source.resolveSibling("Other.kt"), "package sample\nclass SourceB0\n")
        private val temporary = source.resolveSibling("atomic.tmp")
        private val remote =
            writeFile(source.resolveSibling("remote/Remote.kt"), "package sample\nclass RemoteB0\n")
        private val request = RefreshRequest.forScope(IndexScope.gradle(":ui"))
        private val scheduler = FakeAutoRefreshScheduler()
        private val fullCaptures = AtomicInteger()
        private val seeded = CopyOnWriteArrayList<Int>()
        private val hinted = CopyOnWriteArrayList<Set<Path>>()
        private val tentativeLaunches = CopyOnWriteArrayList<Boolean>()
        private val rejectLaterHint = AtomicBoolean()
        private val index = Indexino.connectBlocking(workspace)
        private lateinit var controller: AutoRefreshController

        fun run() {
            controller =
                AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = { received ->
                        runBlocking {
                            val handle = index.refresh(received)
                            controller.onRefreshStarted(received, handle)
                            handle.await()
                        }
                    },
                    topologyProvider = index::topologyForWatch,
                    refreshWithTopology = { received, topology, paths, valid, root, tentative ->
                        hinted.add(paths)
                        tentativeLaunches.add(tentative)
                        runBlocking {
                            val handle =
                                index.refresh(
                                    received,
                                    progress = {},
                                    machineProgress = null,
                                    topologyOverride = topology,
                                    hintedPaths = paths,
                                    watcherCoverageValid = valid,
                                    recursiveWatchRoot = root,
                                    tentative = tentative,
                                )
                            controller.onRefreshStarted(received, handle)
                            handle.await()
                        }
                    },
                    nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                    tentativeParentHint = { req, unknown, known ->
                        if (rejectLaterHint.get()) null
                        else index.tentativeParentHint(req, unknown, known)
                    },
                    nativeFlushForTests = {},
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
            index.onSourcesResolvedForRuntime = { req, sources, roots ->
                fullCaptures.incrementAndGet()
                controller.register(req, sources, roots)
            }
            index.onNativeFenceForRuntime = controller::beforeDiscoveryFence
            index.onBoundedParentInventoryForRuntime = { req, sources ->
                controller.captureWarmParents(req, sources).also { seeded.add(it.size) }
            }
            try {
                stepAWarm()
                val pinned = stepBTentativeAtomicSave()
                try {
                    val tentative = stepCProvisionalPersistence()
                    try {
                        if (stepDAliasedHardlinkMutation(tentative)) {
                            stepESurvivingAddedSource(tentative)
                            pinned.close()
                            tentative.close()
                            controller.close()
                            index.close()
                            stepFReopenAndColdAudit()
                        }
                    } finally {
                        tentative.close()
                    }
                } finally {
                    pinned.close()
                }
            } finally {
                controller.close()
                index.close()
            }
        }

        private fun stepAWarm() = runBlocking {
            index.refresh(request).await()
            Files.writeString(source, "package sample\nclass WarmA\n")
            triggerAndDrain { controller.onPathChangedForTests(source) }
            index.snapshot().use { assertEquals(1, symbolCount(it, "WarmA")) }
            assertEquals(
                SnapshotFreshness.CURRENT,
                controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
            )
            assertTrue((seeded.lastOrNull() ?: 0) > 0)
        }

        private fun stepBTentativeAtomicSave(): IndexSnapshot {
            val pinned = runBlocking { index.snapshot() }
            val duringPublication = mutableListOf<Triple<String, Int, Int>>()
            index.afterPublishGenerationStoreForTests = {
                index.afterPublishGenerationStoreForTests = null
                runBlocking {
                    index.snapshot().use { snap ->
                        duringPublication.add(
                            Triple(
                                snap.generation.value,
                                symbolCount(snap, "SourceB0"),
                                symbolCount(snap, "ChangedA"),
                            )
                        )
                    }
                }
            }
            val siblingMtime = Files.getLastModifiedTime(sibling)
            Files.writeString(sibling, "package sample\nclass SourceB1\n")
            Files.setLastModifiedTime(sibling, siblingMtime)
            Files.writeString(temporary, "package sample\nclass ChangedA\n")
            Files.move(
                temporary,
                source,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            assertNotNull(index.tentativeParentHint(request, setOf(temporary), setOf(source)))
            triggerAndDrain {
                controller.onPathChangedForTests(workspace.resolve(".git/index"))
                controller.onPathChangedForTests(temporary)
                controller.onPathChangedForTests(source)
            }
            runBlocking {
                index.snapshot().use { current ->
                    assertEquals(1, symbolCount(current, "SourceB1"))
                    assertEquals(1, symbolCount(current, "ChangedA"))
                }
            }
            assertEquals(listOf(Triple(pinned.generation.value, 1, 0)), duringPublication)
            assertTrue(hinted.any { it.containsAll(setOf(source, sibling)) })
            assertTrue(tentativeLaunches.any { it })
            assertEquals(1, symbolCount(pinned, "SourceB0"))
            assertEquals(0, symbolCount(pinned, "SourceB1"))
            return pinned
        }

        private fun stepCProvisionalPersistence(): IndexSnapshot {
            val tentative = runBlocking { index.snapshot() }
            assertEquals("PROVISIONAL", tentative.freshnessAtAcquisition.value)
            assertEquals(1, symbolCount(tentative, "RemoteB0"))
            Files.writeString(source, "package sample\nclass OrdinaryAfterProvisional\n")
            triggerAndDrain { controller.onPathChangedForTests(source) }
            runBlocking {
                index.snapshot().use { current ->
                    assertEquals(1, symbolCount(current, "OrdinaryAfterProvisional"))
                    assertEquals(SnapshotFreshness.PROVISIONAL, current.freshnessAtAcquisition)
                }
            }
            return tentative
        }

        private fun stepDAliasedHardlinkMutation(tentative: IndexSnapshot): Boolean {
            val priorFullCaptures = fullCaptures.get()
            rejectLaterHint.set(forceLaterFallback)
            Files.createLink(temporary, remote)
            Files.writeString(temporary, "package sample\nclass RemoteB1\n")
            Files.delete(temporary)
            Files.writeString(temporary, "package sample\nclass ChangedAgain\n")
            Files.move(
                temporary,
                source,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            triggerAndDrain {
                controller.onPathChangedForTests(temporary)
                controller.onPathChangedForTests(source)
            }
            val fullAudit = fullCaptures.get() > priorFullCaptures
            if (forceLaterFallback) {
                assertTrue(fullAudit)
                runBlocking {
                    index.snapshot().use { current ->
                        assertEquals(1, symbolCount(current, "ChangedAgain"))
                        assertEquals(1, symbolCount(current, "RemoteB1"))
                        assertEquals(0, symbolCount(current, "RemoteB0"))
                        assertEquals(SnapshotFreshness.UNKNOWN, current.freshnessAtAcquisition)
                    }
                    index.snapshot(FreshnessPolicy.AWAIT_CURRENT).use { verified ->
                        assertEquals(SnapshotFreshness.CURRENT, verified.freshnessAtAcquisition)
                        assertEquals(1, symbolCount(verified, "RemoteB1"))
                    }
                }
                return false
            }
            if (!fullAudit) {
                verifyUnverifiedProvisionalAndDispatchers(tentative)
            }
            return true
        }

        private fun verifyUnverifiedProvisionalAndDispatchers(tentative: IndexSnapshot) =
            runBlocking {
                index.snapshot().use { current ->
                    assertEquals(1, symbolCount(current, "ChangedAgain"))
                    assertEquals(0, symbolCount(current, "RemoteB1"))
                    assertEquals(1, symbolCount(current, "RemoteB0"))
                    assertEquals("PROVISIONAL", current.freshnessAtAcquisition.value)
                }
                val failure =
                    assertThrows<IndexinoException> {
                        runBlocking { index.snapshot(FreshnessPolicy.AWAIT_CURRENT).close() }
                    }
                assertEquals("current_unverified", failure.failure.code)
                assertEquals(
                    SnapshotFreshness.CURRENT,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )

                val session = RuntimeSession()
                RuntimeSnapshotDispatcher(index, freshnessOverride = controller::freshness).use {
                    dispatcher ->
                    val lease =
                        RuntimeSnapshotProtocol.decodeAcquireResponse(
                            dispatcher.dispatch(
                                session,
                                RuntimeSnapshotProtocol.acquireCommand(FreshnessPolicy.PUBLISHED),
                            )
                        )
                    assertEquals(SnapshotFreshness.PROVISIONAL, lease.freshness)
                    val awaitFailure =
                        assertThrows<IndexinoException> {
                            dispatcher.dispatch(
                                session,
                                RuntimeSnapshotProtocol.acquireCommand(
                                    FreshnessPolicy.AWAIT_CURRENT
                                ),
                            )
                        }
                    assertEquals("current_unverified", awaitFailure.failure.code)
                    dispatcher.releaseSession(session)
                }
                RuntimeSnapshotDispatcher(index, freshnessOverride = { SnapshotFreshness.UNKNOWN })
                    .use { dispatcher ->
                        val lease =
                            RuntimeSnapshotProtocol.decodeAcquireResponse(
                                dispatcher.dispatch(
                                    session,
                                    RuntimeSnapshotProtocol.acquireCommand(
                                        FreshnessPolicy.PUBLISHED
                                    ),
                                )
                            )
                        assertEquals(SnapshotFreshness.UNKNOWN, lease.freshness)
                        dispatcher.releaseSession(session)
                    }
                val refreshed = index.refresh(request).await()
                assertEquals(RefreshOutcome.UPDATED, refreshed.outcome)
                index.snapshot(FreshnessPolicy.AWAIT_CURRENT).use { verified ->
                    assertEquals("CURRENT", verified.freshnessAtAcquisition.value)
                    assertEquals(1, symbolCount(verified, "RemoteB1"))
                }
                assertEquals(1, symbolCount(tentative, "RemoteB0"))
                assertEquals(0, symbolCount(tentative, "RemoteB1"))
                assertEquals("PROVISIONAL", tentative.freshnessAtAcquisition.value)
            }

        private fun stepESurvivingAddedSource(tentative: IndexSnapshot) {
            val added =
                writeFile(source.resolveSibling("Added.kt"), "package sample\nclass AddedSource\n")
            Files.writeString(temporary, "package sample\nclass WithAddedSource\n")
            Files.move(
                temporary,
                source,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            triggerAndDrain {
                controller.onPathChangedForTests(temporary)
                controller.onPathChangedForTests(added)
                controller.onPathChangedForTests(source)
            }
            runBlocking {
                index.snapshot().use { current ->
                    assertEquals(1, symbolCount(current, "WithAddedSource"))
                    assertEquals(1, symbolCount(current, "AddedSource"))
                }
            }
            assertEquals(0, symbolCount(tentative, "AddedSource"))
        }

        private fun stepFReopenAndColdAudit() = runBlocking {
            Indexino.connectBlocking(workspace).use { reopened ->
                reopened.snapshot(FreshnessPolicy.PUBLISHED).use { snapshot ->
                    assertEquals("UNKNOWN", snapshot.freshnessAtAcquisition.value)
                }
                val failure =
                    assertThrows<IndexinoException> {
                        runBlocking { reopened.snapshot(FreshnessPolicy.AWAIT_CURRENT).close() }
                    }
                assertEquals("current_unverified", failure.failure.code)
                RuntimeSnapshotDispatcher(reopened).use { dispatcher ->
                    val session = RuntimeSession()
                    val lease =
                        RuntimeSnapshotProtocol.decodeAcquireResponse(
                            dispatcher.dispatch(
                                session,
                                RuntimeSnapshotProtocol.acquireCommand(FreshnessPolicy.PUBLISHED),
                            )
                        )
                    assertEquals(SnapshotFreshness.UNKNOWN, lease.freshness)
                    dispatcher.releaseSession(session)
                }
            }
            Indexino.connectBlocking(workspace).use { cold ->
                val result = cold.refresh(request).await()
                assertEquals(RefreshOutcome.UNCHANGED, result.outcome)
                cold.snapshot(FreshnessPolicy.AWAIT_CURRENT).use { verified ->
                    assertEquals("CURRENT", verified.freshnessAtAcquisition.value)
                    assertEquals(1, symbolCount(verified, "AddedSource"))
                }
            }
        }

        private fun triggerAndDrain(notify: () -> Unit) {
            val before = scheduler.immediateSubmitted()
            notify()
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            scheduler.awaitAndDrainImmediate(before + 1)
        }
    }

    private class FakeNativeWatcher : NativeWorkspaceWatcher {
        @Volatile var alive = true

        override val isAlive: Boolean
            get() = alive

        override fun close() {
            alive = false
        }
    }

    @Volatile private var controllerRef: AutoRefreshController? = null

    companion object {
        private const val DEFAULT_DEBOUNCE = AutoRefreshController.DEFAULT_DEBOUNCE_MILLIS
        private const val WAIT_SECONDS = 5L
        private const val LONG_WAIT_SECONDS = 20L
        private var previousAttachMode: RuntimeAttachMode? = null
        private lateinit var gradleTemplate: Path

        @JvmStatic
        @BeforeAll
        fun initTemplate() {
            previousAttachMode = Indexino.defaultRuntimeAttachModeForTests
            Indexino.defaultRuntimeAttachModeForTests = RuntimeAttachMode.IN_PROCESS
            gradleTemplate = Files.createTempDirectory("indexino-gradle-template-")
            copyTree(Path.of("src/test/resources/gradle-fixtures/multi-module"), gradleTemplate)
            initGitRepo(gradleTemplate)
        }

        @JvmStatic
        @AfterAll
        fun cleanTemplate() {
            Indexino.defaultRuntimeAttachModeForTests = previousAttachMode
            if (::gradleTemplate.isInitialized) deleteRecursively(gradleTemplate)
        }

        private fun writeFile(path: Path, content: String): Path {
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
            return path
        }

        private fun copyTree(source: Path, target: Path) {
            Files.walk(source).use { paths ->
                paths.forEach { current ->
                    val destination = target.resolve(source.relativize(current).toString())
                    if (Files.isDirectory(current)) {
                        Files.createDirectories(destination)
                    } else {
                        Files.createDirectories(destination.parent)
                        Files.copy(current, destination, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }

        private fun initGitRepo(root: Path) {
            runGit(root, "init")
            runGit(root, "config", "user.name", "Test User")
            runGit(root, "config", "user.email", "test@example.com")
            runGit(root, "add", ".")
            runGit(root, "-c", "commit.gpgsign=false", "commit", "-m", "initial fixture")
        }

        private fun runGit(root: Path, vararg args: String) {
            val process =
                ProcessBuilder(listOf("git") + args)
                    .directory(root.toFile())
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            check(exitCode == 0) { "git ${args.joinToString(" ")} failed ($exitCode): $output" }
        }

        private fun deleteRecursively(root: Path) {
            if (!Files.exists(root)) return
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }
}
