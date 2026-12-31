package dev.sebastiano.indexino.engine

import dev.sebastiano.indexino.api.AutoRefreshMode
import dev.sebastiano.indexino.api.FreshnessPolicy
import dev.sebastiano.indexino.api.IndexChanges
import dev.sebastiano.indexino.api.IndexScope
import dev.sebastiano.indexino.api.RefreshHandle
import dev.sebastiano.indexino.api.RefreshRequest
import dev.sebastiano.indexino.api.RefreshResult
import dev.sebastiano.indexino.api.SnapshotFreshness
import dev.sebastiano.indexino.model.IndexinoInternalApi
import dev.sebastiano.indexino.model.RefreshId
import dev.sebastiano.indexino.model.SourceOriginId
import dev.sebastiano.indexino.model.SourceOriginRevision
import dev.sebastiano.indexino.model.WorkspaceGenerationId
import dev.sebastiano.indexino.model.WorkspaceRevision
import dev.sebastiano.indexino.producer.IndexedSource
import dev.sebastiano.indexino.topology.TopologyResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(IndexinoInternalApi::class)
@Suppress("TooManyFunctions")
class AutoRefreshControllerTest {
    @TempDir lateinit var tempDir: Path

    @Test
    fun `native startup failure falls back to directory watches`() {
        val workspace = createWorkspace("startup-fallback")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                nativeWorkspaceWatcher = { _, _, _ -> error("fake native startup failure") },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, emptyList(), listOf(workspace))
                assertTrue(workspace in controller.polledDirectoriesForTests())
            }
    }

    @Test
    fun `repo scope watches manifest includes and local manifests for topology changes`() {
        val workspace = createWorkspace("repo-watches")
        val manifestsDir = workspace.resolve(".repo/manifests")
        val localManifestsDir = workspace.resolve(".repo/local_manifests")
        Files.createDirectories(manifestsDir)
        Files.createDirectories(localManifestsDir)
        writeFile(
            manifestsDir.resolve("projects.xml"),
            "<manifest><project name=\"app\" path=\"app\"/></manifest>",
        )
        writeFile(
            workspace.resolve(".repo/manifest.xml"),
            "<manifest><include name=\"manifests/projects.xml\"/></manifest>",
        )
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.repo())
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                nativeWorkspaceWatcher = { _, _, _ -> error("force fallback") },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(
                        IndexedSource.workspace(workspace, workspace.relativize(source).toString())
                    ),
                    listOf(workspace),
                )
                val watched = controller.directoriesForTests(request)
                assertTrue(workspace.resolve(".repo") in watched)
                assertTrue(manifestsDir in watched)
                assertTrue(localManifestsDir in watched)
            }
    }

    @Test
    fun `dead native worker loses coverage and installs fallback keys`() {
        val workspace = createWorkspace("dead-native")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val native = FakeNativeWatcher()
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                reconciliationIntervalMillis = 10L,
                nativeWorkspaceWatcher = { _, _, _ -> native },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, emptyList(), listOf(workspace))
                assertTrue(controller.polledDirectoriesForTests().isEmpty())
                native.alive = false
                scheduler.advanceByMillis(10L)
                assertTrue(workspace in controller.polledDirectoriesForTests())
                assertTrue(controller.dirtyEpochForTests(request) > 0L)
            }
    }

    @Test
    fun `explicit refresh coalescing with pending automatic launch retains the edit`() {
        val workspace = createWorkspace("coalesce-explicit")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val explicitResult = CompletableFuture<RefreshResult>()
        val launches = AtomicInteger()
        val successor = CountDownLatch(1)
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    if (launches.incrementAndGet() == 1) {
                        val handle =
                            RefreshHandle.inFlight(
                                RefreshId.of("explicit"),
                                explicitResult,
                                CompletableFuture(),
                                {},
                            )
                        controller.onRefreshStarted(received, handle, automatic = false)
                        controller.onRefreshStarted(received, handle, automatic = true)
                    } else {
                        successor.countDown()
                    }
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, listOf(indexed(workspace, source)))
            it.onPathChangedForTests(source)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertEquals(1, launches.get())
            val before = scheduler.immediateSubmitted()
            explicitResult.complete(successfulResult(request, RefreshId.of("explicit")))
            scheduler.awaitAndDrainImmediate(before + 1)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertTrue(successor.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(2, launches.get())
        }
    }

    @Test
    fun `source event between watch arming and handle registration retains successor`() {
        val workspace = createWorkspace("arming-gap")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val successor = CountDownLatch(1)
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { successor.countDown() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)))
                controller.onPathChangedForTests(source)
                val before = scheduler.immediateSubmitted()
                val id = RefreshId.of("arming-gap")
                controller.onRefreshStarted(
                    request,
                    RefreshHandle(id, successfulResult(request, id)),
                )
                scheduler.awaitAndDrainImmediate(before + 1)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertTrue(successor.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
    }

    @Test
    fun `successful explicit refresh drops hints only when no newer edit exists`() {
        listOf(false, true).forEach { newerEdit ->
            val workspace = createWorkspace("explicit-hints-$newerEdit")
            val dir = workspace.resolve("app/src/main/kotlin")
            val first = writeFile(dir.resolve("First.kt"), "class First\n")
            val second = writeFile(dir.resolve("Second.kt"), "class Second\n")
            val last = writeFile(dir.resolve("Last.kt"), "class Last\n")
            val sources = listOf(first, second, last).map { indexed(workspace, it) }
            val topology = topologyFor(sources)
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val hints = CopyOnWriteArrayList<Set<Path>>()
            val resultFuture = CompletableFuture<RefreshResult>()
            AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = {},
                    topologyProvider = { topology },
                    refreshWithTopology = { _, _, paths, _, _, _ -> hints.add(paths) },
                    nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
                .use { controller ->
                    controller.register(request, sources, listOf(workspace))
                    controller.onPathChangedForTests(first)
                    controller.onPathChangedForTests(second)
                    controller.register(request, sources, listOf(workspace))
                    val handle =
                        RefreshHandle.inFlight(
                            RefreshId.of("explicit"),
                            resultFuture,
                            CompletableFuture(),
                            {},
                        )
                    controller.onRefreshStarted(request, handle, automatic = false)
                    if (newerEdit) controller.onPathChangedForTests(last)
                    val before = scheduler.immediateSubmitted()
                    resultFuture.complete(successfulResult(request, handle.id))
                    scheduler.awaitAndDrainImmediate(before + 1)
                    if (!newerEdit) {
                        assertEquals(
                            SnapshotFreshness.CURRENT,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                        controller.onPathChangedForTests(last)
                    }
                    scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                    assertEquals(1, hints.size)
                    if (newerEdit) {
                        assertTrue(last in hints.single())
                    } else {
                        assertEquals(setOf(last), hints.single())
                    }
                }
        }
    }

    @Test
    fun `full capture after handle registration covers earlier hints but not later edits`() {
        listOf(null, "Last.kt", "First.kt", "BUILD.bazel").forEach { newerPath ->
            val workspace = createWorkspace("full-capture-${newerPath ?: "none"}")
            val dir = workspace.resolve("app/src/main/kotlin")
            val first = writeFile(dir.resolve("First.kt"), "class First\n")
            val second = writeFile(dir.resolve("Second.kt"), "class Second\n")
            val last = writeFile(dir.resolve("Last.kt"), "class Last\n")
            val buildFile = writeFile(workspace.resolve("BUILD.bazel"), "# build\n")
            val sources = listOf(first, second, last).map { indexed(workspace, it) }
            val topology = topologyFor(sources)
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val full = AtomicInteger()
            val hinted = CopyOnWriteArrayList<Set<Path>>()
            val resultFuture = CompletableFuture<RefreshResult>()
            AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = { full.incrementAndGet() },
                    topologyProvider = { topology },
                    refreshWithTopology = { _, _, paths, _, _, _ -> hinted.add(paths) },
                    nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
                .use { controller ->
                    controller.register(request, sources, listOf(workspace))
                    val handle =
                        RefreshHandle.inFlight(
                            RefreshId.of("explicit"),
                            resultFuture,
                            CompletableFuture(),
                            {},
                        )
                    controller.onRefreshStarted(request, handle, automatic = false)
                    controller.onPathChangedForTests(first)
                    controller.onPathChangedForTests(second)
                    controller.register(request, sources, listOf(workspace))
                    if (newerPath != null) {
                        val changed =
                            if (newerPath == "BUILD.bazel") buildFile else dir.resolve(newerPath)
                        controller.onPathChangedForTests(changed)
                    }
                    val before = scheduler.immediateSubmitted()
                    resultFuture.complete(successfulResult(request, handle.id))
                    scheduler.awaitAndDrainImmediate(before + 1)
                    if (newerPath == null) {
                        assertEquals(
                            SnapshotFreshness.CURRENT,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                        controller.onPathChangedForTests(last)
                    }
                    scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                    if (newerPath == "BUILD.bazel") {
                        assertEquals(1, full.get())
                        assertTrue(hinted.isEmpty())
                    } else {
                        assertEquals(0, full.get())
                        assertEquals(listOf(setOf(dir.resolve(newerPath ?: "Last.kt"))), hinted)
                    }
                }
        }
    }

    @Test
    fun `topology edit during resolution requires full successor despite later source capture`() {
        listOf(false, true).forEach { editAfterTopology ->
            val workspace = createWorkspace("topology-edit-$editAfterTopology")
            val source =
                writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
            val buildFile = writeFile(workspace.resolve("app/build.gradle.kts"), "// build\n")
            val sources = listOf(indexed(workspace, source))
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val launches = AtomicInteger()
            val resultFuture = CompletableFuture<RefreshResult>()
            AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = { launches.incrementAndGet() },
                    nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
                .use { controller ->
                    controller.register(request, sources, listOf(workspace))
                    val handle =
                        RefreshHandle.inFlight(
                            RefreshId.of("topo-race"),
                            resultFuture,
                            CompletableFuture(),
                            {},
                        )
                    controller.onRefreshStarted(request, handle, automatic = false)
                    if (!editAfterTopology) controller.onPathChangedForTests(buildFile)
                    controller.onTopologyResolutionStarted(request, handle.id.value)
                    if (editAfterTopology) controller.onPathChangedForTests(buildFile)
                    controller.register(request, sources, listOf(workspace))
                    val before = scheduler.immediateSubmitted()
                    resultFuture.complete(successfulResult(request, handle.id))
                    scheduler.awaitAndDrainImmediate(before + 1)
                    if (editAfterTopology) {
                        assertEquals(
                            SnapshotFreshness.DIRTY,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                        scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                        assertEquals(1, launches.get())
                    } else {
                        assertEquals(
                            SnapshotFreshness.CURRENT,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                        scheduler.advanceByMillis(DEFAULT_DEBOUNCE * 2)
                        assertEquals(0, launches.get())
                    }
                }
        }
    }

    @Test
    fun `one nested FSEvents path produces one epoch even with several ancestor watches`() {
        val workspace = createWorkspace("nested-epoch")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)), listOf(workspace))
                assertTrue(controller.directoriesForTests(request).size > 1)
                controller.onPathChangedForTests(source)
                assertEquals(1L, controller.dirtyEpochForTests(request))
            }
    }

    @Test
    fun `git bookkeeping inside a watched workspace does not dirty the scope`() {
        val workspace = createWorkspace("git-churn")
        Files.createDirectories(workspace.resolve(".git"))
        Files.createDirectories(workspace.resolve("nested/.git"))
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)), listOf(workspace))
                controller.onPathChangedForTests(workspace.resolve(".git/index.lock"))
                controller.onPathChangedForTests(workspace.resolve(".git/index"))
                controller.onPathChangedForTests(workspace.resolve("nested/.git/index"))
                assertEquals(0L, controller.dirtyEpochForTests(request))
                controller.onPathChangedForTests(workspace.resolve("nested/.git"))
                assertEquals(1L, controller.dirtyEpochForTests(request))
                controller.onPathChangedForTests(source)
                assertEquals(2L, controller.dirtyEpochForTests(request))
            }
    }

    @Test
    fun `native workspace watcher keeps polling registrations to external roots`() {
        val workspace = createWorkspace("external-polling-ws")
        val externalRoot = createWorkspace("external-polling-ext")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val externalSource =
            writeFile(externalRoot.resolve("src/main/kotlin/Convention.kt"), "class Convention\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        var nativeRoot: Path? = null
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                nativeWorkspaceWatcher = { root, _, _ ->
                    nativeRoot = root
                    FakeNativeWatcher()
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(
                        indexed(workspace, source),
                        indexed(externalRoot, externalSource, "ext"),
                    ),
                    listOf(workspace, externalRoot),
                )
                assertEquals(workspace, nativeRoot)
                assertTrue(controller.directoriesForTests(request).any { it.startsWith(workspace) })
                val polled = controller.polledDirectoriesForTests()
                assertTrue(polled.isNotEmpty())
                assertTrue(polled.none { it.startsWith(workspace) })
                assertEquals(
                    SnapshotFreshness.CURRENT,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )
            }
    }

    @Test
    fun `watcher overflow after claiming a hint forces full reconciliation`() {
        val workspace = createWorkspace("overflow-after-claim")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val sources = listOf(indexed(workspace, source))
        val topology = topologyFor(sources)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val full = AtomicInteger()
        val hinted = AtomicInteger()
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { full.incrementAndGet() },
                topologyProvider = {
                    controller.onWatcherOverflowForTests()
                    topology
                },
                refreshWithTopology = { _, _, _, _, _, _ -> hinted.incrementAndGet() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, sources, listOf(workspace))
            it.onPathChangedForTests(source)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertEquals(1, full.get())
            assertEquals(0, hinted.get())
        }
    }

    @Test
    fun `only a native recursive stream vouches for the whole workspace tree`() {
        listOf(true, false).forEach { native ->
            val workspace = createWorkspace("recursive-coverage-$native")
            val source =
                writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
            val sources = listOf(indexed(workspace, source))
            val topology = topologyFor(sources)
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val transport = FakeNativeWatcher()
            val recursive =
                native ||
                    AutoRefreshWatcherFactory.configuredKind() ==
                        AutoRefreshWatcherKind.MAC_FSEVENTS
            val roots = CopyOnWriteArrayList<Path?>()
            val coverages = CopyOnWriteArrayList<() -> Boolean>()
            AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = {},
                    topologyProvider = { topology },
                    refreshWithTopology = { _, _, _, coverage, root, _ ->
                        roots.add(root)
                        coverages.add(coverage)
                    },
                    nativeWorkspaceWatcher = if (native) ({ _, _, _ -> transport }) else null,
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
                .use { controller ->
                    controller.register(request, sources, listOf(workspace))
                    controller.onPathChangedForTests(source)
                    scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                    assertEquals(listOf(if (recursive) workspace else null), roots)
                    assertTrue(coverages.single().invoke())
                    if (native) {
                        transport.alive = false
                        assertFalse(coverages.single().invoke())
                        assertEquals(
                            SnapshotFreshness.UNKNOWN,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                        assertTrue(source.parent in controller.polledDirectoriesForTests())
                        controller.register(request, sources, listOf(workspace))
                        assertEquals(
                            SnapshotFreshness.UNKNOWN,
                            controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                        )
                    }
                }
        }
    }

    @Test
    fun `known source edit reuses resolved topology while captured build input re-resolves it`() {
        val workspace = createWorkspace("topology-reuse")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val buildFile = writeFile(workspace.resolve("app/build.gradle.kts"), "// build\n")
        val sources = listOf(indexed(workspace, source))
        val topology = topologyFor(sources)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))

        val firstScheduler = FakeAutoRefreshScheduler()
        val firstHints = CopyOnWriteArrayList<TopologyResult>()
        val firstHintedSources = CopyOnWriteArrayList<Set<Path>>()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = {},
                topologyProvider = { topology },
                refreshWithTopology = { _, topo, paths, _, _, _ ->
                    firstHints.add(topo)
                    firstHintedSources.add(paths)
                },
                clockNanos = firstScheduler::nowNanos,
                scheduler = firstScheduler,
            )
            .use { controller ->
                controller.register(request, sources, listOf(workspace))
                controller.onPathChangedForTests(source)
                firstScheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(listOf(topology), firstHints)
                assertEquals(listOf(setOf(source)), firstHintedSources)
            }

        val secondScheduler = FakeAutoRefreshScheduler()
        val full = AtomicInteger()
        val secondHints = CopyOnWriteArrayList<TopologyResult>()
        val secondHintedSources = CopyOnWriteArrayList<Set<Path>>()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { full.incrementAndGet() },
                topologyProvider = { topology },
                refreshWithTopology = { _, topo, paths, _, _, _ ->
                    secondHints.add(topo)
                    secondHintedSources.add(paths)
                },
                clockNanos = secondScheduler::nowNanos,
                scheduler = secondScheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(indexed(workspace, source), indexed(workspace, buildFile)),
                    listOf(workspace),
                )
                controller.onPathChangedForTests(source)
                controller.onPathChangedForTests(buildFile)
                secondScheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, full.get())
                assertTrue(secondHints.isEmpty())
                assertTrue(secondHintedSources.isEmpty())
            }
    }

    @Test
    fun `atomic replacement of a known source dispatches a safe refresh`() {
        val workspace = createWorkspace("atomic-replace")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val replacement = writeFile(workspace.resolve("outside/Panel.kt"), "class ChangedPanel\n")
        val sources = listOf(indexed(workspace, source))
        val topology = topologyFor(sources)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val refreshed = CountDownLatch(1)
        val full = AtomicInteger()
        val hinted = CopyOnWriteArrayList<Set<Path>>()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = {
                    full.incrementAndGet()
                    refreshed.countDown()
                },
                topologyProvider = { topology },
                refreshWithTopology = { _, _, paths, _, _, _ ->
                    hinted.add(paths)
                    refreshed.countDown()
                },
                debounceMillis = REAL_WATCH_DEBOUNCE_MILLIS,
            )
            .use { controller ->
                controller.register(request, sources, listOf(workspace))
                Files.move(
                    replacement,
                    source,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                assertTrue(refreshed.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val safeHint = hinted == listOf(setOf(source)) && full.get() == 0
                val safeFull = hinted.isEmpty() && full.get() == 1
                assertTrue(
                    safeHint || safeFull,
                    "Expected safe refresh, got hinted=$hinted full=${full.get()}",
                )
                assertEquals("class ChangedPanel\n", Files.readString(source))
            }
    }

    @Test
    fun `deleted known source and newly created source both re-resolve topology`() {
        val workspace = createWorkspace("delete-and-create")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))

        val deleteRefreshed = CountDownLatch(1)
        val deleteHinted = AtomicInteger()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { deleteRefreshed.countDown() },
                topologyProvider = { topologyFor(listOf(indexed(workspace, source))) },
                refreshWithTopology = { _, _, _, _, _, _ -> deleteHinted.incrementAndGet() },
                debounceMillis = REAL_WATCH_DEBOUNCE_MILLIS,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)), listOf(workspace))
                Files.delete(source)
                assertTrue(deleteRefreshed.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(0, deleteHinted.get())
            }

        writeFile(source, "class Panel\n")
        val createRefreshed = CountDownLatch(1)
        val createHinted = AtomicInteger()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { createRefreshed.countDown() },
                topologyProvider = { topologyFor(listOf(indexed(workspace, source))) },
                refreshWithTopology = { _, _, _, _, _, _ -> createHinted.incrementAndGet() },
                debounceMillis = REAL_WATCH_DEBOUNCE_MILLIS,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)), listOf(workspace))
                writeFile(source.parent.resolve("Added.kt"), "class Added\n")
                assertTrue(createRefreshed.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(0, createHinted.get())
            }
    }

    @Test
    fun `watcher overflow reconciles every registered scope`() {
        val workspace = createWorkspace("overflow-all-scopes")
        val firstSource =
            writeFile(workspace.resolve("first/src/main/kotlin/First.kt"), "class First\n")
        val secondSource =
            writeFile(workspace.resolve("second/src/main/kotlin/Second.kt"), "class Second\n")
        val first = RefreshRequest.forScope(IndexScope.gradle(":first"))
        val second = RefreshRequest.forScope(IndexScope.gradle(":second"))
        val refreshed = CopyOnWriteArrayList<RefreshRequest>()
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.add(it) },
                reconciliationIntervalMillis = 60_000L,
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    first,
                    listOf(indexed(workspace, firstSource)),
                    listOf(workspace),
                )
                controller.register(
                    second,
                    listOf(indexed(workspace, secondSource)),
                    listOf(workspace),
                )
                assertEquals(
                    SnapshotFreshness.CURRENT,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )
                controller.onWatcherOverflowForTests()
                assertEquals(
                    SnapshotFreshness.UNKNOWN,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(setOf(first, second), refreshed.toSet())
            }
    }

    @Test
    fun `edit during active automatic refresh schedules a successor`() {
        val workspace = createWorkspace("edit-during-active")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val firstResult = CompletableFuture<RefreshResult>()
        val refreshCount = AtomicInteger()
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    if (refreshCount.incrementAndGet() == 1) {
                        val handle =
                            RefreshHandle.inFlight(
                                RefreshId.of("first"),
                                firstResult,
                                CompletableFuture(),
                                {},
                            )
                        controller.onRefreshStarted(received, handle)
                    }
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, listOf(indexed(workspace, source)))
            it.onPathChangedForTests(source)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertEquals(1, refreshCount.get())
            it.onPathChangedForTests(source)
            assertEquals(SnapshotFreshness.DIRTY, it.freshness(FreshnessPolicy.AWAIT_CURRENT))
            val before = scheduler.immediateSubmitted()
            firstResult.complete(successfulResult(request, RefreshId.of("first")))
            scheduler.awaitAndDrainImmediate(before + 1)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertEquals(2, refreshCount.get())
        }
    }

    @Test
    fun `active refresh successor waits only for remaining quiet time`() {
        listOf(true, false).forEach { alreadyQuiet ->
            val workspace = createWorkspace("remaining-quiet-$alreadyQuiet")
            val source =
                writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val firstResult = CompletableFuture<RefreshResult>()
            val refreshCount = AtomicInteger()
            lateinit var controller: AutoRefreshController
            controller =
                AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = { received ->
                        if (refreshCount.incrementAndGet() == 1) {
                            val handle =
                                RefreshHandle.inFlight(
                                    RefreshId.of("first"),
                                    firstResult,
                                    CompletableFuture(),
                                    {},
                                )
                            controller.onRefreshStarted(received, handle)
                        }
                    },
                    debounceMillis = 500L,
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
            controller.use {
                it.register(request, listOf(indexed(workspace, source)))
                it.onPathChangedForTests(source)
                scheduler.advanceByMillis(500L)
                assertEquals(1, refreshCount.get())
                it.onPathChangedForTests(source)
                if (alreadyQuiet) {
                    scheduler.advanceByMillis(600L)
                    val before = scheduler.immediateSubmitted()
                    firstResult.complete(successfulResult(request, RefreshId.of("first")))
                    scheduler.awaitAndDrainImmediate(before + 1)
                    scheduler.advanceByMillis(0L)
                } else {
                    val before = scheduler.immediateSubmitted()
                    firstResult.complete(successfulResult(request, RefreshId.of("first")))
                    scheduler.awaitAndDrainImmediate(before + 1)
                    scheduler.advanceByMillis(150L)
                    assertEquals(1, refreshCount.get())
                    scheduler.advanceByMillis(350L)
                }
                assertEquals(2, refreshCount.get())
            }
        }
    }

    @Test
    fun `already quiet successor waits for previous worker retirement`() {
        val workspace = createWorkspace("wait-retirement")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val otherSource =
            writeFile(workspace.resolve("otherRoot/src/main/kotlin/Other.kt"), "class Other\n")
        val appRequest = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val libRequest = RefreshRequest.forScope(IndexScope.gradle(":lib"))
        val scheduler = FakeAutoRefreshScheduler()
        val firstWorkerStarted = CountDownLatch(1)
        val allowFirstResult = CountDownLatch(1)
        val releaseFirstWorker = CountDownLatch(1)
        val successorWorkerStarted = CountDownLatch(1)
        val successorDispatched = CountDownLatch(1)
        val otherScopeDispatched = CountDownLatch(1)
        val workerCount = AtomicInteger()
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    if (received == libRequest) {
                        otherScopeDispatched.countDown()
                        return@AutoRefreshController
                    }
                    val count = workerCount.incrementAndGet()
                    if (count == 2) successorDispatched.countDown()
                    val operation =
                        IndexingCoordinator.start(workspace, received) { worker ->
                            if (count == 1) {
                                firstWorkerStarted.countDown()
                                assertTrue(allowFirstResult.await(WAIT_SECONDS, TimeUnit.SECONDS))
                                worker.result.complete(successfulResult(received, worker.id))
                                assertTrue(releaseFirstWorker.await(WAIT_SECONDS, TimeUnit.SECONDS))
                            } else {
                                successorWorkerStarted.countDown()
                                worker.complete(successfulResult(received, worker.id))
                            }
                        }
                    val handle =
                        RefreshHandle.inFlight(
                            operation.id,
                            operation.result,
                            operation.terminalEvent,
                            operation::stop,
                        )
                    controller.onRefreshStarted(received, handle)
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        try {
            controller.use {
                it.register(appRequest, listOf(indexed(workspace, source)))
                it.onPathChangedForTests(source)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertTrue(firstWorkerStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))

                it.onPathChangedForTests(source)
                it.register(libRequest, listOf(indexed(workspace, otherSource)))
                allowFirstResult.countDown()
                scheduler.advanceByMillis(250L)

                it.onPathChangedForTests(otherSource)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertTrue(otherScopeDispatched.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(1L, successorDispatched.count)

                val before = scheduler.immediateSubmitted()
                releaseFirstWorker.countDown()
                scheduler.awaitAndDrainImmediate(before + 1)
                scheduler.advanceByMillis(0L)
                assertTrue(successorDispatched.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertTrue(successorWorkerStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(2, workerCount.get())
            }
        } finally {
            allowFirstResult.countDown()
            releaseFirstWorker.countDown()
        }
    }

    @Test
    fun `known edits during active refresh keep successor hint but unknown edits reconcile fully`() {
        listOf(false, true).forEach { unknown ->
            val workspace = createWorkspace("successor-hint-$unknown")
            val dir = workspace.resolve("app/src/main/kotlin")
            val first = writeFile(dir.resolve("First.kt"), "class First\n")
            val second = writeFile(dir.resolve("Second.kt"), "class Second\n")
            val buildFile = writeFile(workspace.resolve("BUILD.bazel"), "# build\n")
            val sources = listOf(indexed(workspace, first), indexed(workspace, second))
            val topology = topologyFor(sources)
            val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
            val scheduler = FakeAutoRefreshScheduler()
            val full = AtomicInteger()
            val hints = CopyOnWriteArrayList<Set<Path>>()
            val firstResult = CompletableFuture<RefreshResult>()
            lateinit var controller: AutoRefreshController
            controller =
                AutoRefreshController(
                    workspace = workspace,
                    mode = AutoRefreshMode.ENABLED,
                    refresh = { full.incrementAndGet() },
                    topologyProvider = { topology },
                    refreshWithTopology = { received, _, paths, _, _, _ ->
                        hints.add(paths)
                        if (hints.size == 1) {
                            val handle =
                                RefreshHandle.inFlight(
                                    RefreshId.of("first"),
                                    firstResult,
                                    CompletableFuture(),
                                    {},
                                )
                            controller.onRefreshStarted(received, handle)
                        }
                    },
                    nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                    clockNanos = scheduler::nowNanos,
                    scheduler = scheduler,
                )
            controller.use {
                it.register(request, sources, listOf(workspace))
                it.onPathChangedForTests(first)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                it.onPathChangedForTests(if (unknown) buildFile else second)
                val before = scheduler.immediateSubmitted()
                firstResult.complete(successfulResult(request, RefreshId.of("first")))
                scheduler.awaitAndDrainImmediate(before + 1)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                if (unknown) {
                    assertEquals(1, full.get())
                    assertEquals(listOf(setOf(first)), hints)
                } else {
                    assertEquals(0, full.get())
                    assertEquals(listOf(setOf(first), setOf(second)), hints)
                }
            }
        }
    }

    @Test
    fun `edit after a worker captures input but before its handle is registered starts a successor`() {
        verifyEditBeforeHandleRegistration(promoteForAwaitCurrent = false)
    }

    @Test
    fun `await current promotion preserves an edit before handle registration`() {
        verifyEditBeforeHandleRegistration(promoteForAwaitCurrent = true)
    }

    @Test
    fun `await current waits for a claimed refresh to register without another edit`() {
        val workspace = createWorkspace("await-claimed")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    claimed.countDown()
                    assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    val id = RefreshId.of("claimed")
                    controller.onRefreshStarted(
                        received,
                        RefreshHandle(id, successfulResult(received, id)),
                    )
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, listOf(indexed(workspace, source)))
            it.onPathChangedForTests(source)
            val advance = CompletableFuture.runAsync { scheduler.advanceByMillis(DEFAULT_DEBOUNCE) }
            assertTrue(claimed.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val acquisition = CompletableFuture<Unit>()
            val waiter =
                Thread {
                        it.startQueuedForAwaitCurrent()
                        acquisition.complete(Unit)
                    }
                    .apply {
                        isDaemon = true
                        start()
                    }
            awaitWaitingState(waiter)
            assertFalse(acquisition.isDone)
            release.countDown()
            acquisition.get(WAIT_SECONDS, TimeUnit.SECONDS)
            advance.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `burst waits for quiet before starting its first refresh`() {
        val workspace = createWorkspace("burst-quiet")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val version = AtomicInteger()
        val observed = CopyOnWriteArrayList<Int>()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { observed.add(version.get()) },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)))
                repeat(12) {
                    version.incrementAndGet()
                    controller.onPathChangedForTests(source)
                    scheduler.advanceByMillis(70L)
                }
                assertTrue(observed.isEmpty())
                scheduler.advanceByMillis(80L)
                assertEquals(listOf(12), observed)
            }
    }

    @Test
    fun `events in one callback burst do not add a second full debounce`() {
        val workspace = createWorkspace("burst-single-debounce")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val temporary = source.resolveSibling("Panel.kt.tmp")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val refreshed = AtomicInteger()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.incrementAndGet() },
                nativeWorkspaceWatcher = { _, _, _ -> FakeNativeWatcher() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, listOf(indexed(workspace, source)), listOf(workspace))
                controller.onPathChangedForTests(temporary)
                controller.onPathChangedForTests(source)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, refreshed.get())
            }
    }

    @Test
    fun `continuous burst starts a refresh within the maximum delay and retains the final edit`() {
        val workspace = createWorkspace("burst-max-delay")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val version = AtomicInteger()
        val observed = CopyOnWriteArrayList<Int>()
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    val seen = version.get()
                    observed.add(seen)
                    val id = RefreshId.of("burst-$seen")
                    controller.onRefreshStarted(
                        received,
                        RefreshHandle(id, successfulResult(received, id)),
                    )
                },
                maxDebounceNanos = TimeUnit.MILLISECONDS.toNanos(350L),
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, listOf(indexed(workspace, source)))
            repeat(20) {
                version.incrementAndGet()
                controller.onPathChangedForTests(source)
                val before = scheduler.immediateSubmitted()
                scheduler.advanceByMillis(70L)
                if (scheduler.immediateSubmitted() > before) scheduler.drainDue()
            }
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertTrue(observed.isNotEmpty())
            assertTrue(observed.first() < 20, "Expected early refresh, got $observed")
            assertEquals(20, observed.last())
        }
    }

    @Test
    fun `external origin changes reach the refresh queue`() {
        val workspace = createWorkspace("ext-origin-ws")
        val externalRoot = createWorkspace("ext-origin-ext")
        val source =
            writeFile(externalRoot.resolve("src/main/kotlin/Convention.kt"), "class Convention\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val refreshed = AtomicInteger()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.incrementAndGet() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(indexed(externalRoot, source, "external")),
                    listOf(workspace, externalRoot),
                )
                assertTrue(source.parent in controller.directoriesForTests(request))
                controller.onPathChangedForTests(source)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, refreshed.get())
            }
    }

    @Test
    fun `watches empty non-main source roots discovered from topology without native coverage`() {
        val workspace = createWorkspace("empty-common-main")
        val sourceRoot = workspace.resolve("module/src/commonMain/kotlin")
        Files.createDirectories(sourceRoot)
        val request = RefreshRequest.forScope(IndexScope.gradle(":module"))
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                nativeWorkspaceWatcher = { _, _, _ -> error("disable native") },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, emptyList(), listOf(workspace))
                assertTrue(sourceRoot in controller.directoriesForTests(request))
                assertTrue(sourceRoot in controller.polledDirectoriesForTests())
            }
    }

    @Test
    fun `watches compose resources roots discovered from topology without native coverage`() {
        val workspace = createWorkspace("empty-compose-resources")
        val sourceRoot = workspace.resolve("module/src/commonMain/composeResources")
        Files.createDirectories(sourceRoot)
        val request = RefreshRequest.forScope(IndexScope.gradle(":module"))
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.DISABLED,
                refresh = {},
                nativeWorkspaceWatcher = { _, _, _ -> error("disable native") },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, emptyList(), listOf(workspace))
                assertTrue(sourceRoot in controller.directoriesForTests(request))
                assertTrue(sourceRoot in controller.polledDirectoriesForTests())
            }
    }

    @Test
    fun `recursive native coverage needs only the workspace root for unseen sources`() {
        val workspace = createWorkspace("native-unseen")
        val sourceRoot = workspace.resolve("module/src/commonMain/kotlin")
        Files.createDirectories(sourceRoot)
        val request = RefreshRequest.forScope(IndexScope.gradle(":module"))
        val native = FakeNativeWatcher()
        val refreshed = AtomicInteger()
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.incrementAndGet() },
                nativeWorkspaceWatcher = { _, _, _ -> native },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(request, emptyList(), listOf(workspace))
                assertEquals(setOf(workspace), controller.directoriesForTests(request))
                controller.onPathChangedForTests(sourceRoot.resolve("New.kt"))
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, refreshed.get())
                native.alive = false
                controller.register(request, emptyList(), listOf(workspace))
                assertTrue(sourceRoot in controller.directoriesForTests(request))
                assertEquals(
                    SnapshotFreshness.UNKNOWN,
                    controller.freshness(FreshnessPolicy.AWAIT_CURRENT),
                )
            }
    }

    @Test
    fun `refreshed closure stops watching removed external roots`() {
        val workspace = createWorkspace("removed-ext-ws")
        val firstRoot = createWorkspace("removed-ext-1")
        val secondRoot = createWorkspace("removed-ext-2")
        val firstSource = writeFile(firstRoot.resolve("src/main/kotlin/First.kt"), "class First\n")
        val secondSource =
            writeFile(secondRoot.resolve("src/main/kotlin/Second.kt"), "class Second\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val refreshed = AtomicInteger()
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.incrementAndGet() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(indexed(firstRoot, firstSource, "first")),
                    listOf(workspace, firstRoot),
                )
                controller.register(
                    request,
                    listOf(indexed(secondRoot, secondSource, "second")),
                    listOf(workspace, secondRoot),
                )
                assertFalse(firstSource.parent in controller.directoriesForTests(request))
                assertTrue(secondSource.parent in controller.directoriesForTests(request))
                controller.onPathChangedForTests(firstSource)
                scheduler.advanceByMillis(250L)
                assertEquals(0, refreshed.get())
                controller.onPathChangedForTests(secondSource)
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, refreshed.get())
            }
    }

    @Test
    fun `overlapping external origins retain ancestor topology watches`() {
        val workspace = createWorkspace("overlap-ext-ws")
        val external = createWorkspace("overlap-ext")
        val source = writeFile(external.resolve("module/src/main/kotlin/Same.kt"), "class Same\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val refreshed = AtomicInteger()
        val scheduler = FakeAutoRefreshScheduler()
        AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { refreshed.incrementAndGet() },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
            .use { controller ->
                controller.register(
                    request,
                    listOf(
                        indexed(external.resolve("module"), source, "nested"),
                        indexed(external, source, "outer"),
                    ),
                    listOf(workspace, external.resolve("module"), external),
                )
                assertTrue(external in controller.directoriesForTests(request))
                controller.onPathChangedForTests(external.resolve("BUILD"))
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
                assertEquals(1, refreshed.get())
            }
    }

    private fun verifyEditBeforeHandleRegistration(promoteForAwaitCurrent: Boolean) {
        val workspace = createWorkspace("edit-before-reg-$promoteForAwaitCurrent")
        val source = writeFile(workspace.resolve("app/src/main/kotlin/Panel.kt"), "class Panel\n")
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val scheduler = FakeAutoRefreshScheduler()
        val version = AtomicInteger(1)
        val observed = CopyOnWriteArrayList<Int>()
        lateinit var controller: AutoRefreshController
        controller =
            AutoRefreshController(
                workspace = workspace,
                mode = AutoRefreshMode.ENABLED,
                refresh = { received ->
                    val seen = version.get()
                    observed.add(seen)
                    if (seen == 1) {
                        version.set(2)
                        controller.onPathChangedForTests(source)
                    }
                    val id = RefreshId.of("run-$seen")
                    controller.onRefreshStarted(
                        received,
                        RefreshHandle(id, successfulResult(received, id)),
                    )
                },
                clockNanos = scheduler::nowNanos,
                scheduler = scheduler,
            )
        controller.use {
            it.register(request, listOf(indexed(workspace, source)))
            it.onPathChangedForTests(source)
            val before = scheduler.immediateSubmitted()
            if (promoteForAwaitCurrent) {
                it.startQueuedForAwaitCurrent()
            } else {
                scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            }
            scheduler.awaitAndDrainImmediate(before + 1)
            scheduler.advanceByMillis(DEFAULT_DEBOUNCE)
            assertEquals(listOf(1, 2), observed)
        }
    }

    private fun awaitWaitingState(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (
            thread.state != Thread.State.WAITING &&
                thread.state != Thread.State.TIMED_WAITING &&
                thread.state != Thread.State.BLOCKED
        ) {
            if (System.nanoTime() >= deadline) {
                throw AssertionError(
                    "Timed out waiting for waiter thread to block (state=${thread.state})"
                )
            }
            Thread.onSpinWait()
        }
    }

    private fun createWorkspace(name: String): Path =
        Files.createDirectories(tempDir.resolve(name)).toRealPath()

    private fun writeFile(path: Path, content: String): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return path
    }

    private fun indexed(root: Path, file: Path, originId: String = "workspace"): IndexedSource =
        IndexedSource(originId, root, root.relativize(file).toString().replace('\\', '/'))

    private fun topologyFor(sources: List<IndexedSource>): TopologyResult =
        TopologyResult(
            sourceFiles = sources.map { it.path },
            topology = "gradle",
            includeDeps = false,
            scope = ":app",
        )

    private fun successfulResult(request: RefreshRequest, id: RefreshId): RefreshResult =
        RefreshResult(
            refreshId = id,
            outcome = dev.sebastiano.indexino.api.RefreshOutcome.UPDATED,
            generation = WorkspaceGenerationId.of("generation"),
            revision =
                WorkspaceRevision(
                    "revision",
                    listOf(
                        SourceOriginRevision(
                            originId = SourceOriginId.of("workspace"),
                            revision = null,
                            stateFingerprint = "state",
                            expectedRevision = null,
                        )
                    ),
                ),
            scope = request.scope,
            changes = IndexChanges(1, 0, 0),
        )

    private class FakeNativeWatcher : NativeWorkspaceWatcher {
        @Volatile var alive: Boolean = true

        override val isAlive: Boolean
            get() = alive

        override fun close() {
            alive = false
        }
    }

    private companion object {
        const val DEFAULT_DEBOUNCE = AutoRefreshController.DEFAULT_DEBOUNCE_MILLIS
        const val REAL_WATCH_DEBOUNCE_MILLIS = 10L
        const val WAIT_SECONDS = 5L
    }
}
