package dev.sebastiano.indexino.engine

import dev.sebastiano.indexino.api.AutoRefreshMode
import dev.sebastiano.indexino.api.FreshnessPolicy
import dev.sebastiano.indexino.api.InProcessCacheLayout
import dev.sebastiano.indexino.api.IndexScope
import dev.sebastiano.indexino.api.IndexSnapshot
import dev.sebastiano.indexino.api.RefreshHandle
import dev.sebastiano.indexino.api.RefreshOutcome
import dev.sebastiano.indexino.api.RefreshRequest
import dev.sebastiano.indexino.api.RefreshResult
import dev.sebastiano.indexino.model.QueryOptions
import dev.sebastiano.indexino.model.ResourceId
import dev.sebastiano.indexino.model.ResourceQuery
import dev.sebastiano.indexino.model.SymbolQuery
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@Suppress("TooManyFunctions")
class WorkspaceRuntimeTest {
    private val tempDirs = mutableListOf<Path>()
    private var previousCacheDir: String? = null

    @BeforeEach
    fun setUp() {
        previousCacheDir = System.getProperty("indexino.cache.dir")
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
    fun `disabled mode keeps explicit refresh available without watcher scheduling`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("disabled")
        val panel = writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val dirtied = CountDownLatch(1)
        val started = AtomicInteger()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                autoRefreshMode = AutoRefreshMode.DISABLED,
                onScopeDirtied = { if (it == request) dirtied.countDown() },
                onRefreshStarted = { _, _, automatic -> if (automatic) started.incrementAndGet() },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val refreshes = RuntimeRefreshClient(connection)
                    val snapshots = RuntimeSnapshotClient(connection)
                    refreshes.refresh(request).await()
                    Files.writeString(panel, "package sample\nclass ManualPanel\n")
                    assertTrue(dirtied.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    assertTrue(refreshes.active().isEmpty())
                    val stale = snapshots.acquire(FreshnessPolicy.AWAIT_CURRENT)
                    try {
                        assertEquals("DIRTY", stale.freshness.value)
                    } finally {
                        snapshots.release(stale.id)
                    }
                    val explicit = refreshes.refresh(request).await().result
                    assertEquals(RefreshOutcome.UPDATED, explicit.outcome)
                    assertEquals(0, started.get())
                }
            }
    }

    @Test
    fun `uncovered source edits are caught by reconciliation`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("reconcile")
        val panel = writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val handles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                maxWatchedDirectories = 0,
                reconciliationIntervalMillis = 10L,
                debounceMillis = 5L,
                onRefreshStarted = { _, handle, _ -> handles.add(handle) },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val initial =
                        RuntimeRefreshClient(connection).refresh(request).await().generation
                    drainQueuedHandles(handles)
                    Files.writeString(panel, "package sample\nclass ReconciledPanel\n")
                    val reconciled = awaitMatchingHandle(handles) { it.generation.value != initial }
                    assertNotEquals(initial, reconciled.generation.value)
                }
            }
    }

    @Test
    fun `source edit enqueues a daemon owned successor without manual refresh`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("auto-successor")
        val panel = writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val automaticHandles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 5L,
                onRefreshStarted = { _, handle, automatic ->
                    if (automatic) automaticHandles.add(handle)
                },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val initial =
                        RuntimeRefreshClient(connection).refresh(request).await().generation
                    Files.writeString(panel, "package sample\nclass RenamedPanel\n")
                    val successor =
                        awaitMatchingHandle(automaticHandles) { it.generation.value != initial }
                    assertNotEquals(initial, successor.generation.value)
                }
            }
    }

    @Test
    fun `external included build sources join the watcher closure`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("ext-build-sources")
        writeSampleApp(workspace)
        val externalBuild = workspace.resolveSibling("${workspace.fileName}-build-logic")
        tempDirs.add(externalBuild)
        val externalSource =
            writeFile(externalBuild.resolve("src/main/kotlin/Convention.kt"), "class Convention\n")
        writeFile(
            workspace.resolve("settings.gradle.kts"),
            "include(\":app\")\nincludeBuild(\"../${externalBuild.fileName}\")\n",
        )
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                autoRefreshMode = AutoRefreshMode.DISABLED,
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    RuntimeRefreshClient(connection).refresh(request).await()
                    assertTrue(
                        externalSource.parent.toRealPath() in
                            runtime.watchedDirectoriesForTests(request)
                    )
                }
            }
    }

    @Test
    fun `empty external included build keeps its topology inputs in the watcher closure`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("ext-build-empty")
        writeSampleApp(workspace)
        val externalBuild = workspace.resolveSibling("${workspace.fileName}-empty-logic")
        tempDirs.add(externalBuild)
        Files.createDirectories(externalBuild)
        writeFile(externalBuild.resolve("build.gradle.kts"), "// empty\n")
        writeFile(
            workspace.resolve("settings.gradle.kts"),
            "include(\":app\")\nincludeBuild(\"../${externalBuild.fileName}\")\n",
        )
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                autoRefreshMode = AutoRefreshMode.DISABLED,
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    RuntimeRefreshClient(connection).refresh(request).await()
                    assertTrue(
                        externalBuild.toRealPath() in runtime.watchedDirectoriesForTests(request)
                    )
                }
            }
    }

    @Test
    fun `await current promotes a debounced automatic refresh`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("promote-debounced")
        val panel = writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val dirtied = CountDownLatch(1)
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 60_000L,
                onScopeDirtied = { if (it == request) dirtied.countDown() },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val initial =
                        RuntimeRefreshClient(connection).refresh(request).await().generation
                    val snapshots = RuntimeSnapshotClient(connection)
                    Files.writeString(panel, "package sample\nclass AwaitCurrentPanel\n")
                    assertTrue(dirtied.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    val published = snapshots.acquire(FreshnessPolicy.PUBLISHED)
                    try {
                        assertEquals("DIRTY", published.freshness.value)
                    } finally {
                        snapshots.release(published.id)
                    }
                    val current = snapshots.acquire(FreshnessPolicy.AWAIT_CURRENT)
                    try {
                        assertNotEquals(initial, current.generation.value)
                        assertEquals("CURRENT", current.freshness.value)
                    } finally {
                        snapshots.release(current.id)
                    }
                }
            }
    }

    @Test
    fun `new sibling source directory triggers a daemon owned refresh`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("new-sibling-dir")
        writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val automaticHandles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 5L,
                onRefreshStarted = { _, handle, automatic ->
                    if (automatic) automaticHandles.add(handle)
                },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val initial =
                        RuntimeRefreshClient(connection).refresh(request).await().generation
                    writeFile(
                        workspace.resolve("app/src/main/kotlin/other/Added.kt"),
                        "package other\nclass Added\n",
                    )
                    val successor =
                        awaitMatchingHandle(automaticHandles) { it.generation.value != initial }
                    assertNotEquals(initial, successor.generation.value)
                }
            }
    }

    @Test
    fun `restarted runtime rehydrates published scope watches`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("rehydrate")
        val panel = writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val initial =
            WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    RuntimeRefreshClient(connection).refresh(request).await().generation
                }
            }
        val rehydration = CompletableFuture<RefreshHandle>()
        val automaticHandles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 5L,
                onRefreshStarted = { _, handle, automatic ->
                    if (automatic) automaticHandles.add(handle) else rehydration.complete(handle)
                },
            )
            .use {
                runBlocking { rehydration.get(WAIT_SECONDS, TimeUnit.SECONDS).await() }
                Files.writeString(panel, "package sample\nclass RehydratedPanel\n")
                val successor =
                    awaitMatchingHandle(automaticHandles) { result ->
                        result.generation.value != initial
                    }
                assertNotEquals(initial, successor.generation.value)
            }
    }

    @Test
    fun `restarted runtime watches and refreshes a repo manifest scope`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("rehydrate-repo")
        val panel =
            writeFile(
                workspace.resolve("app/src/main/kotlin/Panel.kt"),
                "package sample\nclass Panel\n",
            )
        writeFile(
            workspace.resolve(".repo/manifest.xml"),
            "<manifest><project name=\"sample\" path=\"app\"/></manifest>",
        )
        val request = RefreshRequest.forScope(IndexScope.repo())
        val initial =
            WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    val completed = RuntimeRefreshClient(connection).refresh(request).await().result
                    assertEquals(request.scope, completed.scope)
                    assertEquals("repo:sample", completed.revision.origins.single().originId.value)
                    completed.generation.value
                }
            }
        val rehydration = CompletableFuture<RefreshHandle>()
        val automaticHandles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 5L,
                onRefreshStarted = { _, handle, automatic ->
                    if (automatic) automaticHandles.add(handle) else rehydration.complete(handle)
                },
            )
            .use {
                runBlocking { rehydration.get(WAIT_SECONDS, TimeUnit.SECONDS).await() }
                Files.writeString(panel, "package sample\nclass RepoSuccessor\n")
                val successor =
                    awaitMatchingHandle(automaticHandles) { result ->
                        result.generation.value != initial
                    }
                assertNotEquals(initial, successor.generation.value)
            }
    }

    @Test
    fun `repo manifest include and new local manifest refresh the project set`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("repo-manifest-updates")
        writeFile(workspace.resolve("app/src/main/java/Panel.java"), "class AppPanel {}\n")
        writeFile(workspace.resolve("feature/src/main/java/Panel.java"), "class FeaturePanel {}\n")
        writeFile(workspace.resolve("extra/src/main/java/Panel.java"), "class ExtraPanel {}\n")
        val included =
            writeFile(
                workspace.resolve(".repo/manifests/projects.xml"),
                "<manifest><project name=\"app\" path=\"app\"/></manifest>",
            )
        Files.createDirectories(workspace.resolve(".repo/local_manifests"))
        writeFile(
            workspace.resolve(".repo/manifest.xml"),
            "<manifest><include name=\"manifests/projects.xml\"/></manifest>",
        )
        val request = RefreshRequest.forScope(IndexScope.repo())
        val handles = LinkedBlockingQueue<RefreshHandle>()
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                debounceMillis = 10L,
                onRefreshStarted = { _, handle, _ -> handles.add(handle) },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    RuntimeRefreshClient(connection).refresh(request).await()
                    drainQueuedHandles(handles)

                    Files.writeString(
                        included,
                        "<manifest><project name=\"app\" path=\"app\"/>" +
                            "<project name=\"feature\" path=\"feature\"/></manifest>",
                    )
                    val withFeature =
                        awaitMatchingHandle(handles) { result ->
                            result.revision.origins.mapTo(mutableSetOf()) { it.originId.value } ==
                                setOf("repo:app", "repo:feature")
                        }
                    assertEquals(
                        setOf("repo:app", "repo:feature"),
                        withFeature.revision.origins.mapTo(mutableSetOf()) { it.originId.value },
                    )

                    writeFile(
                        workspace.resolve(".repo/local_manifests/extra.xml"),
                        "<manifest><project name=\"extra\" path=\"extra\"/></manifest>",
                    )
                    val withExtra =
                        awaitMatchingHandle(handles) { result ->
                            result.revision.origins.mapTo(mutableSetOf()) { it.originId.value } ==
                                setOf("repo:app", "repo:feature", "repo:extra")
                        }
                    assertEquals(
                        setOf("repo:app", "repo:feature", "repo:extra"),
                        withExtra.revision.origins.mapTo(mutableSetOf()) { it.originId.value },
                    )
                }
            }
    }

    @Test
    fun `disconnecting a client releases its daemon snapshot leases`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("release-on-disconnect")
        writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        val disconnected = CountDownLatch(1)
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                onSessionDisconnected = { disconnected.countDown() },
            )
            .use { runtime ->
                RuntimeConnection.connect(runtime.endpoint).use { connection ->
                    RuntimeRefreshClient(connection).refresh(request).await()
                    RuntimeSnapshotClient(connection).acquire(FreshnessPolicy.PUBLISHED)
                    assertEquals(1, runtime.snapshotLeaseCountForTests())
                }
                assertTrue(disconnected.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(0, runtime.snapshotLeaseCountForTests())
            }
    }

    @Test
    fun `daemon retains an opaque snapshot pin until the client releases it`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("remote-pin")
        writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
            RuntimeConnection.connect(runtime.endpoint).use { connection ->
                val refreshed = RuntimeRefreshClient(connection).refresh(request).await().result
                val snapshots = RuntimeSnapshotClient(connection)
                val lease = snapshots.acquire(FreshnessPolicy.PUBLISHED)
                assertEquals(refreshed.generation, lease.generation)
                assertEquals(refreshed.revision, lease.revision)
                IndexSnapshot.createRemote(
                        client = snapshots,
                        leaseId = lease.id,
                        revision = lease.revision,
                        generation = lease.generation,
                        freshnessAtAcquisition = lease.freshness,
                        onClose = { snapshots.release(lease.id) },
                    )
                    .use { snapshot ->
                        val page = runBlocking {
                            snapshot.findSymbols(
                                SymbolQuery.named("Panel"),
                                QueryOptions.page(limit = 10),
                            )
                        }
                        assertEquals(listOf("Panel"), page.items.map { it.name })
                    }
                assertEquals(0, runtime.snapshotLeaseCountForTests())
            }
        }
    }

    @Test
    fun `daemon snapshot routes resource usage queries`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("remote-resources")
        writeFile(
            workspace.resolve("settings.gradle.kts"),
            "include(\":app\")\ninclude(\":feature\")\n",
        )
        writeFile(
            workspace.resolve("app/src/main/kotlin/Panel.kt"),
            "package sample\nclass Panel { val title = R.string.title }\n",
        )
        writeFile(
            workspace.resolve("app/src/main/res/values/strings.xml"),
            "<resources><string name=\"title\">App</string></resources>",
        )
        writeFile(
            workspace.resolve("feature/build.gradle.kts"),
            "android { namespace = \"com.example.feature\" }\n",
        )
        writeFile(
            workspace.resolve("feature/src/main/res/values/strings.xml"),
            "<resources><string name=\"title\">Feature</string></resources>",
        )
        val request = RefreshRequest.forScope(IndexScope.gradle(":").includingDependencies())
        WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
            RuntimeConnection.connect(runtime.endpoint).use { connection ->
                RuntimeRefreshClient(connection).refresh(request).await()
                val snapshots = RuntimeSnapshotClient(connection)
                val lease = snapshots.acquire(FreshnessPolicy.PUBLISHED)
                IndexSnapshot.createRemote(
                        client = snapshots,
                        leaseId = lease.id,
                        revision = lease.revision,
                        generation = lease.generation,
                        freshnessAtAcquisition = lease.freshness,
                        onClose = { snapshots.release(lease.id) },
                    )
                    .use { snapshot ->
                        val all = runBlocking {
                            snapshot.findResources(
                                ResourceQuery.all(),
                                QueryOptions.page(limit = 10),
                            )
                        }
                        assertEquals(listOf("title", "title"), all.items.map { it.id.name })
                        assertEquals(
                            listOf(null, "com.example.feature"),
                            all.items.map { it.id.packageName },
                        )
                        val exact = runBlocking {
                            snapshot.findResources(
                                ResourceQuery.named(ResourceId.of(null, "string", "title")),
                                QueryOptions.page(limit = 10),
                            )
                        }
                        assertEquals(listOf(null), exact.items.map { it.id.packageName })
                        val byName = runBlocking {
                            snapshot.findResources(
                                ResourceQuery.of(
                                    packageName = null,
                                    type = "string",
                                    name = "title",
                                ),
                                QueryOptions.page(limit = 10),
                            )
                        }
                        assertEquals(
                            listOf(null, "com.example.feature"),
                            byName.items.map { it.id.packageName },
                        )
                        val usages = runBlocking {
                            snapshot.findResourceUsages(
                                ResourceQuery.named(ResourceId.of("sample", "string", "title")),
                                QueryOptions.page(limit = 10),
                            )
                        }
                        assertEquals(listOf("kotlin"), usages.items.map { it.language })
                        assertEquals(
                            listOf("app/src/main/kotlin/Panel.kt"),
                            usages.items.map { it.location.file.path },
                        )
                    }
            }
        }
    }

    @Test
    fun `disconnecting the initiator does not cancel a daemon owned refresh`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("disconnect-initiator")
        writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
            val refreshId =
                RuntimeConnection.connect(runtime.endpoint).use { first ->
                    RuntimeRefreshClient(first).refresh(request).id
                }
            RuntimeConnection.connect(runtime.endpoint).use { second ->
                val reattached = RuntimeRefreshClient(second).refresh(request)
                assertEquals(refreshId, reattached.id)
                assertTrue(reattached.await().generation.isNotBlank())
            }
        }
    }

    @Test
    fun `replaced workspace at the same path shuts down the bound runtime`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("workspace-replaced")
        writeSampleApp(workspace)
        val replacement = Files.createTempDirectory(Path.of("/tmp"), "indexino-replacement-")
        tempDirs.add(replacement)
        val workspaceId = InProcessCacheLayout.workspaceId(workspace)
        val lost = CountDownLatch(1)
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                livenessProbeIntervalMillis = 5L,
                onWorkspaceLost = { lost.countDown() },
            )
            .use { runtime ->
                val endpoint = runtime.endpoint
                deleteRecursively(workspace)
                Files.move(replacement, workspace)
                assertTrue(lost.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val tombstone =
                    RuntimeTombstoneStore.read(RuntimePaths.tombstonePath(cacheRoot, workspaceId))
                assertEquals("WORKSPACE_LOST", tombstone?.code)
                assertFalse(Files.exists(endpoint))
                assertTrue(Files.isDirectory(workspace))
            }
    }

    @Test
    fun `deleted workspace shuts down the runtime and leaves an external tombstone`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("workspace-deleted")
        writeSampleApp(workspace)
        val workspaceId = InProcessCacheLayout.workspaceId(workspace)
        val lost = CountDownLatch(1)
        WorkspaceRuntime.start(
                workspace = workspace,
                cacheRoot = cacheRoot,
                livenessProbeIntervalMillis = 5L,
                onWorkspaceLost = { lost.countDown() },
            )
            .use { runtime ->
                val endpoint = runtime.endpoint
                deleteRecursively(workspace)
                assertFalse(Files.exists(workspace))
                assertTrue(lost.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val tombstone =
                    RuntimeTombstoneStore.read(RuntimePaths.tombstonePath(cacheRoot, workspaceId))
                assertEquals("WORKSPACE_LOST", tombstone?.code)
                assertFalse(Files.exists(endpoint))
                assertFalse(Files.exists(workspace))
            }
    }

    @Test
    fun `separate protocol clients join one daemon owned refresh`() {
        val (workspace, cacheRoot) = createWorkspaceAndCache("join-refresh")
        writeSampleApp(workspace)
        val request = RefreshRequest.forScope(IndexScope.gradle(":app"))
        WorkspaceRuntime.start(workspace = workspace, cacheRoot = cacheRoot).use { runtime ->
            RuntimeConnection.connect(runtime.endpoint).use { first ->
                RuntimeConnection.connect(runtime.endpoint).use { second ->
                    val firstClient = RuntimeRefreshClient(first)
                    val secondClient = RuntimeRefreshClient(second)
                    val firstHandle = firstClient.refresh(request)
                    val secondHandle = secondClient.refresh(request)
                    assertEquals(firstHandle.id, secondHandle.id)
                    assertEquals(firstHandle.await().generation, secondHandle.await().generation)
                    val progress = secondClient.progress(secondHandle.id)
                    assertTrue(
                        progress.text.contains("index phase=topology state=started"),
                        "Expected topology start in progress: ${progress.text}",
                    )
                }
            }
        }
    }

    private fun createWorkspaceAndCache(name: String): Pair<Path, Path> {
        val workspace =
            Files.createTempDirectory(Path.of("/tmp"), "indexino-rt-ws-$name-").toRealPath()
        val cacheRoot =
            Files.createTempDirectory(Path.of("/tmp"), "indexino-rt-cache-").toRealPath()
        tempDirs.add(workspace)
        tempDirs.add(cacheRoot)
        System.setProperty("indexino.cache.dir", cacheRoot.toString())
        return workspace to cacheRoot
    }

    private fun writeSampleApp(workspace: Path): Path {
        writeFile(workspace.resolve("settings.gradle.kts"), "include(\":app\")\n")
        return writeFile(
            workspace.resolve("app/src/main/kotlin/Panel.kt"),
            "package sample\nclass Panel\n",
        )
    }

    private fun writeFile(path: Path, content: String): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return path
    }

    private fun drainQueuedHandles(handles: LinkedBlockingQueue<RefreshHandle>) {
        while (true) {
            val handle = handles.poll() ?: return
            runBlocking { handle.await() }
        }
    }

    private fun awaitMatchingHandle(
        handles: LinkedBlockingQueue<RefreshHandle>,
        predicate: (RefreshResult) -> Boolean,
    ): RefreshResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECONCILE_WAIT_SECONDS)
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) {
                throw AssertionError("Timed out waiting for matching refresh handle")
            }
            val handle =
                handles.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: throw AssertionError("Timed out waiting for refresh handle")
            val result = runBlocking { handle.await() }
            if (predicate(result)) return result
        }
    }

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private companion object {
        const val WAIT_SECONDS = 5L
        const val RECONCILE_WAIT_SECONDS = 10L
    }
}
