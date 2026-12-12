package com.flowcut.app.storage

import com.flowcut.app.core.model.ClipFilterParams
import com.flowcut.app.core.model.ClipRenderParams
import com.flowcut.app.core.time.SpeedCurve
import com.flowcut.app.core.time.SpeedCurvePoint
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.engine.AudioDspConfig
import com.flowcut.app.engine.AudioEqPreset
import com.flowcut.app.engine.AudioVolumeKeyframe
import com.flowcut.app.engine.BlendMode
import com.flowcut.app.engine.ClipAnimation
import com.flowcut.app.engine.ClipMask
import com.flowcut.app.engine.OverlayKeyframe
import com.flowcut.app.engine.VoiceEffect
import com.flowcut.app.model.Clip
import com.flowcut.app.model.Project
import com.flowcut.app.model.Transition
import com.flowcut.app.model.TransitionType
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Comprehensive JVM verification suite for FlowCut Non-Destructive Draft System v2:
 * - Isolated per-project folders (`filesDir/drafts/{projectId}/`) + summary index
 * - Atomic writes with `.bak` mirror and corruption recovery
 * - Self-healing index rebuild when index DB is empty or throws
 * - `schemaVersion = 2` normalized `MediaAssetDraft` pool & full Batch 1-4 / Audio Hardening parity
 * - 100% lossless auto-migration from legacy `schemaVersion = 1` flat drafts & root `project.json`
 * - Zero-copy URI policy classification
 * - Missing media detection and atomic multi-clip / multi-overlay re-linking
 */
class DraftSystemV2Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createTestEngine(
        filesDir: File = tempFolder.newFolder("files"),
        cacheDir: File = tempFolder.newFolder("cache"),
        indexStore: DraftIndexStore = InMemoryDraftIndexStore(),
        availableUris: MutableSet<String>? = null,
        generateCoverBytes: Boolean = true
    ): ProjectStoreEngine {
        return ProjectStoreEngine(
            filesDir = filesDir,
            cacheDir = cacheDir,
            indexStore = indexStore,
            isMediaAvailable = { uri ->
                if (availableUris != null) {
                    uri in availableUris || File(uri).let { it.exists() && it.length() > 0L }
                } else {
                    true
                }
            },
            coverGenerator = { _, outFile ->
                if (generateCoverBytes) {
                    outFile.parentFile?.mkdirs()
                    outFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
                    true
                } else {
                    false
                }
            },
            displayNameResolver = { uri -> ZeroCopyImportPolicy.inferDisplayName(uri) },
            fileSizeResolver = { uri ->
                val f = File(uri)
                if (f.exists() && f.isFile) f.length() else 42_000_000L
            },
            logger = { _, _ -> }
        )
    }

    @Test
    fun schemaV2_roundTripsAllBatch1To4AndAudioHardeningFieldsLosslessly() {
        val engine = createTestEngine()
        val videoUri = "content://media/external/video/media/1001"
        val reversedPath = File(engine.reversedClipsDirFor("proj_parity"), "rev_c1.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(128) { 7 })
        }.absolutePath
        val audioUri = "content://media/external/audio/media/500"
        val pipUri = "content://media/external/video/media/2002"

        val speedCurve = SpeedCurve(
            presetId = "hero",
            points = listOf(
                SpeedCurvePoint(0.0f, 1.0f),
                SpeedCurvePoint(0.5f, 3.5f),
                SpeedCurvePoint(1.0f, 0.5f)
            )
        )
        val clipKf = OverlayKeyframe(
            offsetUs = 1_200_000L,
            panX = 0.42f,
            panY = 0.58f,
            scale = 1.35f,
            rotationDeg = 18.5f,
            opacity = 0.85f
        )
        val clipMask = ClipMask(
            type = ClipMask.TYPE_CIRCLE,
            feather = 0.25f,
            invert = true,
            centerX = 0.52f,
            centerY = 0.48f,
            width = 0.65f,
            height = 0.65f,
            rotationDeg = 12f,
            cornerRadius = 0.12f
        )
        val audioDsp = AudioDspConfig(
            eqPreset = AudioEqPreset.VOCAL_CLARITY,
            eqBandsDb = listOf(-2.0f, 1.5f, 4.0f, 3.0f, 1.0f),
            voiceEffect = VoiceEffect.RADIO,
            noiseReduction = 0.65f,
            autoDuck = true,
            duckAmount = 0.55f
        )
        val volKeyframes = listOf(
            AudioVolumeKeyframe(localTimeMs = 0L, volume = 0.4f),
            AudioVolumeKeyframe(localTimeMs = 2_000L, volume = 1.6f)
        )
        val filterParams = ClipFilterParams(
            filterPresetId = 4,
            filterIntensity = 0.78f,
            effectPresetId = 2,
            effectIntensity = 0.65f
        )

        val clip1 = Clip(
            id = "c1",
            path = reversedPath,
            durationMs = 5_000L,
            width = 1920,
            height = 1080,
            rotation = 0,
            isReversed = true,
            originalUri = videoUri,
            reversedUri = reversedPath,
            renderParams = ClipRenderParams(filter = filterParams)
        )
        val clip2 = Clip(
            id = "c2",
            path = videoUri,
            durationMs = 4_000L,
            width = 1920,
            height = 1080,
            rotation = 90
        )

        val pipOverlay = OverlayItemDraft(
            id = "ov_pip",
            type = "VIDEO",
            laneIndex = 1,
            zIndex = 2,
            startUs = 500_000L,
            endUs = 3_500_000L,
            mediaPath = pipUri,
            blendMode = BlendMode.SCREEN.id,
            maskType = ClipMask.TYPE_CIRCLE,
            maskFeather = 0.2f,
            maskInvert = true,
            maskCenterX = 0.52f,
            maskCenterY = 0.48f,
            maskWidth = 0.7f,
            maskHeight = 0.7f,
            keyframes = listOf(clipKf.toDraft()),
            audioDsp = audioDsp.toDraft(),
            volumeKeyframes = volKeyframes.map { it.toDraft() },
            naturalDurationUs = 6_000_000L,
            intrinsicWidth = 1280,
            intrinsicHeight = 720
        )
        val subtitleOverlay = OverlayItemDraft(
            id = "ov_sub",
            type = "TEXT",
            laneIndex = 0,
            zIndex = 5,
            startUs = 0L,
            endUs = 2_500_000L,
            text = "Non-destructive subtitle",
            textColorArgb = 0xFFFFFF00.toInt(),
            labelColorArgb = 0xAA000000.toInt(),
            labelAlpha = 0.85f,
            isBold = true
        )
        val audioOverlay = OverlayItemDraft(
            id = "ov_bgm",
            type = "AUDIO",
            laneIndex = 0,
            zIndex = 1,
            startUs = 0L,
            endUs = 8_000_000L,
            mediaPath = audioUri,
            volume = 0.7f,
            naturalDurationUs = 12_000_000L
        )

        val original = FullProjectDraft(
            schemaVersion = CURRENT_DRAFT_SCHEMA_VERSION,
            draftId = "proj_parity",
            title = "Parity Master",
            updatedAtMs = 1_750_000_000_000L,
            project = Project(
                clips = listOf(clip1, clip2),
                transitions = listOf(Transition(type = TransitionType.FADE, durationMs = 600L))
            ),
            aspectRatioModeName = "RATIO_16_9",
            clipTimeMaps = mapOf(
                "c1" to TimeMap(0L, 5_000_000L, 100, 100).toDraft(),
                "c2" to TimeMap(1_000_000L, 5_000_000L, 100, 100).toDraft()
            ),
            clipSpeedCurves = mapOf("c2" to speedCurve),
            clipVolumes = mapOf("c1" to 0.9f, "c2" to 1.2f),
            clipAudioDsp = mapOf("c1" to audioDsp.toDraft()),
            clipVolumeKeyframes = mapOf("c1" to volKeyframes.map { it.toDraft() }),
            clipMasks = mapOf("c1" to clipMask.toDraft()),
            clipAnimations = mapOf("c2" to ClipAnimation(inType = 1, inDurationUs = 500_000L).toDraft()),
            clipKeyframes = mapOf("c1" to listOf(clipKf.toDraft())),
            junctionTransitions = mapOf(0 to JunctionTransitionDraft(styleMode = 3, durationMs = 600L)),
            layerItems = listOf(pipOverlay, subtitleOverlay, audioOverlay)
        )

        val summary = engine.saveDraftLocked(original)
        assertEquals(CURRENT_DRAFT_SCHEMA_VERSION, summary.schemaVersion)
        assertEquals("Parity Master", summary.title)
        assertEquals(2, summary.clipCount)
        assertFalse(summary.hasMissingMedia)

        // Verify isolated folder files exist
        assertTrue(engine.projectJsonFor("proj_parity").exists())
        assertTrue(engine.coverFileFor("proj_parity").exists())

        val reloaded = engine.loadDraftLocked("proj_parity")
        assertNotNull(reloaded)
        reloaded!!

        assertEquals(CURRENT_DRAFT_SCHEMA_VERSION, reloaded.schemaVersion)
        assertEquals(2, reloaded.project.clips.size)
        val rClip1 = reloaded.project.clips[0]
        val rClip2 = reloaded.project.clips[1]
        assertTrue(rClip1.isReversed)
        assertEquals(videoUri, rClip1.originalUri)
        assertEquals(reversedPath, rClip1.reversedUri)
        assertEquals(filterParams, rClip1.renderParams.filter)
        assertNotNull(rClip1.assetId)
        assertNotNull(rClip2.assetId)

        assertEquals(speedCurve, reloaded.clipSpeedCurves["c2"])
        assertEquals(clipMask.toDraft(), reloaded.clipMasks["c1"])
        assertEquals(audioDsp.toDraft(), reloaded.clipAudioDsp["c1"])
        assertEquals(volKeyframes.map { it.toDraft() }, reloaded.clipVolumeKeyframes["c1"])
        assertEquals(listOf(clipKf.toDraft()), reloaded.clipKeyframes["c1"])
        assertEquals(600L, reloaded.project.transitions.first().durationMs)
        assertEquals(TransitionType.FADE, reloaded.project.transitions.first().type)
        assertEquals(3, reloaded.junctionTransitions[0]?.styleMode)

        val rPip = reloaded.layerItems.first { it.id == "ov_pip" }
        assertEquals(BlendMode.SCREEN.id, rPip.blendMode)
        assertEquals(ClipMask.TYPE_CIRCLE, rPip.maskType)
        assertTrue(rPip.maskInvert)
        assertEquals(audioDsp.toDraft(), rPip.audioDsp)
        assertEquals(volKeyframes.map { it.toDraft() }, rPip.volumeKeyframes)
        assertEquals(listOf(clipKf.toDraft()), rPip.keyframes)
        assertNotNull(rPip.assetId)

        val rSub = reloaded.layerItems.first { it.id == "ov_sub" }
        assertTrue(rSub.isBold)
        assertEquals("Non-destructive subtitle", rSub.text)
        assertNull(rSub.assetId)

        // Verify normalized asset pool captured reversedPath, videoUri, pipUri, and audioUri without duplicates
        assertEquals(4, reloaded.assets.size)
        assertTrue(reloaded.assets.first { it.uri == reversedPath }.isInternalCopy)
        assertFalse(reloaded.assets.first { it.uri == videoUri }.isInternalCopy)
    }

    @Test
    fun assetPoolNormalizer_deduplicatesSplitClipsAndOverlaysIntoSingleAssetEntry() {
        val sharedUri = "content://media/external/video/media/777"
        val draft = FullProjectDraft(
            draftId = "dedup_test",
            project = Project(
                clips = listOf(
                    Clip(id = "seg1", path = sharedUri, durationMs = 2_000L, width = 1080, height = 1920, rotation = 0),
                    Clip(id = "seg2", path = sharedUri, durationMs = 3_000L, width = 1080, height = 1920, rotation = 0),
                    Clip(id = "seg3", path = sharedUri, durationMs = 2_500L, width = 1080, height = 1920, rotation = 0)
                ),
                transitions = listOf(Transition(), Transition())
            ),
            layerItems = listOf(
                OverlayItemDraft(
                    id = "pip1",
                    type = "VIDEO",
                    laneIndex = 1,
                    zIndex = 2,
                    startUs = 0L,
                    endUs = 2_000_000L,
                    mediaPath = sharedUri
                )
            )
        )

        val normalized = DraftAssetPoolNormalizer.normalize(draft)
        assertEquals(CURRENT_DRAFT_SCHEMA_VERSION, normalized.schemaVersion)
        assertEquals(1, normalized.assets.size)
        val asset = normalized.assets.single()
        assertEquals(sharedUri, asset.uri)
        assertEquals(MediaAssetDraft.TYPE_VIDEO, asset.type)
        assertFalse(asset.isInternalCopy)
        assertTrue(normalized.project.clips.all { it.assetId == asset.assetId })
        assertEquals(asset.assetId, normalized.layerItems.single().assetId)
    }

    @Test
    fun legacySchemaV1_flatDraftsAndIndexAutoMigrateToIsolatedV2FoldersLosslessly() {
        val filesDir = tempFolder.newFolder("legacy_files")
        val cacheDir = tempFolder.newFolder("legacy_cache")
        val legacyDraftsDir = File(filesDir, "drafts").apply { mkdirs() }

        // Hand-crafted schemaVersion=1 style JSON (no schemaVersion field, no assets pool)
        val legacyJson = """
            {
              "version": 2,
              "draftId": "legacy_abc",
              "title": "Summer Trip 2025",
              "updatedAtMs": 1700000123000,
              "project": {
                "schemaVersion": 1,
                "clips": [
                  {
                    "id": "c_leg_1",
                    "path": "/storage/emulated/0/DCIM/trip.mp4",
                    "durationMs": 7500,
                    "width": 1920,
                    "height": 1080,
                    "rotation": 0,
                    "isReversed": false
                  }
                ],
                "transitions": []
              },
              "aspectRatioModeName": "RATIO_16_9",
              "clipVolumes": { "c_leg_1": 0.85 },
              "clipAudioDsp": {
                "c_leg_1": {
                  "eqPreset": "BASS_BOOST",
                  "eqBandsDb": [4.0, 2.0, 0.0, 0.0, 0.0],
                  "noiseReduction": 0.4
                }
              }
            }
        """.trimIndent()

        val legacyFlatFile = File(legacyDraftsDir, "legacy_abc.json").apply { writeText(legacyJson) }
        val legacyIndexFile = File(legacyDraftsDir, "index.json").apply {
            writeText(
                projectJson.encodeToString(
                    ProjectDraftIndex(
                        activeDraftId = "legacy_abc",
                        drafts = listOf(
                            ProjectDraftSummary(
                                id = "legacy_abc",
                                title = "Summer Trip 2025",
                                updatedAtMs = 1700000123000L,
                                totalDurationMs = 7500L,
                                clipCount = 1,
                                aspectRatioLabel = "16:9",
                                coverPath = "/storage/emulated/0/DCIM/trip.mp4"
                            )
                        )
                    )
                )
            )
        }

        val indexStore = InMemoryDraftIndexStore()
        val engine = createTestEngine(filesDir = filesDir, cacheDir = cacheDir, indexStore = indexStore)

        val summaries = engine.listDraftsLocked()
        assertEquals(1, summaries.size)
        val migratedSummary = summaries.single()
        assertEquals("legacy_abc", migratedSummary.id)
        assertEquals("Summer Trip 2025", migratedSummary.title)
        assertEquals(CURRENT_DRAFT_SCHEMA_VERSION, migratedSummary.schemaVersion)
        assertEquals("legacy_abc", indexStore.getActiveDraftId())

        // Legacy flat files cleaned up; isolated v2 folder created
        assertFalse(legacyFlatFile.exists())
        assertFalse(legacyIndexFile.exists())
        assertTrue(engine.projectJsonFor("legacy_abc").exists())

        val reloaded = engine.loadDraftLocked("legacy_abc")!!
        assertEquals(CURRENT_DRAFT_SCHEMA_VERSION, reloaded.schemaVersion)
        assertEquals(0.85f, reloaded.clipVolumes["c_leg_1"] ?: 0f, 0.001f)
        assertEquals("BASS_BOOST", reloaded.clipAudioDsp["c_leg_1"]?.eqPreset)
        assertEquals(0.4f, reloaded.clipAudioDsp["c_leg_1"]?.noiseReduction ?: 0f, 0.001f)
        assertEquals(1, reloaded.assets.size)
        assertEquals("/storage/emulated/0/DCIM/trip.mp4", reloaded.assets.single().uri)
        assertEquals(reloaded.assets.single().assetId, reloaded.project.clips.single().assetId)
    }

    @Test
    fun legacyRootProjectJson_autoMigratesIntoIsolatedV2Folder() {
        val filesDir = tempFolder.newFolder("legacy_root_files")
        val cacheDir = tempFolder.newFolder("legacy_root_cache")
        val legacyRoot = File(filesDir, "project.json")
        val legacyDraft = FullProjectDraft(
            schemaVersion = 1,
            draftId = "root_draft_1",
            title = "Legacy Root Edit",
            project = Project(
                clips = listOf(
                    Clip(id = "r1", path = "/sdcard/Movies/old.mp4", durationMs = 3_200L, width = 1080, height = 1920, rotation = 0)
                )
            )
        )
        legacyRoot.writeText(projectJson.encodeToString(legacyDraft))

        val engine = createTestEngine(filesDir = filesDir, cacheDir = cacheDir)
        val summaries = engine.listDraftsLocked()
        assertEquals(1, summaries.size)
        assertEquals("root_draft_1", summaries.single().id)
        assertEquals("Legacy Root Edit", summaries.single().title)
        assertFalse(legacyRoot.exists())
        assertTrue(engine.projectJsonFor("root_draft_1").exists())
    }

    @Test
    fun atomicWriteWithBackup_recoversFromCorruptedPrimaryProjectJson() {
        val engine = createTestEngine()
        val v1 = FullProjectDraft(
            draftId = "recover_proj",
            title = "Saved V1",
            project = Project(
                clips = listOf(Clip(id = "c1", path = "/sdcard/v1.mp4", durationMs = 2_000L, width = 1080, height = 1920, rotation = 0))
            )
        )
        engine.saveDraftLocked(v1)

        val v2 = v1.copy(
            title = "Saved V2",
            project = Project(
                clips = listOf(
                    Clip(id = "c1", path = "/sdcard/v1.mp4", durationMs = 2_000L, width = 1080, height = 1920, rotation = 0),
                    Clip(id = "c2", path = "/sdcard/v2.mp4", durationMs = 3_000L, width = 1080, height = 1920, rotation = 0)
                ),
                transitions = listOf(Transition())
            )
        )
        engine.saveDraftLocked(v2)

        val primary = engine.projectJsonFor("recover_proj")
        val backup = engine.projectBackupFor("recover_proj")
        assertTrue(primary.exists())
        assertTrue(backup.exists())

        // Simulate power-loss truncation / JSON corruption of primary project.json
        primary.writeText("{ \"corrupted_truncated_json\": [")

        val recovered = engine.loadDraftLocked("recover_proj")
        assertNotNull(recovered)
        assertEquals("Saved V1", recovered!!.title)
        assertEquals(1, recovered.project.clips.size)

        // Verify primary was self-healed from backup
        val reparsed = decodeFullDraft(primary.readText())
        assertEquals("Saved V1", reparsed.title)
    }

    @Test
    fun selfHealingIndexRebuild_recoversWhenSqliteIndexIsWipedOrFails() {
        val filesDir = tempFolder.newFolder("rebuild_files")
        val cacheDir = tempFolder.newFolder("rebuild_cache")
        val indexStore = InMemoryDraftIndexStore()
        val engine = createTestEngine(filesDir = filesDir, cacheDir = cacheDir, indexStore = indexStore)

        engine.saveDraftLocked(
            FullProjectDraft(
                draftId = "p1",
                title = "Alpha",
                updatedAtMs = 1_000L,
                project = Project(clips = listOf(Clip(id = "c1", path = "/a.mp4", durationMs = 1_000L, width = 1080, height = 1920, rotation = 0)))
            )
        )
        engine.saveDraftLocked(
            FullProjectDraft(
                draftId = "p2",
                title = "Beta",
                updatedAtMs = 2_000L,
                project = Project(clips = listOf(Clip(id = "c2", path = "/b.mp4", durationMs = 2_000L, width = 1080, height = 1920, rotation = 0)))
            )
        )

        // Wipe the index store completely (simulates missing/deleted SQLite DB)
        indexStore.clearAll()
        assertTrue(indexStore.listSummaries().isEmpty())

        // Listing drafts must self-heal from filesDir/drafts/*/project.json
        val rebuilt = engine.listDraftsLocked()
        assertEquals(2, rebuilt.size)
        assertEquals(setOf("p1", "p2"), rebuilt.map { it.id }.toSet())
        assertEquals(2, indexStore.listSummaries().size)

        // Also verify resilience when indexStore.listSummaries() throws a SQLiteException-like error
        val brokenStore = object : DraftIndexStore by InMemoryDraftIndexStore() {
            override fun listSummaries(): List<ProjectDraftSummary> {
                throw IllegalStateException("Simulated SQLite corruption")
            }
        }
        val engineWithBrokenDb = createTestEngine(filesDir = filesDir, cacheDir = cacheDir, indexStore = brokenStore)
        val fallbackList = engineWithBrokenDb.listDraftsLocked()
        assertEquals(2, fallbackList.size)
    }

    @Test
    fun isolatedProjectFolderLifecycle_duplicateIsolatesCacheAndDeleteRemovesEverything() {
        val engine = createTestEngine()
        val origId = "proj_orig"
        val origRevFile = File(engine.reversedClipsDirFor(origId), "rev_c1.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(256) { 42 })
        }

        val origDraft = FullProjectDraft(
            draftId = origId,
            title = "Original Edit",
            project = Project(
                clips = listOf(
                    Clip(
                        id = "c1",
                        path = origRevFile.absolutePath,
                        durationMs = 4_000L,
                        width = 1080,
                        height = 1920,
                        rotation = 0,
                        isReversed = true,
                        originalUri = "content://media/external/video/media/99",
                        reversedUri = origRevFile.absolutePath
                    )
                )
            )
        )
        engine.saveDraftLocked(origDraft)

        // Rename
        val renamedList = engine.renameDraftLocked(origId, "Renamed Edit")
        assertEquals("Renamed Edit", renamedList.single().title)
        assertEquals("Renamed Edit", engine.loadDraftLocked(origId)!!.title)

        // Duplicate
        val dupResult = engine.duplicateDraftLocked(origId)
        assertNotNull(dupResult)
        val (dupSummary, allAfterDup) = dupResult!!
        assertEquals(2, allAfterDup.size)
        assertNotEquals(origId, dupSummary.id)
        assertTrue(engine.coverFileFor(dupSummary.id).exists())

        val dupDraft = engine.loadDraftLocked(dupSummary.id)!!
        val dupClip = dupDraft.project.clips.single()
        assertNotEquals(origRevFile.absolutePath, dupClip.path)
        assertTrue(File(dupClip.path).exists())
        assertTrue(dupClip.path.startsWith(engine.projectDirFor(dupSummary.id).absolutePath))

        // Delete original -> entire isolated folder vanishes, duplicate remains intact!
        val remaining = engine.deleteDraftsLocked(listOf(origId))
        assertEquals(1, remaining.size)
        assertEquals(dupSummary.id, remaining.single().id)
        assertFalse(engine.projectDirFor(origId).exists())
        assertFalse(origRevFile.exists())
        assertTrue(File(dupClip.path).exists())
        assertTrue(engine.projectJsonFor(dupSummary.id).exists())
    }

    @Test
    fun zeroCopyImportPolicy_classifiesMediaStoreSafAndEphemeralUrisAccurately() {
        // Gallery MediaStore URI: zero-copy even without SAF persistable permission
        assertTrue(
            ZeroCopyImportPolicy.shouldUseZeroCopy(
                uriString = "content://media/external/video/media/12345",
                hasPersistablePermission = false,
                isReadableSeekableFd = true
            )
        )
        // SAF document URI with persistable read grant: zero-copy
        assertTrue(
            ZeroCopyImportPolicy.shouldUseZeroCopy(
                uriString = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fdemo.mp4",
                hasPersistablePermission = true,
                isReadableSeekableFd = true
            )
        )
        // Ephemeral third-party content URI without persistable grant: MUST fall back to internal copy
        assertFalse(
            ZeroCopyImportPolicy.shouldUseZeroCopy(
                uriString = "content://com.whatsapp.provider.media/item/9988",
                hasPersistablePermission = false,
                isReadableSeekableFd = true
            )
        )
        // Unreadable FD: MUST NOT use zero-copy
        assertFalse(
            ZeroCopyImportPolicy.shouldUseZeroCopy(
                uriString = "content://media/external/video/media/12345",
                hasPersistablePermission = true,
                isReadableSeekableFd = false
            )
        )
        // Local file path / file:// URI: zero-copy
        assertTrue(
            ZeroCopyImportPolicy.shouldUseZeroCopy(
                uriString = "file:///storage/emulated/0/DCIM/Camera/VID_1.mp4",
                hasPersistablePermission = false,
                isReadableSeekableFd = true
            )
        )
    }

    @Test
    fun missingMediaDetectionAndAtomicRelink_updatesAllClipsOverlaysAndIndexFlag() {
        val missingUri = "content://media/external/video/media/404"
        val healthyUri = "content://media/external/video/media/200"
        val replacementUri = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Frestored.mp4"

        val available = mutableSetOf(healthyUri)
        val engine = createTestEngine(availableUris = available)

        val draft = FullProjectDraft(
            draftId = "relink_proj",
            title = "Needs Relink",
            project = Project(
                clips = listOf(
                    Clip(id = "split_a", path = missingUri, durationMs = 5_000L, width = 1920, height = 1080, rotation = 0),
                    Clip(id = "split_b", path = missingUri, durationMs = 5_000L, width = 1920, height = 1080, rotation = 0),
                    Clip(id = "ok_clip", path = healthyUri, durationMs = 3_000L, width = 1920, height = 1080, rotation = 0)
                ),
                transitions = listOf(Transition(), Transition())
            ),
            clipTimeMaps = mapOf(
                "split_a" to TimeMap(0L, 5_000_000L).toDraft(),
                "split_b" to TimeMap(5_000_000L, 10_000_000L).toDraft()
            ),
            layerItems = listOf(
                OverlayItemDraft(
                    id = "pip_missing",
                    type = "VIDEO",
                    laneIndex = 1,
                    zIndex = 2,
                    startUs = 0L,
                    endUs = 2_000_000L,
                    mediaPath = missingUri
                )
            )
        )

        val savedBefore = engine.saveDraftLocked(draft)
        assertTrue(savedBefore.hasMissingMedia)

        val loadedBefore = engine.loadDraftLocked("relink_proj")!!
        val reportBefore = DraftMediaHealthChecker.inspectDraft(loadedBefore) { it in available }
        assertTrue(reportBefore.hasMissingMedia)
        assertEquals(1, reportBefore.missingAssets.size)
        val missingInfo = reportBefore.missingAssets.single()
        assertEquals(listOf("split_a", "split_b"), missingInfo.affectedClipIds)
        assertEquals(listOf("pip_missing"), missingInfo.affectedOverlayIds)
        assertEquals(3, missingInfo.referenceCount)
        assertEquals("video/*", missingInfo.pickerMimeType)

        // User picks replacement file (shorter: 4 seconds) via Document Picker
        available.add(replacementUri)
        val relinked = DraftAssetPoolNormalizer.relinkAsset(
            draft = loadedBefore,
            assetId = missingInfo.assetId,
            newUri = replacementUri,
            newDisplayName = "restored.mp4",
            newDurationUs = 4_000_000L,
            newWidth = 1280,
            newHeight = 720,
            newFileSizeBytes = 12_345_678L,
            isInternalCopy = false
        )

        // Verify both split clips & PIP overlay updated atomically, healthy clip untouched
        assertEquals(replacementUri, relinked.project.clips[0].path)
        assertEquals(replacementUri, relinked.project.clips[1].path)
        assertEquals(healthyUri, relinked.project.clips[2].path)
        assertEquals(replacementUri, relinked.layerItems.single().mediaPath)

        // Verify TimeMaps clamped cleanly to shorter 4s replacement media
        assertTrue((relinked.clipTimeMaps["split_a"]?.outUs ?: Long.MAX_VALUE) <= 4_000_000L)
        assertTrue((relinked.clipTimeMaps["split_b"]?.outUs ?: Long.MAX_VALUE) <= 4_000_000L)

        // Save relinked draft -> index flag flips hasMissingMedia = false
        val savedAfter = engine.saveDraftLocked(relinked)
        assertFalse(savedAfter.hasMissingMedia)

        val reportAfter = DraftMediaHealthChecker.inspectDraft(relinked) { it in available }
        assertFalse(reportAfter.hasMissingMedia)
    }

    @Test(expected = NewerProjectException::class)
    fun decodeFullDraft_rejectsFutureSchemaVersionCleanly() {
        val futureJson = """
            {
              "version": 2,
              "schemaVersion": 99,
              "draftId": "future_1",
              "project": { "schemaVersion": 1, "clips": [], "transitions": [] }
            }
        """.trimIndent()
        decodeFullDraft(futureJson)
    }
}
